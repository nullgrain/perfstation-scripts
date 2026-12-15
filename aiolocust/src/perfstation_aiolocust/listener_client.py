from __future__ import annotations

import json
import logging
import queue
import socket
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib.parse import quote

from perfstation_aiolocust.http_client import PerfStationRequestError, post
from perfstation_aiolocust.sample import PerfStationSample

logger = logging.getLogger(__name__)

MAX_LISTENER_BATCH_SAMPLES = 500
MAX_LISTENER_BATCH_MONITORS = 500
SAFE_LISTENER_PAYLOAD_BYTES = 2_500_000  # Listener limit is 3,048,576 bytes

# Test execution codes accepted by the PerfStation API.
STATUS_COMPLETED = "0"
STATUS_INCOMPLETE = "1"
STATUS_NONE = "10"

STOP_RETRY_DELAYS_S = (1.0, 3.0, 5.0)

_STOP_SENTINEL = object()


@dataclass(slots=True)
class MonitorSample:
    """Host monitoring record accepted by PerfStation listener (Unix ms timestamp)."""

    timestamp: int
    name: str
    cpu: float
    mem: float

    def to_listener_dict(self) -> dict[str, Any]:
        return {
            "timestamp": self.timestamp,
            "name": self.name,
            "cpu": self.cpu,
            "mem": self.mem,
        }


def _read_linux_proc_cpu_totals() -> tuple[int, int] | None:
    stat_path = Path("/proc/stat")
    if not stat_path.is_file():
        return None
    first_line = stat_path.read_text(encoding="utf-8").splitlines()[0]
    parts = first_line.split()
    if len(parts) < 5 or parts[0] != "cpu":
        return None
    values = [int(v) for v in parts[1:]]
    idle = values[3] + (values[4] if len(values) > 4 else 0)
    total = sum(values)
    return idle, total


def _read_linux_mem_percent() -> float | None:
    meminfo_path = Path("/proc/meminfo")
    if not meminfo_path.is_file():
        return None
    mem_total = 0
    mem_available = 0
    for line in meminfo_path.read_text(encoding="utf-8").splitlines():
        if line.startswith("MemTotal:"):
            mem_total = int(line.split()[1])
        elif line.startswith("MemAvailable:"):
            mem_available = int(line.split()[1])
    if mem_total <= 0:
        return None
    used = max(0, mem_total - mem_available)
    return round((used / mem_total) * 100.0, 2)


def collect_linux_host_sample(
    name: str,
    prev_cpu: tuple[int, int] | None = None,
) -> tuple[MonitorSample | None, tuple[int, int] | None]:
    """Read host CPU% and RAM% from Linux ``/proc`` filesystems.

    Returns ``(sample, cpu_totals)``. On non-Linux systems or on the initial baseline
    CPU read, ``sample`` may be ``None``.
    """
    curr_cpu = _read_linux_proc_cpu_totals()
    mem_pct = _read_linux_mem_percent()
    if curr_cpu is None or mem_pct is None:
        return None, curr_cpu
    if prev_cpu is None:
        return None, curr_cpu

    idle_delta = curr_cpu[0] - prev_cpu[0]
    total_delta = curr_cpu[1] - prev_cpu[1]
    if total_delta <= 0:
        cpu_pct = 0.0
    else:
        cpu_pct = round(max(0.0, min(100.0, (1.0 - (idle_delta / total_delta)) * 100.0)), 2)

    return MonitorSample(
        timestamp=int(time.time() * 1000),
        name=name,
        cpu=cpu_pct,
        mem=mem_pct,
    ), curr_cpu


class PerfStationListenerSink:
    """Streams aiolocust samples directly to the PerfStation async/listener pipeline."""

    def __init__(
        self,
        backend_url: str,
        listener_url: str,
        api_token: str,
        project: str,
        scenario: str,
        environment: str,
        *,
        hostname: str | None = None,
        note: str | None = None,
        resources_link: str | None = None,
        source_system: str | None = None,
        source_run_id: str | None = None,
        idempotency_key: str | None = None,
        batch_size: int = MAX_LISTENER_BATCH_SAMPLES,
        flush_interval_s: float = 1.0,
        request_timeout_s: float = 15.0,
        enable_host_monitor: bool = False,
        monitor_interval_s: float = 5.0,
        monitor_collector: Callable[[], MonitorSample | None] | None = None,
        max_payload_bytes: int = SAFE_LISTENER_PAYLOAD_BYTES,
    ) -> None:
        self.backend_url = backend_url.rstrip("/")
        self.listener_url = listener_url.rstrip("/")
        self.api_token = api_token
        self.project = project
        self.scenario = scenario
        self.environment = environment
        self.hostname = hostname if hostname is not None else socket.gethostname()
        self.note = note
        self.resources_link = resources_link
        self.source_system = source_system
        self.source_run_id = source_run_id
        self.idempotency_key = idempotency_key
        self.batch_size = max(1, min(MAX_LISTENER_BATCH_SAMPLES, int(batch_size)))
        self.flush_interval_s = max(0.05, float(flush_interval_s))
        self.request_timeout_s = max(1.0, float(request_timeout_s))
        self.enable_host_monitor = enable_host_monitor
        self.monitor_interval_s = max(0.5, float(monitor_interval_s))
        self._monitor_collector = monitor_collector
        self.max_payload_bytes = max_payload_bytes

        self.item_id: str | None = None
        self.ingestion_token: str | None = None

        self._queue: queue.SimpleQueue[PerfStationSample | object] = queue.SimpleQueue()
        self._thread: threading.Thread | None = None
        self._lock = threading.Lock()
        self._started = False
        self._closed = False

        self._prev_cpu: tuple[int, int] | None = None
        self._last_monitor_at: float = 0.0
        self._pending_monitors: list[MonitorSample] = []

        self.samples_sent = 0
        self.samples_failed = 0
        self.batches_sent = 0
        self.batches_failed = 0
        self.last_error: str | None = None
        self._sender_failed = False
        self._stop_timed_out = False

    @property
    def has_delivery_errors(self) -> bool:
        """True when PerfStation did not receive all samples of the run."""
        return self.samples_failed > 0 or self._sender_failed or self._stop_timed_out

    def _post_json(
        self,
        url: str,
        payload: dict[str, Any],
        *,
        token: str,
        extra_headers: dict[str, str] | None = None,
    ) -> str:
        data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        headers = {"Content-Type": "application/json", "x-access-token": token, **(extra_headers or {})}
        return post(url, data, headers, self.request_timeout_s)

    def start_run(self) -> None:
        with self._lock:
            if self._started:
                return
            project_q = quote(self.project, safe="")
            scenario_q = quote(self.scenario, safe="")
            url = f"{self.backend_url}/api/v1/projects/{project_q}/scenarios/{scenario_q}/items/start-async"

            body: dict[str, Any] = {"environment": self.environment}
            if self.hostname:
                body["hostname"] = self.hostname
            if self.note:
                body["note"] = self.note
            if self.resources_link:
                body["resourcesLink"] = self.resources_link
            if self.source_system and self.source_run_id:
                body["sourceSystem"] = self.source_system
                body["sourceRunId"] = self.source_run_id

            extra_headers = {"Idempotency-Key": self.idempotency_key} if self.idempotency_key else None
            raw = self._post_json(url, body, token=self.api_token, extra_headers=extra_headers)
            data = json.loads(raw)
            item_id = data.get("itemId")
            if data.get("replayed"):
                # The run belongs to an earlier execution. More samples would mix two tests in one report.
                raise RuntimeError(
                    f"PerfStation already has a run with this source run ID or idempotency key (itemId={item_id}); "
                    "use a new value for each test execution"
                )
            ingestion_token = data.get("ingestionToken")
            if not item_id or not ingestion_token:
                raise RuntimeError(
                    f"start-async did not return active itemId/ingestionToken (response={data})"
                )

            self.item_id = str(item_id)
            self.ingestion_token = str(ingestion_token)

            if self.enable_host_monitor and self._monitor_collector is None:
                _, self._prev_cpu = collect_linux_host_sample(self.hostname or "localhost", None)
                self._last_monitor_at = time.monotonic()

            self._started = True
            self._closed = False
            self._thread = threading.Thread(
                target=self._run_sender,
                name="perfstation-listener-sender",
                daemon=True,
            )
            self._thread.start()

    def enqueue(self, sample: PerfStationSample) -> None:
        if self._closed or self._sender_failed:
            return
        self._queue.put(sample)

    def _maybe_collect_monitor(self) -> None:
        if not self.enable_host_monitor and self._monitor_collector is None:
            return
        now = time.monotonic()
        if now - self._last_monitor_at < self.monitor_interval_s:
            return
        self._last_monitor_at = now
        try:
            if self._monitor_collector is not None:
                record = self._monitor_collector()
            else:
                record, self._prev_cpu = collect_linux_host_sample(
                    self.hostname or "localhost",
                    self._prev_cpu,
                )
        except Exception:
            # Host metrics are optional: they must not stop the delivery of samples.
            logger.exception("Failed to collect host metrics for PerfStation")
            return
        if record is not None:
            self._pending_monitors.append(record)
            if len(self._pending_monitors) > MAX_LISTENER_BATCH_MONITORS:
                self._pending_monitors = self._pending_monitors[-MAX_LISTENER_BATCH_MONITORS:]

    def _send_batch(self, batch: list[PerfStationSample]) -> None:
        if not batch or not self.item_id or not self.ingestion_token:
            return
        listener_endpoint = f"{self.listener_url}/api/v1/test-run/log-samples"

        index = 0
        while index < len(batch):
            chunk = batch[index : index + self.batch_size]
            # Remove the host metrics before the request: as the samples, they are never sent twice.
            monitors = self._pending_monitors[:MAX_LISTENER_BATCH_MONITORS]
            del self._pending_monitors[: len(monitors)]
            payload = self._build_payload(chunk, monitors)
            encoded = json.dumps(payload, separators=(",", ":")).encode("utf-8")

            while len(encoded) > self.max_payload_bytes and len(chunk) > 1:
                half = max(1, len(chunk) // 2)
                chunk = chunk[:half]
                payload = self._build_payload(chunk, monitors)
                encoded = json.dumps(payload, separators=(",", ":")).encode("utf-8")

            try:
                post(
                    listener_endpoint,
                    encoded,
                    {"Content-Type": "application/json", "x-access-token": self.ingestion_token},
                    self.request_timeout_s,
                )
                self.samples_sent += len(chunk)
                self.batches_sent += 1
            except Exception as exc:
                # Do NOT blindly retry: listener writes are non-idempotent and
                # retrying after an uncertain response can duplicate committed rows.
                self.samples_failed += len(chunk)
                self.batches_failed += 1
                self.last_error = str(exc)
                logger.error("Failed to send %d samples to PerfStation listener: %s", len(chunk), exc)
            index += len(chunk)

    def _build_payload(
        self,
        samples: list[PerfStationSample],
        monitors: list[MonitorSample],
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "itemId": self.item_id,
            "samples": [s.to_listener_dict() for s in samples],
        }
        if monitors:
            payload["monitor"] = [m.to_listener_dict() for m in monitors]
        return payload

    def _run_sender(self) -> None:
        try:
            self._send_until_stopped()
        except Exception as exc:
            self._sender_failed = True
            self.last_error = str(exc)
            logger.exception("PerfStation listener sender stopped; the remaining samples are lost")

    def _send_until_stopped(self) -> None:
        batch: list[PerfStationSample] = []
        last_flush = time.monotonic()
        stop_requested = False

        while not stop_requested:
            timeout = max(0.05, self.flush_interval_s - (time.monotonic() - last_flush))
            try:
                item = self._queue.get(timeout=timeout)
                if item is _STOP_SENTINEL:
                    stop_requested = True
                else:
                    assert isinstance(item, PerfStationSample)
                    batch.append(item)
                    while len(batch) < self.batch_size:
                        try:
                            nxt = self._queue.get_nowait()
                        except queue.Empty:
                            break
                        if nxt is _STOP_SENTINEL:
                            stop_requested = True
                            break
                        assert isinstance(nxt, PerfStationSample)
                        batch.append(nxt)
            except queue.Empty:
                pass

            self._maybe_collect_monitor()
            now = time.monotonic()
            if batch and (stop_requested or len(batch) >= self.batch_size or (now - last_flush) >= self.flush_interval_s):
                self._send_batch(batch)
                batch = []
                last_flush = now

        # Drain anything remaining before exiting
        while True:
            try:
                nxt = self._queue.get_nowait()
            except queue.Empty:
                break
            if nxt is _STOP_SENTINEL:
                continue
            assert isinstance(nxt, PerfStationSample)
            batch.append(nxt)
            if len(batch) >= self.batch_size:
                self._send_batch(batch)
                batch = []

        if batch:
            self._send_batch(batch)

    def stop_run(self, status: str = STATUS_NONE, *, join_timeout: float = 30.0) -> None:
        with self._lock:
            if not self._started or self._closed:
                return
            self._closed = True
            self._queue.put(_STOP_SENTINEL)
            thread = self._thread
        if thread is not None:
            thread.join(timeout=join_timeout)
            if thread.is_alive():
                self._stop_timed_out = True
                logger.error("Timed out waiting for listener sender thread to flush")

        if self.has_delivery_errors and status in (STATUS_COMPLETED, STATUS_NONE):
            logger.error(
                "PerfStation did not receive all samples (failed=%d); the run is marked as incomplete",
                self.samples_failed,
            )
            status = STATUS_INCOMPLETE

        if self.item_id:
            project_q = quote(self.project, safe="")
            scenario_q = quote(self.scenario, safe="")
            url = (
                f"{self.backend_url}/api/v1/projects/{project_q}"
                f"/scenarios/{scenario_q}/items/{self.item_id}/stop-async"
            )
            self._post_stop(url, status)

    def _post_stop(self, url: str, status: str) -> None:
        """Retry temporary errors: without stop-async the run stays in progress. The endpoint is idempotent."""
        for delay in (*STOP_RETRY_DELAYS_S, None):
            try:
                self._post_json(url, {"status": status}, token=self.api_token)
                return
            except PerfStationRequestError as exc:
                is_temporary = exc.status is None or exc.status == 429 or exc.status >= 500
                if delay is None or not is_temporary:
                    raise
                logger.warning("stop-async failed, next attempt in %.0f s: %s", delay, exc)
                time.sleep(delay)

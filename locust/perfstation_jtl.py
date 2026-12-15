# Copyright 2026 PerfStation contributors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Locust integration that exports PerfStation-compatible CSV JTL files."""

from __future__ import annotations

import bisect
import csv
import gzip
import logging
import math
import os
import socket
import time
import uuid
from collections.abc import MutableMapping
from datetime import datetime
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Set, TextIO, Union
from urllib.parse import quote

import requests

logger = logging.getLogger("perfstation.locust.jtl")

MAX_TIMESTAMP_MS = 8640000000000000
PERFSTATION_INT32_MAX = 2147483647

JTL_HEADERS: List[str] = [
    "timeStamp",
    "elapsed",
    "label",
    "responseCode",
    "responseMessage",
    "success",
    "failureMessage",
    "bytes",
    "sentBytes",
    "allThreads",
    "Latency",
    "Connect",
    "Hostname",
    "URL",
]


class PerfStationStatus:
    """Technical run status codes accepted by PerfStation /api/v1."""

    PASSED = "0"
    ERROR = "1"
    TERMINATED = "2"
    FAILED = "3"
    NONE = "10"


def _get_runner_classes():
    try:
        from locust.runners import MasterRunner, WorkerRunner

        return MasterRunner, WorkerRunner
    except ImportError:
        return None, None


def _is_worker_runner(runner: Any) -> bool:
    _, worker_cls = _get_runner_classes()
    return worker_cls is not None and runner is not None and isinstance(runner, worker_cls)


def _is_master_runner(runner: Any) -> bool:
    master_cls, _ = _get_runner_classes()
    return master_cls is not None and runner is not None and isinstance(runner, master_cls)


def _is_worker_stopped(runner: Any, user_count: int) -> bool:
    if user_count > 0:
        return False
    state = getattr(runner, "state", None)
    if state is not None:
        return state in ("stopped", "ready", "init")
    worker_state = getattr(runner, "worker_state", None)
    return worker_state not in ("spawning", "running")


def _sleep(seconds: float) -> None:
    if seconds <= 0:
        return
    try:
        import gevent

        gevent.sleep(seconds)
    except ImportError:
        time.sleep(seconds)


def _coerce_non_negative_int(value: Any) -> Optional[int]:
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, float) and not math.isfinite(value):
        return None
    try:
        parsed = int(round(float(value)))
    except (TypeError, ValueError):
        return None
    if parsed < 0:
        return None
    return min(PERFSTATION_INT32_MAX, parsed)


def _coerce_timestamp_ms_value(value: Any) -> Optional[int]:
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, float) and not math.isfinite(value):
        return None
    try:
        parsed = int(round(float(value)))
    except (TypeError, ValueError):
        return None
    if parsed < 0 or parsed > MAX_TIMESTAMP_MS:
        return None
    return parsed


def _coerce_timestamp_ms(start_time: Any, response_time: Any) -> int:
    if start_time is not None and not isinstance(start_time, bool):
        try:
            start_float = float(start_time)
            if math.isfinite(start_float) and start_float >= 0:
                return int(round(start_float * 1000.0))
        except (TypeError, ValueError):
            pass

    elapsed_ms = 0.0
    if response_time is not None and not isinstance(response_time, bool):
        try:
            parsed_rt = float(response_time)
            if math.isfinite(parsed_rt) and parsed_rt > 0:
                elapsed_ms = parsed_rt
        except (TypeError, ValueError):
            pass

    return max(0, int(round(time.time() * 1000.0 - elapsed_ms)))


def _extract_response_code(response: Any) -> str:
    if response is None:
        return ""
    code = getattr(response, "status_code", None)
    if code is None or isinstance(code, bool):
        return ""
    text = str(code).strip()
    if not text or text == "0":
        return ""
    return text


def _extract_response_message(response: Any) -> str:
    if response is None:
        return ""
    reason = getattr(response, "reason", None)
    if reason is None:
        return ""
    return str(reason).strip()


def _extract_url(response: Any, kw: Dict[str, Any]) -> str:
    explicit_url = kw.get("url")
    if explicit_url is not None:
        text = str(explicit_url).strip()
        if text:
            return text
    if response is None:
        return ""
    resp_url = getattr(response, "url", None)
    if resp_url is not None:
        text = str(resp_url).strip()
        if text:
            return text
    req = getattr(response, "request", None)
    req_url = getattr(req, "url", None) if req is not None else None
    if req_url is not None:
        text = str(req_url).strip()
        if text:
            return text
    return ""


class _UserCountTimeline:
    """Bounded time-indexed history of master virtual-user counts."""

    def __init__(self, max_entries: int = 20000) -> None:
        self._max_entries = max_entries
        self._timestamps: List[int] = []
        self._counts: List[int] = []

    def clear(self) -> None:
        self._timestamps.clear()
        self._counts.clear()

    def record(self, timestamp_ms: int, user_count: int) -> None:
        if self._timestamps:
            if self._counts[-1] == user_count:
                return
            if timestamp_ms < self._timestamps[-1]:
                return
            if timestamp_ms == self._timestamps[-1]:
                timestamp_ms = self._timestamps[-1] + 1
        self._timestamps.append(timestamp_ms)
        self._counts.append(user_count)
        if len(self._timestamps) > self._max_entries:
            del self._timestamps[0]
            del self._counts[0]

    def lookup(self, timestamp_ms: int, fallback_vu: int = 0) -> int:
        if not self._timestamps:
            return fallback_vu
        idx = bisect.bisect_right(self._timestamps, timestamp_ms)
        if idx == 0:
            vu = self._counts[0]
        else:
            vu = self._counts[idx - 1]
        if vu == 0 and fallback_vu > 0:
            for candidate in self._counts[idx:]:
                if candidate > 0:
                    return candidate
            return fallback_vu
        return vu


class PerfStationJtlWriter:
    """Writes Locust request events into a PerfStation-compatible CSV JTL file.

    Supports standalone and distributed (master/worker) Locust runs, optional
    gzip compression (for `perfstation publish`), and optional automatic upload
    to PerfStation's REST API at test stop.
    """

    def __init__(
        self,
        env: Any,
        output_dir: Union[str, Path] = "logs",
        filename: Optional[str] = None,
        gzip_output: bool = False,
        flush_size: int = 200,
        hostname: Optional[str] = None,
        overwrite: bool = False,
        stop_wait_seconds: float = 3.0,
        auto_upload: bool = False,
        backend_url: Optional[str] = None,
        project_name: Optional[str] = None,
        scenario_name: Optional[str] = None,
        environment: Optional[str] = None,
        api_token: Optional[str] = None,
        run_name: Optional[str] = None,
        note: Optional[str] = None,
        resources_link: Optional[str] = None,
        keep_test_runs_period: Optional[int] = None,
        source_system: Optional[str] = None,
        source_run_id: Optional[str] = None,
        idempotency_key: Optional[str] = None,
        status_callback: Optional[Callable[[Any], str]] = None,
        request_timeout: float = 60.0,
    ) -> None:
        if flush_size < 1:
            raise ValueError("flush_size must be at least 1")
        if stop_wait_seconds < 0:
            raise ValueError("stop_wait_seconds must be non-negative")
        if request_timeout <= 0:
            raise ValueError("request_timeout must be positive")
        if bool(source_system) != bool(source_run_id):
            raise ValueError("source_system and source_run_id must be provided together")

        self.env = env
        self.runner = getattr(env, "runner", None)
        self.output_dir = Path(output_dir)
        self.filename = filename
        self.gzip_output = gzip_output
        self.flush_size = flush_size
        self.hostname = hostname or f"{socket.gethostname()}-{os.getpid()}"
        self.overwrite = overwrite
        self.stop_wait_seconds = stop_wait_seconds

        self.auto_upload = auto_upload
        self.backend_url = backend_url.rstrip("/") if backend_url else None
        self.project_name = project_name
        self.scenario_name = scenario_name
        self.environment = environment
        self.api_token = api_token
        self.run_name = run_name
        self.note = note
        self.resources_link = resources_link
        self.keep_test_runs_period = keep_test_runs_period
        self.source_system = source_system
        self.source_run_id = source_run_id
        self.idempotency_key = idempotency_key
        self.status_callback = status_callback
        self.request_timeout = request_timeout

        if self.auto_upload:
            if self.gzip_output:
                raise ValueError(
                    "auto_upload=True does not support gzip_output=True; "
                    "use plain CSV for REST /items upload or `perfstation publish` for .jtl.gz"
                )
            if not _is_worker_runner(self.runner):
                resolved_token = self.api_token or os.environ.get("PERFSTATION_API_TOKEN")
                missing = [
                    field
                    for field, val in (
                        ("backend_url", self.backend_url),
                        ("project_name", self.project_name),
                        ("scenario_name", self.scenario_name),
                        ("environment", self.environment),
                        ("api_token / PERFSTATION_API_TOKEN", resolved_token),
                    )
                    if not val
                ]
                if missing:
                    raise ValueError(
                        f"Missing required settings for auto_upload=True: {', '.join(missing)}"
                    )
                self.api_token = resolved_token

        self._buffer: List[Dict[str, str]] = []
        self._in_flight: List[Dict[str, str]] = []
        self._in_flight_seq: Optional[int] = None
        self._next_seq: int = 1
        self._last_worker_seq: Dict[str, int] = {}
        self._seen_workers: Set[str] = set()
        self._announced_workers: Set[str] = set()
        self._drained_workers: Set[str] = set()
        self._user_timeline = _UserCountTimeline()
        self._run_active: bool = False
        self._run_id: Optional[str] = None
        self._active_run_id: Optional[str] = None
        self.incomplete_worker_drain: bool = False
        self._run_id_mismatch: bool = False
        self._file: Optional[TextIO] = None
        self._writer: Optional[Any] = None
        self.last_output_path: Optional[Path] = None
        self.written_rows: int = 0

        self._ack_supported: bool = callable(getattr(self.runner, "register_message", None))
        events = self.env.events
        if _is_worker_runner(self.runner):
            events.request.add_listener(self._on_request)
            events.report_to_master.add_listener(self._on_report_to_master)
            events.test_start.add_listener(self._on_worker_test_start)
            if self._ack_supported:
                self.runner.register_message("perfstation_jtl_start", self._on_master_start_run)
                self.runner.register_message("perfstation_jtl_ack", self._on_ack)
                self.runner.register_message("perfstation_jtl_drain", self._on_drain_request)
        elif _is_master_runner(self.runner):
            events.test_start.add_listener(self._on_test_start)
            events.test_stop.add_listener(self._on_test_stop)
            events.worker_report.add_listener(self._on_worker_report)
            for optional_event in ("test_stopping", "spawning_complete"):
                hook = getattr(events, optional_event, None)
                if hook is not None:
                    hook.add_listener(self._on_user_count_event)
            for worker_event in ("worker_connect", "heartbeat_received"):
                hook = getattr(events, worker_event, None)
                if hook is not None:
                    hook.add_listener(self._on_worker_seen)
            if self._ack_supported:
                self.runner.register_message("perfstation_jtl_flush", self._on_worker_flush)
        else:
            events.request.add_listener(self._on_request)
            events.test_start.add_listener(self._on_test_start)
            events.test_stop.add_listener(self._on_test_stop)

    def get_test_status(self) -> str:
        """Return the technical run status code for PerfStation upload."""
        if self.status_callback is not None:
            status = str(self.status_callback(self.env))
        else:
            status = PerfStationStatus.NONE
        if (
            self.incomplete_worker_drain or self._run_id_mismatch
        ) and status in (PerfStationStatus.PASSED, PerfStationStatus.NONE):
            logger.error(
                "PerfStation JTL writer encountered worker delivery errors "
                "(incompleteDrain=%s, runIdMismatch=%s); marking technical run status as ERROR",
                self.incomplete_worker_drain,
                self._run_id_mismatch,
            )
            return PerfStationStatus.ERROR
        return status

    def _current_user_count(self) -> int:
        raw_count = getattr(self.runner, "user_count", 0)
        coerced = _coerce_non_negative_int(raw_count)
        return coerced if coerced is not None else 0

    def _build_sample(
        self,
        request_type: str,
        name: str,
        response_time: float,
        response_length: int,
        response: Any,
        context: Any,
        exception: Optional[BaseException],
        **kw: Any,
    ) -> Dict[str, str]:
        del context  # Unused by JTL export; accepted to match Locust request signature.

        timestamp_ms = _coerce_timestamp_ms(kw.get("start_time"), response_time)
        elapsed_ms = _coerce_non_negative_int(response_time)
        if elapsed_ms is None:
            elapsed_ms = 0

        label = str(name or "").strip() or str(request_type or "").strip() or "unknown"
        success = "true" if exception is None else "false"
        failure_message = str(exception).strip() if exception is not None else ""
        bytes_received = _coerce_non_negative_int(response_length)
        sent_bytes = _coerce_non_negative_int(kw.get("sent_bytes"))
        latency = _coerce_non_negative_int(kw.get("latency"))
        connect = _coerce_non_negative_int(kw.get("connect"))

        return {
            "timeStamp": str(timestamp_ms),
            "elapsed": str(elapsed_ms),
            "label": label,
            "responseCode": _extract_response_code(response),
            "responseMessage": _extract_response_message(response),
            "success": success,
            "failureMessage": failure_message,
            "bytes": str(bytes_received) if bytes_received is not None else "",
            "sentBytes": str(sent_bytes) if sent_bytes is not None else "",
            "allThreads": str(self._current_user_count()),
            "Latency": str(latency) if latency is not None else "",
            "Connect": str(connect) if connect is not None else "",
            "Hostname": self.hostname,
            "URL": _extract_url(response, kw),
        }

    def _on_request(
        self,
        request_type: str,
        name: str,
        response_time: float,
        response_length: int,
        response: Any = None,
        context: Any = None,
        exception: Optional[BaseException] = None,
        **kw: Any,
    ) -> None:
        sample = self._build_sample(
            request_type=request_type,
            name=name,
            response_time=response_time,
            response_length=response_length,
            response=response,
            context=context,
            exception=exception,
            **kw,
        )
        self._buffer.append(sample)
        if not _is_worker_runner(self.runner) and len(self._buffer) >= self.flush_size:
            self._flush()

    def _on_user_count_event(self, **_kw: Any) -> None:
        self._user_timeline.record(int(round(time.time() * 1000.0)), self._current_user_count())

    def _announce_worker_run_id(self, client_id: str, force: bool = False) -> None:
        if not self._run_active or self._run_id is None:
            return
        if not force and client_id in self._announced_workers:
            return
        if callable(getattr(self.runner, "send_message", None)):
            self.runner.send_message(
                "perfstation_jtl_start",
                {"run_id": self._run_id},
                client_id=client_id,
            )
            self._announced_workers.add(client_id)

    def _on_worker_seen(self, client_id: Optional[str] = None, **_kw: Any) -> None:
        if client_id:
            cid = str(client_id)
            self._seen_workers.add(cid)
            self._announce_worker_run_id(cid)

    def _reset_worker_state(self, run_id: Optional[str] = None) -> None:
        self._buffer.clear()
        self._in_flight.clear()
        self._in_flight_seq = None
        if run_id is not None:
            self._active_run_id = run_id

    def _on_worker_test_start(self, environment: Any = None, **_kw: Any) -> None:
        del environment
        self._reset_worker_state()

    def _on_master_start_run(self, environment: Any = None, msg: Any = None, **_kw: Any) -> None:
        del environment
        payload = getattr(msg, "data", msg) if msg is not None else {}
        if isinstance(payload, dict):
            run_id = payload.get("run_id")
            if run_id and run_id != self._active_run_id:
                self._reset_worker_state(str(run_id))

    def _prepare_worker_payload(self) -> Dict[str, Any]:
        if not self._ack_supported and self._in_flight:
            self._in_flight.clear()
            self._in_flight_seq = None
        if not self._in_flight:
            if not self._buffer:
                return {}
            self._in_flight.extend(self._buffer)
            self._buffer.clear()
            self._in_flight_seq = self._next_seq
            self._next_seq += 1
        payload: Dict[str, Any] = {
            "perfstation_jtl_samples": list(self._in_flight),
            "perfstation_jtl_seq": self._in_flight_seq,
        }
        if self._active_run_id is not None:
            payload["perfstation_jtl_run_id"] = self._active_run_id
        return payload

    def _on_report_to_master(self, client_id: str, data: Dict[str, Any]) -> None:
        del client_id
        payload = self._prepare_worker_payload()
        if payload:
            data.update(payload)

    def _on_ack(self, environment: Any = None, msg: Any = None, **_kw: Any) -> None:
        del environment
        payload = getattr(msg, "data", msg) if msg is not None else {}
        if not isinstance(payload, dict):
            return
        ack_run_id = payload.get("run_id")
        if ack_run_id is not None and self._active_run_id is not None and ack_run_id != self._active_run_id:
            return
        if payload.get("seq") == self._in_flight_seq:
            self._in_flight.clear()
            self._in_flight_seq = None

    def _on_drain_request(self, environment: Any = None, msg: Any = None, **_kw: Any) -> None:
        del environment
        if not callable(getattr(self.runner, "send_message", None)):
            return
        msg_data = getattr(msg, "data", msg) if msg is not None else {}
        if isinstance(msg_data, dict):
            drain_run_id = msg_data.get("run_id")
            if drain_run_id and self._active_run_id and drain_run_id != self._active_run_id:
                self._reset_worker_state(str(drain_run_id))
            elif drain_run_id and self._active_run_id is None:
                self._active_run_id = str(drain_run_id)

        runner_state = getattr(self.runner, "state", None)
        worker_state = getattr(self.runner, "worker_state", None)
        is_running = (
            runner_state in ("spawning", "running")
            or (runner_state is None and worker_state in ("spawning", "running"))
            or self._current_user_count() > 0
        )
        if is_running and runner_state != "stopped":
            stop_fn = getattr(self.runner, "stop", None)
            if callable(stop_fn):
                stop_fn()
                wait_deadline = time.monotonic() + min(self.stop_wait_seconds, 5.0)
                while self._current_user_count() > 0 and time.monotonic() < wait_deadline:
                    _sleep(0.05)

        worker_stopped = _is_worker_stopped(self.runner, self._current_user_count())
        run_id_fields: Dict[str, Any] = (
            {"perfstation_jtl_run_id": self._active_run_id} if self._active_run_id is not None else {}
        )
        if self._in_flight:
            self.runner.send_message(
                "perfstation_jtl_flush",
                {
                    **run_id_fields,
                    "perfstation_jtl_samples": list(self._in_flight),
                    "perfstation_jtl_seq": self._in_flight_seq,
                    "final": not bool(self._buffer),
                    "worker_stopped": worker_stopped,
                },
            )
        if self._buffer:
            batch = list(self._buffer)
            self._buffer.clear()
            seq = self._next_seq
            self._next_seq += 1
            self.runner.send_message(
                "perfstation_jtl_flush",
                {
                    **run_id_fields,
                    "perfstation_jtl_samples": batch,
                    "perfstation_jtl_seq": seq,
                    "final": True,
                    "worker_stopped": worker_stopped,
                },
            )
        elif not self._in_flight:
            self.runner.send_message(
                "perfstation_jtl_flush",
                {
                    **run_id_fields,
                    "final": True,
                    "worker_stopped": worker_stopped,
                },
            )

    def _ingest_worker_payload(
        self, client_id: str, data: Dict[str, Any], is_final: bool = False
    ) -> None:
        self._seen_workers.add(client_id)
        incoming_samples = data.get("perfstation_jtl_samples")
        incoming_run_id = data.get("perfstation_jtl_run_id")

        if self._run_id is not None and (
            (incoming_run_id is not None and incoming_run_id != self._run_id)
            or (incoming_samples and incoming_run_id != self._run_id)
        ):
            if incoming_samples:
                self._run_id_mismatch = True
                logger.error(
                    "PerfStation JTL writer rejected %d samples from worker %s due to run_id mismatch "
                    "(got=%r, active=%r)",
                    len(incoming_samples),
                    client_id,
                    incoming_run_id,
                    self._run_id,
                )
            else:
                logger.warning(
                    "PerfStation JTL writer ignored stale payload from worker %s (run_id=%r != active=%r)",
                    client_id,
                    incoming_run_id,
                    self._run_id,
                )
            self._announce_worker_run_id(client_id, force=True)
            return

        self._announce_worker_run_id(client_id)
        if is_final and bool(data.get("worker_stopped", True)):
            self._drained_workers.add(client_id)
        if not self._run_active:
            if incoming_samples:
                logger.warning(
                    "PerfStation JTL writer ignored %d late samples from worker %s after test stop",
                    len(incoming_samples),
                    client_id,
                )
            return

        now_ms = int(round(time.time() * 1000.0))
        self._user_timeline.record(now_ms, self._current_user_count())

        seq = data.get("perfstation_jtl_seq")
        if seq is not None:
            if callable(getattr(self.runner, "send_message", None)):
                ack_payload: Dict[str, Any] = {"seq": seq}
                if self._run_id is not None:
                    ack_payload["run_id"] = self._run_id
                self.runner.send_message("perfstation_jtl_ack", ack_payload, client_id=client_id)
            if seq <= self._last_worker_seq.get(client_id, 0):
                return
            self._last_worker_seq[client_id] = seq

        if not incoming_samples:
            return
        for sample in incoming_samples:
            sample_ts = _coerce_timestamp_ms_value(sample.get("timeStamp"))
            worker_vu = _coerce_non_negative_int(sample.get("allThreads")) or 0
            resolved_vu = (
                self._user_timeline.lookup(sample_ts, fallback_vu=worker_vu)
                if sample_ts is not None
                else (self._current_user_count() or worker_vu)
            )
            sample["allThreads"] = str(resolved_vu)
        self._buffer.extend(incoming_samples)
        if len(self._buffer) >= self.flush_size:
            self._flush()

    def _on_worker_report(self, client_id: str, data: Dict[str, Any]) -> None:
        self._ingest_worker_payload(client_id, data, is_final=False)

    def _on_worker_flush(self, environment: Any = None, msg: Any = None, **_kw: Any) -> None:
        del environment
        if msg is None:
            return
        client_id = getattr(msg, "node_id", None) or getattr(msg, "client_id", None) or "unknown"
        payload = getattr(msg, "data", None) or {}
        if isinstance(payload, dict):
            self._ingest_worker_payload(str(client_id), payload, is_final=bool(payload.get("final", True)))

    def _resolve_output_path(self) -> Path:
        if self.filename:
            return self.output_dir / self.filename
        stamp = datetime.now().strftime("%Y%m%d_%H%M%S_%f")
        unique = uuid.uuid4().hex[:8]
        ext = ".jtl.gz" if self.gzip_output else ".jtl"
        return self.output_dir / f"perfstation_{stamp}_{os.getpid()}_{unique}{ext}"

    def _open_output_file(self, path: Path) -> TextIO:
        mode = "wt" if self.overwrite else "xt"
        if self.gzip_output:
            return gzip.open(path, mode, encoding="utf-8", newline="")
        text_mode = "w" if self.overwrite else "x"
        return open(path, text_mode, encoding="utf-8", newline="")

    def _on_test_start(self, environment: Any = None, **kw: Any) -> None:
        del environment, kw
        self._close_file()
        self._buffer.clear()
        self._last_worker_seq.clear()
        self._seen_workers.clear()
        self._announced_workers.clear()
        self._drained_workers.clear()
        self._user_timeline.clear()
        self._user_timeline.record(int(round(time.time() * 1000.0)), self._current_user_count())
        self.written_rows = 0
        self.incomplete_worker_drain = False
        self._run_id_mismatch = False
        self._run_id = uuid.uuid4().hex
        self._run_active = True

        clients = getattr(self.runner, "clients", None)
        if isinstance(clients, MutableMapping):
            for worker_id in list(clients.keys()):
                self._announce_worker_run_id(str(worker_id), force=True)

        self.output_dir.mkdir(parents=True, exist_ok=True)
        path = self._resolve_output_path()
        self._file = self._open_output_file(path)
        self._writer = csv.writer(self._file, lineterminator="\n")
        self._writer.writerow(JTL_HEADERS)
        self._file.flush()
        self.last_output_path = path
        logger.info("PerfStation JTL writer opened %s", path)

    def _flush(self) -> None:
        if not self._buffer or self._writer is None or self._file is None:
            return
        rows = [[sample.get(col, "") for col in JTL_HEADERS] for sample in self._buffer]
        self._writer.writerows(rows)
        self._file.flush()
        self.written_rows += len(rows)
        self._buffer.clear()

    def _close_file(self) -> None:
        if self._file is not None:
            try:
                self._file.flush()
            finally:
                self._file.close()
                self._file = None
                self._writer = None

    def _drain_workers(self) -> None:
        clients = getattr(self.runner, "clients", None)
        client_ids: Set[str] = (
            {str(cid) for cid in clients.keys()} if isinstance(clients, MutableMapping) else set()
        )
        target_workers = client_ids | self._seen_workers
        if not target_workers:
            return

        can_drain = self._ack_supported and callable(getattr(self.runner, "send_message", None))
        if can_drain:
            drain_payload = {"run_id": self._run_id} if self._run_id is not None else {}
            for worker_id in target_workers:
                self.runner.send_message("perfstation_jtl_drain", drain_payload, client_id=worker_id)
            deadline = time.monotonic() + self.stop_wait_seconds
            while time.monotonic() < deadline:
                if target_workers.issubset(self._drained_workers):
                    return
                _sleep(min(0.05, max(0.0, deadline - time.monotonic())))
            missing = target_workers - self._drained_workers
            if missing:
                self.incomplete_worker_drain = True
                logger.warning(
                    "PerfStation JTL writer timed out waiting for final flush from %d worker(s)",
                    len(missing),
                )
        elif self.stop_wait_seconds > 0:
            _sleep(self.stop_wait_seconds)

    def _on_test_stop(self, environment: Any = None, **kw: Any) -> None:
        del environment, kw
        if _is_master_runner(self.runner):
            self._drain_workers()

        self._run_active = False
        self._flush()
        self._close_file()

        if self.auto_upload and self.last_output_path is not None:
            if self.written_rows == 0:
                logger.warning(
                    "PerfStation JTL writer recorded 0 samples in %s; skipping upload",
                    self.last_output_path,
                )
                return
            self.upload_file(self.last_output_path)

    def upload_file(self, file_path: Union[str, Path]) -> Dict[str, Any]:
        """Upload a completed JTL CSV file to PerfStation /api/v1."""
        path = Path(file_path)
        if not self.backend_url or not self.project_name or not self.scenario_name or not self.environment:
            raise ValueError("backend_url, project_name, scenario_name, and environment are required to upload")
        token = self.api_token or os.environ.get("PERFSTATION_API_TOKEN")
        if not token:
            raise ValueError("api_token or PERFSTATION_API_TOKEN is required to upload")

        url = (
            f"{self.backend_url}/api/v1/projects/"
            f"{quote(self.project_name, safe='')}/scenarios/"
            f"{quote(self.scenario_name, safe='')}/items"
        )
        headers: Dict[str, str] = {"x-access-token": token}
        if self.idempotency_key:
            headers["Idempotency-Key"] = self.idempotency_key

        data: Dict[str, str] = {
            "environment": self.environment,
            "status": self.get_test_status(),
        }
        optional_fields = {
            "name": self.run_name,
            "note": self.note,
            "hostname": self.hostname,
            "resourcesLink": self.resources_link,
            "keepTestRunsPeriod": (
                str(self.keep_test_runs_period) if self.keep_test_runs_period is not None else None
            ),
            "sourceSystem": self.source_system,
            "sourceRunId": self.source_run_id,
        }
        for key, value in optional_fields.items():
            if value is not None and value != "":
                data[key] = value

        with open(path, "rb") as fp:
            response = requests.post(
                url,
                headers=headers,
                data=data,
                files={"kpi": (path.name, fp, "text/csv")},
                timeout=self.request_timeout,
            )
        response.raise_for_status()
        payload = response.json() if response.content else {}
        logger.info(
            "Uploaded JTL report %s to PerfStation (itemId=%s)",
            path,
            payload.get("itemId"),
        )
        return payload

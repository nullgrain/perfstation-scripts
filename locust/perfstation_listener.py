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

"""Locust integration that streams samples live to the PerfStation listener."""

from __future__ import annotations

import bisect
import logging
import math
import os
import socket
import time
import uuid
from collections.abc import MutableMapping
from typing import Any, Callable, Dict, List, Optional, Set
from urllib.parse import quote, urlparse

import requests

logger = logging.getLogger("perfstation.locust.listener")

MAX_BATCH_SIZE = 500
MAX_TIMESTAMP_MS = 8640000000000000
PERFSTATION_INT32_MAX = 2147483647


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


def _get_gevent():
    import gevent

    return gevent


def _sleep(seconds: float) -> None:
    if seconds <= 0:
        return
    try:
        _get_gevent().sleep(seconds)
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


def _coerce_finite_float(value: Any) -> Optional[float]:
    if value is None or isinstance(value, bool):
        return None
    try:
        parsed = float(value)
    except (TypeError, ValueError):
        return None
    if not math.isfinite(parsed):
        return None
    return parsed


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


def _extract_response_code(response: Any) -> Optional[str]:
    if response is None:
        return None
    code = getattr(response, "status_code", None)
    if code is None or isinstance(code, bool):
        return None
    text = str(code).strip()
    if not text or text == "0":
        return None
    return text


def _extract_response_message(response: Any) -> Optional[str]:
    if response is None:
        return None
    reason = getattr(response, "reason", None)
    if reason is None:
        return None
    text = str(reason).strip()
    return text if text else None


def _extract_sut_hostname(response: Any, kw: Dict[str, Any]) -> Optional[str]:
    explicit_sut = kw.get("sut_hostname")
    if explicit_sut is not None:
        text = str(explicit_sut).strip()
        if text:
            return text

    candidates: List[Any] = [kw.get("url")]
    if response is not None:
        candidates.append(getattr(response, "url", None))
        req = getattr(response, "request", None)
        if req is not None:
            candidates.append(getattr(req, "url", None))

    for candidate in candidates:
        if not candidate:
            continue
        raw = str(candidate).strip()
        if not raw:
            continue
        try:
            host = urlparse(raw).hostname
        except ValueError:
            host = None
        if host:
            return host
    return None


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


def _is_greenlet_alive(greenlet_obj: Any) -> bool:
    if greenlet_obj is None:
        return False
    if hasattr(greenlet_obj, "dead"):
        return not bool(greenlet_obj.dead)
    is_alive = getattr(greenlet_obj, "is_alive", None)
    if callable(is_alive):
        return bool(is_alive())
    return False


class PerfStationListener:
    """Streams Locust request samples and host metrics to the PerfStation listener.

    On test start, creates an async test-run item via PerfStation's backend
    (`/api/v1/.../items/start-async`), streams batches of 1-500 samples to
    `POST /api/v1/test-run/log-samples` using the returned `ingestionToken`,
    and closes the run on test stop via `.../stop-async`.
    """

    def __init__(
        self,
        env: Any,
        project_name: str,
        scenario_name: str,
        environment: str,
        backend_url: str,
        listener_url: Optional[str] = None,
        api_token: Optional[str] = None,
        hostname: Optional[str] = None,
        note: Optional[str] = None,
        resources_link: Optional[str] = None,
        keep_test_runs_period: Optional[int] = None,
        source_system: Optional[str] = None,
        source_run_id: Optional[str] = None,
        idempotency_key: Optional[str] = None,
        flush_size: int = MAX_BATCH_SIZE,
        max_buffer_size: int = 10000,
        max_monitor_size: int = 2000,
        flush_interval: float = 1.0,
        monitor_interval: float = 5.0,
        enable_monitoring: bool = True,
        stop_wait_seconds: float = 3.0,
        shutdown_timeout: float = 60.0,
        request_timeout: float = 15.0,
        status_callback: Optional[Callable[[Any], str]] = None,
    ) -> None:
        if not project_name or not project_name.strip():
            raise ValueError("project_name is required")
        if not scenario_name or not scenario_name.strip():
            raise ValueError("scenario_name is required")
        if not environment or not environment.strip():
            raise ValueError("environment is required")
        if not backend_url or not backend_url.strip():
            raise ValueError("backend_url is required")
        if not (1 <= flush_size <= MAX_BATCH_SIZE):
            raise ValueError(f"flush_size must be between 1 and {MAX_BATCH_SIZE}")
        if max_buffer_size < 1:
            raise ValueError("max_buffer_size must be at least 1")
        if max_monitor_size < 1:
            raise ValueError("max_monitor_size must be at least 1")
        if flush_interval <= 0:
            raise ValueError("flush_interval must be positive")
        if monitor_interval <= 0:
            raise ValueError("monitor_interval must be positive")
        if stop_wait_seconds < 0:
            raise ValueError("stop_wait_seconds must be non-negative")
        if shutdown_timeout <= 0:
            raise ValueError("shutdown_timeout must be positive")
        if request_timeout <= 0:
            raise ValueError("request_timeout must be positive")
        if bool(source_system) != bool(source_run_id):
            raise ValueError("source_system and source_run_id must be provided together")

        self.env = env
        self.runner = getattr(env, "runner", None)
        self.project_name = project_name.strip()
        self.scenario_name = scenario_name.strip()
        self.environment = environment.strip()
        self.backend_url = backend_url.strip().rstrip("/")
        self.listener_url = (listener_url or backend_url).strip().rstrip("/")
        self.hostname = hostname or f"{socket.gethostname()}-{os.getpid()}"
        self.note = note
        self.resources_link = resources_link
        self.keep_test_runs_period = keep_test_runs_period
        self.source_system = source_system
        self.source_run_id = source_run_id
        self.idempotency_key = idempotency_key
        self.flush_size = flush_size
        self.max_buffer_size = max_buffer_size
        self.max_monitor_size = max_monitor_size
        self.flush_interval = flush_interval
        self.monitor_interval = monitor_interval
        self.enable_monitoring = enable_monitoring
        self.stop_wait_seconds = stop_wait_seconds
        self.shutdown_timeout = shutdown_timeout
        self.request_timeout = request_timeout
        self.status_callback = status_callback

        if not _is_worker_runner(self.runner):
            resolved_token = api_token or os.environ.get("PERFSTATION_API_TOKEN")
            if not resolved_token:
                raise ValueError(
                    "api_token or PERFSTATION_API_TOKEN environment variable is required"
                )
            self.api_token: Optional[str] = resolved_token
        else:
            self.api_token = api_token

        self._session: Optional[requests.Session] = None
        self._samples: List[Dict[str, Any]] = []
        self._monitor: List[Dict[str, Any]] = []
        self._in_flight_samples: List[Dict[str, Any]] = []
        self._in_flight_monitor: List[Dict[str, Any]] = []
        self._in_flight_seq: Optional[int] = None
        self._next_seq: int = 1
        self._last_worker_seq: Dict[str, int] = {}
        self._worker_dropped_samples: Dict[str, int] = {}
        self._seen_workers: Set[str] = set()
        self._announced_workers: Set[str] = set()
        self._drained_workers: Set[str] = set()
        self._user_timeline = _UserCountTimeline()
        self._run_id: Optional[str] = None
        self._active_run_id: Optional[str] = None
        self._item_id: Optional[str] = None
        self._ingestion_token: Optional[str] = None
        self._stopping: bool = False
        self._run_closed: bool = False
        self._collection_enabled: bool = True
        self._flush_timed_out: bool = False
        self._incomplete_worker_drain: bool = False
        self._run_id_mismatch: bool = False
        self._buffer_overflowed: bool = False
        self._monitor_overflowed: bool = False
        self._failed_batches: int = 0
        self._dropped_samples: int = 0
        self._sent_samples: int = 0
        self._flush_greenlet: Any = None
        self._monitor_greenlet: Any = None

        self._ack_supported: bool = callable(getattr(self.runner, "register_message", None))
        events = self.env.events
        if _is_worker_runner(self.runner):
            events.request.add_listener(self._on_request)
            events.report_to_master.add_listener(self._on_report_to_master)
            events.test_start.add_listener(self._on_worker_test_start)
            if self._ack_supported:
                self.runner.register_message("perfstation_listener_start", self._on_master_start_run)
                self.runner.register_message("perfstation_listener_ack", self._on_ack)
                self.runner.register_message("perfstation_listener_drain", self._on_drain_request)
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
                self.runner.register_message("perfstation_listener_flush", self._on_worker_flush)
        else:
            events.request.add_listener(self._on_request)
            events.test_start.add_listener(self._on_test_start)
            events.test_stop.add_listener(self._on_test_stop)

    @property
    def failed_batches(self) -> int:
        return self._failed_batches

    @property
    def dropped_samples(self) -> int:
        return self._dropped_samples + sum(self._worker_dropped_samples.values())

    @property
    def has_delivery_errors(self) -> bool:
        return (
            self._failed_batches > 0
            or self.dropped_samples > 0
            or self._flush_timed_out
            or self._incomplete_worker_drain
            or self._buffer_overflowed
            or self._run_id_mismatch
        )

    def get_test_status(self) -> str:
        """Return the technical run status code for stop-async."""
        if self.status_callback is not None:
            status = str(self.status_callback(self.env))
        else:
            status = PerfStationStatus.NONE

        if self.has_delivery_errors and status in (PerfStationStatus.PASSED, PerfStationStatus.NONE):
            logger.error(
                "PerfStation listener detected sample delivery loss "
                "(failedBatches=%d, droppedSamples=%d, flushTimedOut=%s); "
                "marking technical run status as ERROR",
                self._failed_batches,
                self._dropped_samples,
                self._flush_timed_out,
            )
            return PerfStationStatus.ERROR
        return status

    def _get_session(self) -> requests.Session:
        if self._session is None:
            self._session = requests.Session()
        return self._session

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
    ) -> Dict[str, Any]:
        del context

        timestamp_ms = _coerce_timestamp_ms(kw.get("start_time"), response_time)
        elapsed_ms = _coerce_non_negative_int(response_time)
        if elapsed_ms is None:
            elapsed_ms = 0

        label = str(name or "").strip() or str(request_type or "").strip() or "unknown"
        sample: Dict[str, Any] = {
            "timestamp": timestamp_ms,
            "elapsed": elapsed_ms,
            "label": label,
            "success": exception is None,
            "allThreads": self._current_user_count(),
            "hostname": self.hostname,
        }

        response_code = _extract_response_code(response)
        if response_code is not None:
            sample["responseCode"] = response_code

        response_message = _extract_response_message(response)
        if response_message is not None:
            sample["responseMessage"] = response_message

        if exception is not None:
            failure_text = str(exception).strip()
            if failure_text:
                sample["failureMessage"] = failure_text

        bytes_received = _coerce_non_negative_int(response_length)
        if bytes_received is not None:
            sample["bytes"] = bytes_received

        for kw_key, payload_key in (
            ("sent_bytes", "sentBytes"),
            ("latency", "latency"),
            ("connect", "connect"),
        ):
            optional_int = _coerce_non_negative_int(kw.get(kw_key))
            if optional_int is not None:
                sample[payload_key] = optional_int

        sut_hostname = _extract_sut_hostname(response, kw)
        if sut_hostname is not None:
            sample["sutHostname"] = sut_hostname

        return sample

    def _collect_monitor_sample(self, node_name: str) -> Optional[Dict[str, Any]]:
        if self.runner is None:
            return None
        cpu = _coerce_finite_float(getattr(self.runner, "current_cpu_usage", None))
        mem = _coerce_finite_float(getattr(self.runner, "current_memory_usage", None))
        if cpu is None or mem is None:
            return None
        return {
            "timestamp": int(round(time.time() * 1000.0)),
            "name": node_name,
            "cpu": cpu,
            "mem": mem,
        }

    def _enqueue_samples(self, items: List[Dict[str, Any]]) -> None:
        if not items:
            return
        available = self.max_buffer_size - len(self._samples)
        if available <= 0:
            self._dropped_samples += len(items)
            if not self._buffer_overflowed:
                self._buffer_overflowed = True
                logger.error(
                    "PerfStation listener sample buffer reached max_buffer_size=%d; dropping samples",
                    self.max_buffer_size,
                )
            return
        if len(items) > available:
            self._samples.extend(items[:available])
            self._dropped_samples += len(items) - available
            if not self._buffer_overflowed:
                self._buffer_overflowed = True
                logger.error(
                    "PerfStation listener sample buffer reached max_buffer_size=%d; dropping samples",
                    self.max_buffer_size,
                )
            return
        self._samples.extend(items)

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
        if not self._collection_enabled or self._run_closed:
            return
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
        self._enqueue_samples([sample])

    def _on_user_count_event(self, **_kw: Any) -> None:
        self._user_timeline.record(int(round(time.time() * 1000.0)), self._current_user_count())

    def _announce_worker_run_id(self, client_id: str, force: bool = False) -> None:
        if not self._collection_enabled or self._run_closed or self._stopping or self._run_id is None:
            return
        if not force and client_id in self._announced_workers:
            return
        if callable(getattr(self.runner, "send_message", None)):
            self.runner.send_message(
                "perfstation_listener_start",
                {"run_id": self._run_id},
                client_id=client_id,
            )
            self._announced_workers.add(client_id)

    def _on_worker_seen(self, client_id: Optional[str] = None, **_kw: Any) -> None:
        if client_id:
            cid = str(client_id)
            self._seen_workers.add(cid)
            self._announce_worker_run_id(cid)

    def _enqueue_monitor(self, entries: List[Dict[str, Any]]) -> None:
        if not entries:
            return
        self._monitor.extend(entries)
        overflow = len(self._monitor) - self.max_monitor_size
        if overflow > 0:
            del self._monitor[:overflow]
            if not self._monitor_overflowed:
                self._monitor_overflowed = True
                logger.warning(
                    "PerfStation listener monitor buffer reached max_monitor_size=%d; dropping oldest entries",
                    self.max_monitor_size,
                )

    def _reset_worker_state(self, run_id: Optional[str] = None) -> None:
        self._samples.clear()
        self._monitor.clear()
        self._in_flight_samples.clear()
        self._in_flight_monitor.clear()
        self._in_flight_seq = None
        self._dropped_samples = 0
        self._buffer_overflowed = False
        self._monitor_overflowed = False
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

    def _prepare_worker_payload(self, client_id: str) -> Dict[str, Any]:
        if not self._ack_supported and (self._in_flight_samples or self._in_flight_monitor):
            self._in_flight_samples.clear()
            self._in_flight_monitor.clear()
            self._in_flight_seq = None

        if not self._in_flight_samples and not self._in_flight_monitor:
            if self._samples:
                self._in_flight_samples.extend(self._samples)
                self._samples.clear()
            if self.enable_monitoring:
                monitor_entry = self._collect_monitor_sample(client_id or self.hostname)
                if monitor_entry is not None:
                    self._in_flight_monitor.append(monitor_entry)
            if self._in_flight_samples or self._in_flight_monitor:
                self._in_flight_seq = self._next_seq
                self._next_seq += 1

        payload: Dict[str, Any] = {}
        if self._in_flight_samples or self._in_flight_monitor:
            payload["perfstation_seq"] = self._in_flight_seq
            if self._in_flight_samples:
                payload["perfstation_samples"] = list(self._in_flight_samples)
            if self._in_flight_monitor:
                payload["perfstation_monitor"] = list(self._in_flight_monitor)

        if self._dropped_samples > 0 or self._buffer_overflowed:
            payload["perfstation_dropped_samples"] = self._dropped_samples
            payload["perfstation_buffer_overflowed"] = self._buffer_overflowed

        if payload and self._active_run_id is not None:
            payload["perfstation_run_id"] = self._active_run_id
        return payload

    def _on_report_to_master(self, client_id: str, data: Dict[str, Any]) -> None:
        payload = self._prepare_worker_payload(client_id)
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
            self._in_flight_samples.clear()
            self._in_flight_monitor.clear()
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
        client_id = str(getattr(self.runner, "client_id", None) or self.hostname)
        common_fields: Dict[str, Any] = {}
        if self._active_run_id is not None:
            common_fields["perfstation_run_id"] = self._active_run_id
        if self._dropped_samples > 0 or self._buffer_overflowed:
            common_fields["perfstation_dropped_samples"] = self._dropped_samples
            common_fields["perfstation_buffer_overflowed"] = self._buffer_overflowed

        has_in_flight = bool(self._in_flight_samples or self._in_flight_monitor)
        if has_in_flight:
            in_flight_payload: Dict[str, Any] = {
                **common_fields,
                "perfstation_seq": self._in_flight_seq,
                "final": not bool(self._samples),
                "worker_stopped": worker_stopped,
            }
            if self._in_flight_samples:
                in_flight_payload["perfstation_samples"] = list(self._in_flight_samples)
            if self._in_flight_monitor:
                in_flight_payload["perfstation_monitor"] = list(self._in_flight_monitor)
            self.runner.send_message("perfstation_listener_flush", in_flight_payload)

        if self._samples:
            batch = list(self._samples)
            self._samples.clear()
            seq = self._next_seq
            self._next_seq += 1
            final_payload: Dict[str, Any] = {
                **common_fields,
                "perfstation_seq": seq,
                "perfstation_samples": batch,
                "final": True,
                "worker_stopped": worker_stopped,
            }
            if self.enable_monitoring and not has_in_flight:
                monitor_entry = self._collect_monitor_sample(client_id)
                if monitor_entry is not None:
                    final_payload["perfstation_monitor"] = [monitor_entry]
            self.runner.send_message("perfstation_listener_flush", final_payload)
        elif not has_in_flight:
            self.runner.send_message(
                "perfstation_listener_flush",
                {**common_fields, "final": True, "worker_stopped": worker_stopped},
            )

    def _ingest_worker_payload(self, client_id: str, data: Dict[str, Any], is_final: bool = False) -> None:
        self._seen_workers.add(client_id)
        incoming_samples = data.get("perfstation_samples")
        incoming_run_id = data.get("perfstation_run_id")

        if self._run_id is not None and (
            (incoming_run_id is not None and incoming_run_id != self._run_id)
            or (incoming_samples and incoming_run_id != self._run_id)
        ):
            if incoming_samples:
                self._run_id_mismatch = True
                self._dropped_samples += len(incoming_samples)
                logger.error(
                    "PerfStation listener rejected %d samples from worker %s due to run_id mismatch "
                    "(got=%r, active=%r)",
                    len(incoming_samples),
                    client_id,
                    incoming_run_id,
                    self._run_id,
                )
            else:
                logger.warning(
                    "PerfStation listener ignored stale payload from worker %s (run_id=%r != active=%r)",
                    client_id,
                    incoming_run_id,
                    self._run_id,
                )
            self._announce_worker_run_id(client_id, force=True)
            return

        self._announce_worker_run_id(client_id)

        worker_dropped = _coerce_non_negative_int(data.get("perfstation_dropped_samples"))
        if worker_dropped:
            prev_dropped = self._worker_dropped_samples.get(client_id, 0)
            if worker_dropped > prev_dropped:
                self._worker_dropped_samples[client_id] = worker_dropped
        if data.get("perfstation_buffer_overflowed"):
            self._buffer_overflowed = True

        if is_final and bool(data.get("worker_stopped", True)):
            self._drained_workers.add(client_id)
        if not self._collection_enabled or self._run_closed or self._stopping:
            late_samples = data.get("perfstation_samples") or []
            if late_samples:
                self._dropped_samples += len(late_samples)
                logger.warning(
                    "PerfStation listener dropped %d late samples from worker %s after stream closed",
                    len(late_samples),
                    client_id,
                )
            return

        now_ms = int(round(time.time() * 1000.0))
        self._user_timeline.record(now_ms, self._current_user_count())

        seq = data.get("perfstation_seq")
        if seq is not None:
            if callable(getattr(self.runner, "send_message", None)):
                ack_payload: Dict[str, Any] = {"seq": seq}
                if self._run_id is not None:
                    ack_payload["run_id"] = self._run_id
                self.runner.send_message("perfstation_listener_ack", ack_payload, client_id=client_id)
            if seq <= self._last_worker_seq.get(client_id, 0):
                return
            self._last_worker_seq[client_id] = seq

        incoming_samples = data.get("perfstation_samples")
        if incoming_samples:
            for sample in incoming_samples:
                sample_ts = _coerce_timestamp_ms_value(sample.get("timestamp"))
                worker_vu = _coerce_non_negative_int(sample.get("allThreads")) or 0
                resolved_vu = (
                    self._user_timeline.lookup(sample_ts, fallback_vu=worker_vu)
                    if sample_ts is not None
                    else (self._current_user_count() or worker_vu)
                )
                sample["allThreads"] = resolved_vu
            self._enqueue_samples(incoming_samples)

        monitor_payload = data.get("perfstation_monitor")
        if isinstance(monitor_payload, list):
            self._enqueue_monitor(monitor_payload)
        elif isinstance(monitor_payload, dict):
            self._enqueue_monitor([monitor_payload])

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

    def _start_run(self) -> None:
        url = (
            f"{self.backend_url}/api/v1/projects/"
            f"{quote(self.project_name, safe='')}/scenarios/"
            f"{quote(self.scenario_name, safe='')}/items/start-async"
        )
        headers: Dict[str, str] = {"x-access-token": self.api_token or ""}
        if self.idempotency_key:
            headers["Idempotency-Key"] = self.idempotency_key

        payload: Dict[str, Any] = {
            "environment": self.environment,
        }
        optional_fields = {
            "hostname": self.hostname,
            "note": self.note,
            "resourcesLink": self.resources_link,
            "keepTestRunsPeriod": self.keep_test_runs_period,
            "sourceSystem": self.source_system,
            "sourceRunId": self.source_run_id,
        }
        for key, value in optional_fields.items():
            if value is not None and value != "":
                payload[key] = value

        response = self._get_session().post(
            url,
            json=payload,
            headers=headers,
            timeout=self.request_timeout,
        )
        response.raise_for_status()
        body = response.json()

        item_id = body.get("itemId")
        ingestion_token = body.get("ingestionToken")
        if not item_id or not ingestion_token:
            raise RuntimeError(
                "PerfStation start-async response did not provide both itemId and ingestionToken "
                f"(reportStatus={body.get('reportStatus')!r})"
            )

        self._item_id = str(item_id)
        self._ingestion_token = str(ingestion_token)
        logger.info("PerfStation async test run started (itemId=%s)", self._item_id)

    def _stop_run(self, use_shared_session: bool = True) -> None:
        if not self._item_id:
            return
        url = (
            f"{self.backend_url}/api/v1/projects/"
            f"{quote(self.project_name, safe='')}/scenarios/"
            f"{quote(self.scenario_name, safe='')}/items/"
            f"{quote(self._item_id, safe='')}/stop-async"
        )
        headers = {"x-access-token": self.api_token or ""}
        payload = {"status": self.get_test_status()}
        if use_shared_session:
            response = self._get_session().post(
                url,
                json=payload,
                headers=headers,
                timeout=self.request_timeout,
            )
        else:
            response = requests.post(
                url,
                json=payload,
                headers=headers,
                timeout=self.request_timeout,
            )
        response.raise_for_status()
        logger.info(
            "PerfStation async test run stopped (itemId=%s, sentSamples=%d, failedBatches=%d, droppedSamples=%d)",
            self._item_id,
            self._sent_samples,
            self._failed_batches,
            self._dropped_samples,
        )

    def _send_batch(
        self,
        samples: List[Dict[str, Any]],
        monitor: List[Dict[str, Any]],
    ) -> None:
        if not samples or not self._item_id or not self._ingestion_token or self._run_closed:
            return

        payload: Dict[str, Any] = {
            "itemId": self._item_id,
            "samples": samples,
        }
        if monitor:
            payload["monitor"] = monitor

        url = f"{self.listener_url}/api/v1/test-run/log-samples"
        headers = {"x-access-token": self._ingestion_token}

        try:
            response = self._get_session().post(
                url,
                json=payload,
                headers=headers,
                timeout=self.request_timeout,
            )
        except requests.RequestException as exc:
            # Listener requests are not deduplicated; avoid blind retries when outcome is unknown.
            self._failed_batches += 1
            self._dropped_samples += len(samples)
            logger.error(
                "PerfStation listener request failed (%d samples): %s",
                len(samples),
                exc,
            )
            return

        if response.status_code == 201:
            self._sent_samples += len(samples)
            return

        if response.status_code == 409:
            self._run_closed = True
            self._failed_batches += 1
            self._dropped_samples += len(samples)
            logger.warning(
                "PerfStation listener rejected batch with 409 Conflict (%s); stopping stream",
                response.text.strip(),
            )
            return

        self._failed_batches += 1
        self._dropped_samples += len(samples)
        logger.error(
            "PerfStation listener returned HTTP %s (%d samples): %s",
            response.status_code,
            len(samples),
            response.text[:300],
        )

    def _drain_pending_batches(self, force: bool) -> bool:
        sent_any = False
        while self._samples and not self._run_closed:
            if not force and len(self._samples) < self.flush_size:
                break
            chunk_size = min(self.flush_size, MAX_BATCH_SIZE)
            samples_chunk = self._samples[:chunk_size]
            del self._samples[:chunk_size]

            monitor_chunk = self._monitor[:MAX_BATCH_SIZE]
            del self._monitor[:MAX_BATCH_SIZE]

            self._send_batch(samples_chunk, monitor_chunk)
            sent_any = True
        return sent_any

    def _flush_loop(self) -> None:
        gevent = _get_gevent()
        last_flush = time.monotonic()
        while not self._run_closed:
            now = time.monotonic()
            should_flush = (
                len(self._samples) >= self.flush_size
                or self._stopping
                or (bool(self._samples) and (now - last_flush) >= self.flush_interval)
            )
            if should_flush and self._samples:
                self._drain_pending_batches(force=True)
                last_flush = time.monotonic()

            if self._stopping and not self._samples:
                break

            gevent.sleep(min(0.1, self.flush_interval))

        if self._run_closed and self._samples:
            self._dropped_samples += len(self._samples)
            self._samples.clear()
        self._monitor.clear()

    def _monitor_loop(self) -> None:
        gevent = _get_gevent()
        node_name = "master" if _is_master_runner(self.runner) else self.hostname
        while not self._stopping and not self._run_closed:
            self._user_timeline.record(int(round(time.time() * 1000.0)), self._current_user_count())
            entry = self._collect_monitor_sample(node_name)
            if entry is not None:
                self._enqueue_monitor([entry])
            gevent.sleep(self.monitor_interval)

    def _on_test_start(self, environment: Any = None, **kw: Any) -> None:
        del environment, kw
        self._samples.clear()
        self._monitor.clear()
        self._last_worker_seq.clear()
        self._worker_dropped_samples.clear()
        self._seen_workers.clear()
        self._announced_workers.clear()
        self._drained_workers.clear()
        self._user_timeline.clear()
        self._user_timeline.record(int(round(time.time() * 1000.0)), self._current_user_count())
        self._run_id = uuid.uuid4().hex
        self._item_id = None
        self._ingestion_token = None
        self._stopping = False
        self._run_closed = False
        self._collection_enabled = True
        self._flush_timed_out = False
        self._incomplete_worker_drain = False
        self._run_id_mismatch = False
        self._buffer_overflowed = False
        self._monitor_overflowed = False
        self._failed_batches = 0
        self._dropped_samples = 0
        self._sent_samples = 0

        try:
            self._start_run()
        except Exception:
            self._collection_enabled = False
            self._run_closed = True
            self._samples.clear()
            self._monitor.clear()
            if self._session is not None:
                self._session.close()
                self._session = None
            logger.exception("Failed to start async test run in PerfStation; sample collection disabled")
            raise

        clients = getattr(self.runner, "clients", None)
        if isinstance(clients, MutableMapping):
            for worker_id in list(clients.keys()):
                self._announce_worker_run_id(str(worker_id), force=True)

        gevent = _get_gevent()
        self._flush_greenlet = gevent.spawn(self._flush_loop)
        if self.enable_monitoring:
            self._monitor_greenlet = gevent.spawn(self._monitor_loop)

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
                self.runner.send_message("perfstation_listener_drain", drain_payload, client_id=worker_id)
            deadline = time.monotonic() + self.stop_wait_seconds
            while time.monotonic() < deadline:
                if target_workers.issubset(self._drained_workers):
                    return
                _sleep(min(0.05, max(0.0, deadline - time.monotonic())))
            missing = target_workers - self._drained_workers
            if missing:
                self._incomplete_worker_drain = True
                logger.error(
                    "PerfStation listener timed out waiting for final flush from %d worker(s)",
                    len(missing),
                )
        elif self.stop_wait_seconds > 0:
            _sleep(self.stop_wait_seconds)

    def _on_test_stop(self, environment: Any = None, **kw: Any) -> None:
        del environment, kw
        if not self._item_id:
            self._collection_enabled = False
            self._samples.clear()
            self._monitor.clear()
            if self._session is not None:
                self._session.close()
                self._session = None
            return

        if _is_master_runner(self.runner):
            self._drain_workers()

        self._stopping = True

        if self._monitor_greenlet is not None:
            self._monitor_greenlet.join(timeout=5.0)
            self._monitor_greenlet = None

        flush_still_alive = False
        if self._flush_greenlet is not None:
            self._flush_greenlet.join(timeout=self.shutdown_timeout)
            if _is_greenlet_alive(self._flush_greenlet):
                self._run_closed = True
                self._flush_timed_out = True
                if self._samples:
                    self._dropped_samples += len(self._samples)
                    self._samples.clear()
                logger.error(
                    "PerfStation flush greenlet did not finish within shutdown_timeout=%.2fs; "
                    "aborting remaining stream",
                    self.shutdown_timeout,
                )
                kill_fn = getattr(self._flush_greenlet, "kill", None)
                if callable(kill_fn):
                    kill_fn(block=True)
                flush_still_alive = _is_greenlet_alive(self._flush_greenlet)
            self._flush_greenlet = None

        try:
            self._stop_run(use_shared_session=not flush_still_alive)
        finally:
            if self._session is not None:
                if not flush_still_alive:
                    self._session.close()
                self._session = None

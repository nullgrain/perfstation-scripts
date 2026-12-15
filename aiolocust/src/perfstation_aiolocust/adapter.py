from __future__ import annotations

import logging
import os
import socket
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from perfstation_aiolocust.jtl_writer import JtlUploadConfig, JtlWriterSink, upload_jtl_to_perfstation
from perfstation_aiolocust.listener_client import STATUS_INCOMPLETE, STATUS_NONE, PerfStationListenerSink
from perfstation_aiolocust.span_processor import PerfStationSpanProcessor

logger = logging.getLogger(__name__)


@dataclass(slots=True)
class PerfStationAdapterHandle:
    """Handle returned by ``enable_*`` functions for inspecting state or testing."""

    mode: str
    processor: PerfStationSpanProcessor
    sink: JtlWriterSink | PerfStationListenerSink
    upload_result: dict[str, Any] | None = None


def _resolve_events_module(events_module: Any | None) -> Any:
    if events_module is not None:
        return events_module
    from aiolocust import events  # type: ignore[import-not-found]

    return events


def _resolve_tracer_provider(tracer_provider: Any | None) -> Any:
    if tracer_provider is not None:
        return tracer_provider
    from opentelemetry import trace

    return trace.get_tracer_provider()


def _attach_processor_once(provider: Any, processor: PerfStationSpanProcessor) -> None:
    if not hasattr(provider, "add_span_processor"):
        raise RuntimeError(
            "Active OpenTelemetry TracerProvider does not implement add_span_processor(); "
            "ensure aiolocust telemetry is configured before runner startup."
        )
    provider.add_span_processor(processor)


def _fail_process(runner: Any) -> None:
    """Make aiolocust exit with an error.

    aiolocust logs an exception from an event handler and continues, so without this
    a CI job passes although PerfStation did not get the results.
    """
    if not getattr(runner, "exit_code", None):
        runner.exit_code = 1


def _require_source_pair(source_system: str | None, source_run_id: str | None) -> None:
    if bool(source_system) != bool(source_run_id):
        raise ValueError("source_system and source_run_id must be provided together")


def enable_jtl_export(
    output_path: str | Path,
    *,
    hostname: str | None = None,
    flush_every: int = 500,
    upload_config: JtlUploadConfig | None = None,
    tracer_provider: Any | None = None,
    events_module: Any | None = None,
) -> PerfStationAdapterHandle:
    """Register aiolocust hooks to export per-request samples to a PerfStation JTL CSV/gzip file."""
    if upload_config is not None:
        _require_source_pair(upload_config.source_system, upload_config.source_run_id)
    events = _resolve_events_module(events_module)
    resolved_hostname = hostname if hostname is not None else socket.gethostname()
    sink = JtlWriterSink(output_path=output_path, flush_every=flush_every)
    processor = PerfStationSpanProcessor(sink.enqueue, hostname=resolved_hostname)
    handle = PerfStationAdapterHandle(mode="jtl", processor=processor, sink=sink)

    state = {"registered": False}

    async def on_startup(runner: Any) -> None:
        if state["registered"]:
            return
        try:
            sink.start()
            processor.bind_runner(runner)
            provider = _resolve_tracer_provider(tracer_provider)
            _attach_processor_once(provider, processor)
        except Exception:
            _fail_process(runner)
            raise
        state["registered"] = True
        logger.info("PerfStation JTL export enabled -> %s", sink.output_path)

    async def on_shutdown_completed(runner: Any) -> None:
        sink.close()
        if not state["registered"]:
            return
        if sink.is_incomplete:
            _fail_process(runner)
            logger.error(
                "PerfStation JTL export is incomplete (%d samples in %s)%s",
                sink.samples_written,
                sink.output_path,
                "; the file was not uploaded" if upload_config is not None else "",
            )
            return
        logger.info("PerfStation JTL export flushed %d samples to %s", sink.samples_written, sink.output_path)
        if upload_config is not None:
            try:
                handle.upload_result = upload_jtl_to_perfstation(sink.output_path, upload_config)
            except Exception:
                _fail_process(runner)
                raise
            logger.info("PerfStation JTL uploaded -> itemId=%s", handle.upload_result.get("itemId"))

    events.startup.add_listener(on_startup)
    events.shutdown_completed.add_listener(on_shutdown_completed)
    return handle


def _derive_run_status(runner: Any) -> str:
    if getattr(runner, "exit_code", None):
        return STATUS_INCOMPLETE
    # aiolocust does not tell an interrupted run (Ctrl-C, SIGTERM) from a finished one.
    return STATUS_NONE


def enable_listener_streaming(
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
    batch_size: int = 500,
    flush_interval_s: float = 1.0,
    enable_host_monitor: bool = False,
    monitor_interval_s: float = 5.0,
    tracer_provider: Any | None = None,
    events_module: Any | None = None,
) -> PerfStationAdapterHandle:
    """Register aiolocust hooks to stream samples live to the PerfStation Listener."""
    _require_source_pair(source_system, source_run_id)
    events = _resolve_events_module(events_module)
    resolved_hostname = hostname if hostname is not None else socket.gethostname()
    sink = PerfStationListenerSink(
        backend_url=backend_url,
        listener_url=listener_url,
        api_token=api_token,
        project=project,
        scenario=scenario,
        environment=environment,
        hostname=resolved_hostname,
        note=note,
        resources_link=resources_link,
        source_system=source_system,
        source_run_id=source_run_id,
        idempotency_key=idempotency_key,
        batch_size=batch_size,
        flush_interval_s=flush_interval_s,
        enable_host_monitor=enable_host_monitor,
        monitor_interval_s=monitor_interval_s,
    )
    processor = PerfStationSpanProcessor(sink.enqueue, hostname=resolved_hostname)
    handle = PerfStationAdapterHandle(mode="listener", processor=processor, sink=sink)
    state = {"registered": False}

    async def on_startup(runner: Any) -> None:
        if state["registered"]:
            return
        try:
            sink.start_run()
            processor.bind_runner(runner)
            provider = _resolve_tracer_provider(tracer_provider)
            _attach_processor_once(provider, processor)
        except Exception:
            _fail_process(runner)
            raise
        state["registered"] = True
        logger.info("PerfStation listener streaming started (itemId=%s)", sink.item_id)

    async def on_shutdown_completed(runner: Any) -> None:
        try:
            sink.stop_run(status=_derive_run_status(runner))
        except Exception:
            _fail_process(runner)
            raise
        if not state["registered"]:
            return
        if sink.has_delivery_errors:
            _fail_process(runner)
        logger.info(
            "PerfStation listener streaming finished (itemId=%s, sent=%d, failed=%d)",
            sink.item_id,
            sink.samples_sent,
            sink.samples_failed,
        )

    events.startup.add_listener(on_startup)
    events.shutdown_completed.add_listener(on_shutdown_completed)
    return handle


def _require_env(name: str) -> str:
    value = os.getenv(name, "").strip()
    if not value:
        raise ValueError(f"Missing required environment variable: {name}")
    return value


def enable_from_env(
    *,
    tracer_provider: Any | None = None,
    events_module: Any | None = None,
) -> PerfStationAdapterHandle:
    """Configure PerfStation integration from ``PERFSTATION_*`` environment variables."""
    mode = os.getenv("PERFSTATION_MODE", "jtl").strip().lower()
    hostname = os.getenv("PERFSTATION_HOSTNAME") or None
    source_system = os.getenv("PERFSTATION_SOURCE_SYSTEM") or None
    source_run_id = os.getenv("PERFSTATION_SOURCE_RUN_ID") or None
    idempotency_key = os.getenv("PERFSTATION_IDEMPOTENCY_KEY") or None

    if mode == "jtl":
        output_path = os.getenv("PERFSTATION_JTL_PATH", "results.jtl.gz")
        upload_config: JtlUploadConfig | None = None
        if os.getenv("PERFSTATION_UPLOAD", "").strip().lower() in {"1", "true", "yes"}:
            upload_config = JtlUploadConfig(
                backend_url=_require_env("PERFSTATION_BACKEND_URL"),
                api_token=_require_env("PERFSTATION_API_TOKEN"),
                project=_require_env("PERFSTATION_PROJECT"),
                scenario=_require_env("PERFSTATION_SCENARIO"),
                environment=_require_env("PERFSTATION_ENVIRONMENT"),
                name=os.getenv("PERFSTATION_RUN_NAME") or None,
                hostname=hostname,
                note=os.getenv("PERFSTATION_NOTE") or None,
                resources_link=os.getenv("PERFSTATION_RESOURCES_LINK") or None,
                source_system=source_system,
                source_run_id=source_run_id,
                idempotency_key=idempotency_key,
                monitoring_path=os.getenv("PERFSTATION_MONITORING_PATH") or None,
            )
        return enable_jtl_export(
            output_path,
            hostname=hostname,
            upload_config=upload_config,
            tracer_provider=tracer_provider,
            events_module=events_module,
        )

    if mode == "listener":
        enable_monitor = os.getenv("PERFSTATION_ENABLE_HOST_MONITOR", "").strip().lower() in {"1", "true", "yes"}
        batch_size = int(os.getenv("PERFSTATION_BATCH_SIZE", "500"))
        flush_interval_s = float(os.getenv("PERFSTATION_FLUSH_INTERVAL_S", "1.0"))
        return enable_listener_streaming(
            backend_url=_require_env("PERFSTATION_BACKEND_URL"),
            listener_url=_require_env("PERFSTATION_LISTENER_URL"),
            api_token=_require_env("PERFSTATION_API_TOKEN"),
            project=_require_env("PERFSTATION_PROJECT"),
            scenario=_require_env("PERFSTATION_SCENARIO"),
            environment=_require_env("PERFSTATION_ENVIRONMENT"),
            hostname=hostname,
            note=os.getenv("PERFSTATION_NOTE") or None,
            resources_link=os.getenv("PERFSTATION_RESOURCES_LINK") or None,
            source_system=source_system,
            source_run_id=source_run_id,
            idempotency_key=idempotency_key,
            batch_size=batch_size,
            flush_interval_s=flush_interval_s,
            enable_host_monitor=enable_monitor,
            tracer_provider=tracer_provider,
            events_module=events_module,
        )

    raise ValueError(f"Unsupported PERFSTATION_MODE '{mode}'. Expected 'jtl' or 'listener'.")

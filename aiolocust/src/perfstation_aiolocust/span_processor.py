from __future__ import annotations

import logging
import socket
from collections.abc import Callable
from typing import Any

from perfstation_aiolocust.sample import PerfStationSample, sample_from_span

try:
    from opentelemetry.sdk.trace import SpanProcessor as _OtelSpanProcessor
except ImportError:  # pragma: no cover - fallback when OTel SDK is absent at import time
    _OtelSpanProcessor = object  # type: ignore[misc, assignment]

logger = logging.getLogger(__name__)


class PerfStationSpanProcessor(_OtelSpanProcessor):  # type: ignore[misc, valid-type]
    """Non-blocking OpenTelemetry SpanProcessor forwarding aiolocust spans to a sink."""

    def __init__(
        self,
        enqueue: Callable[[PerfStationSample], None],
        *,
        hostname: str | None = None,
    ) -> None:
        self._enqueue = enqueue
        self._hostname = hostname if hostname is not None else socket.gethostname()
        self._runner: Any = None

    def bind_runner(self, runner: Any) -> None:
        """Attach the active ``aiolocust.Runner`` so each span captures ``current_user_count``."""
        self._runner = runner

    def on_start(self, span: Any, parent_context: Any = None) -> None:
        return None

    def on_end(self, span: Any) -> None:
        try:
            all_threads = max(0, int(getattr(self._runner, "current_user_count", 0) or 0))
            sample = sample_from_span(span, all_threads=all_threads, hostname=self._hostname)
            if sample is not None:
                self._enqueue(sample)
        except Exception:
            logger.exception("Failed to process aiolocust span for PerfStation")

    def shutdown(self) -> None:
        return None

    def force_flush(self, timeout_millis: int = 30000) -> bool:
        return True

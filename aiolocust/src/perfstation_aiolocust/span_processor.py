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
        """Attach the active ``aiolocust.Runner`` so each sample gets the number of active users."""
        len(runner.running_users)  # Fail at startup, not for each span, if aiolocust changes this attribute.
        self._runner = runner

    def on_start(self, span: Any, parent_context: Any = None) -> None:
        return None

    def on_end(self, span: Any) -> None:
        try:
            if self._is_cancelled_by_shutdown(span):
                return
            # Not current_user_count: that is the planned count, and it also includes users that crashed.
            all_threads = len(self._runner.running_users)
            sample = sample_from_span(span, all_threads=all_threads, hostname=self._hostname)
            if sample is not None:
                self._enqueue(sample)
        except Exception:
            logger.exception("Failed to process aiolocust span for PerfStation")

    def _is_cancelled_by_shutdown(self, span: Any) -> bool:
        """True for a request that aiolocust cancelled when it stopped its event loops.

        During the test, a cancelled request is a real failure: ``asyncio.timeout()`` in a locustfile gives one.
        """
        attributes = getattr(span, "attributes", None) or {}
        return not self._runner.running and attributes.get("error.type") == "CancelledError"

    def shutdown(self) -> None:
        return None

    def force_flush(self, timeout_millis: int = 30000) -> bool:
        return True

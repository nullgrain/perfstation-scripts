from __future__ import annotations

from dataclasses import dataclass
from typing import Any
from urllib.parse import urlparse

AIOLOCUST_SCOPE_NAME = "aiolocust"

JTL_HEADERS: tuple[str, ...] = (
    "timeStamp",
    "elapsed",
    "label",
    "responseCode",
    "success",
    "failureMessage",
    "allThreads",
    "URL",
    "Hostname",
)


@dataclass(slots=True)
class PerfStationSample:
    """Normalized per-request sample matching the PerfStation ingestion contract."""

    timestamp: int
    elapsed: int
    label: str
    success: bool
    all_threads: int
    response_code: str | None = None
    failure_message: str | None = None
    url: str | None = None
    sut_hostname: str | None = None
    hostname: str | None = None

    def to_jtl_row(self) -> list[str]:
        """Return CSV fields ordered according to ``JTL_HEADERS``."""
        return [
            str(self.timestamp),
            str(self.elapsed),
            self.label,
            self.response_code or "",
            "true" if self.success else "false",
            self.failure_message or "",
            str(self.all_threads),
            self.url or "",
            self.hostname or "",
        ]

    def to_listener_dict(self) -> dict[str, Any]:
        """Return a JSON-serializable payload matching listener ``Sample`` schema."""
        payload: dict[str, Any] = {
            "timestamp": self.timestamp,
            "elapsed": self.elapsed,
            "label": self.label,
            "success": self.success,
            "allThreads": self.all_threads,
        }
        if self.response_code:
            payload["responseCode"] = self.response_code
        if self.failure_message:
            payload["failureMessage"] = self.failure_message
        if self.hostname:
            payload["hostname"] = self.hostname
        if self.sut_hostname:
            payload["sutHostname"] = self.sut_hostname
        return payload


def _is_error_status(status: Any) -> bool:
    if status is None:
        return False
    status_code = getattr(status, "status_code", None)
    if status_code is None:
        return False
    name = getattr(status_code, "name", None)
    if isinstance(name, str):
        return name == "ERROR"
    return str(status_code) == "StatusCode.ERROR"


def _extract_failure_message(span: Any) -> str:
    events = getattr(span, "events", None) or ()
    for event in events:
        if getattr(event, "name", None) == "exception":
            attrs = getattr(event, "attributes", None) or {}
            exc_type = attrs.get("exception.type")
            exc_msg = attrs.get("exception.message")
            if exc_type and exc_msg:
                return f"{exc_type}: {exc_msg}"
            if exc_msg:
                return str(exc_msg)
            if exc_type:
                return str(exc_type)
    status = getattr(span, "status", None)
    description = getattr(status, "description", None)
    if isinstance(description, str) and description.strip():
        return description.strip()
    return "Request failed"


def _extract_sut_hostname(url: str | None) -> str | None:
    if not url:
        return None
    try:
        parsed = urlparse(url)
    except ValueError:
        return None
    host = parsed.hostname
    if host and host.strip():
        return host.strip()
    return None


def sample_from_span(
    span: Any,
    all_threads: int,
    hostname: str | None = None,
) -> PerfStationSample | None:
    """Convert an ended OpenTelemetry ``ReadableSpan`` from ``aiolocust`` into a ``PerfStationSample``.

    Returns ``None`` for spans outside the ``aiolocust`` instrumentation scope,
    incomplete spans without timestamps, or spans with an empty label.
    """
    scope = getattr(span, "instrumentation_scope", None)
    if not scope or getattr(scope, "name", None) != AIOLOCUST_SCOPE_NAME:
        return None

    start_time = getattr(span, "start_time", None)
    end_time = getattr(span, "end_time", None)
    if start_time is None or end_time is None:
        return None

    raw_name = getattr(span, "name", None)
    if not isinstance(raw_name, str) or not raw_name.strip():
        return None
    label = raw_name.strip()

    timestamp = max(0, int(start_time) // 1_000_000)
    elapsed = max(0, round((int(end_time) - int(start_time)) / 1_000_000))
    success = not _is_error_status(getattr(span, "status", None))

    attrs = getattr(span, "attributes", None) or {}
    raw_status = attrs.get("http.status")
    response_code = str(raw_status).strip() if raw_status is not None and str(raw_status).strip() else None

    raw_url = attrs.get("http.url") or attrs.get("url.full")
    url = str(raw_url).strip() if raw_url is not None and str(raw_url).strip() else None
    sut_hostname = _extract_sut_hostname(url)

    failure_message = None if success else _extract_failure_message(span)
    clean_hostname = hostname.strip() if isinstance(hostname, str) and hostname.strip() else None

    return PerfStationSample(
        timestamp=timestamp,
        elapsed=elapsed,
        label=label,
        success=success,
        all_threads=max(0, int(all_threads)),
        response_code=response_code,
        failure_message=failure_message,
        url=url,
        sut_hostname=sut_hostname,
        hostname=clean_hostname,
    )

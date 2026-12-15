from __future__ import annotations

import unittest
from dataclasses import dataclass, field
from enum import Enum
from typing import Any

from perfstation_aiolocust.sample import JTL_HEADERS, sample_from_span


class FakeStatusCode(Enum):
    UNSET = 0
    OK = 1
    ERROR = 2


@dataclass
class FakeScope:
    name: str


@dataclass
class FakeStatus:
    status_code: FakeStatusCode = FakeStatusCode.UNSET
    description: str | None = None


@dataclass
class FakeEvent:
    name: str
    attributes: dict[str, Any] = field(default_factory=dict)


@dataclass
class FakeSpan:
    name: str
    start_time: int | None
    end_time: int | None
    instrumentation_scope: FakeScope | None = field(default_factory=lambda: FakeScope("aiolocust"))
    status: FakeStatus = field(default_factory=FakeStatus)
    attributes: dict[str, Any] = field(default_factory=dict)
    events: tuple[FakeEvent, ...] = ()


class SampleConversionTests(unittest.TestCase):
    def test_converts_successful_aiolocust_span(self) -> None:
        span = FakeSpan(
            name="GET /health",
            start_time=1_770_001_445_123_000_000,
            end_time=1_770_001_445_210_400_000,
            status=FakeStatus(FakeStatusCode.UNSET),
            attributes={
                "http.method": "GET",
                "http.url": "https://api.example.com:8443/health?full=1",
                "http.status": 200,
            },
        )
        sample = sample_from_span(span, all_threads=12, hostname="loadgen-01")
        self.assertIsNotNone(sample)
        assert sample is not None
        self.assertEqual(sample.timestamp, 1_770_001_445_123)
        self.assertEqual(sample.elapsed, 87)
        self.assertEqual(sample.label, "GET /health")
        self.assertTrue(sample.success)
        self.assertEqual(sample.all_threads, 12)
        self.assertEqual(sample.response_code, "200")
        self.assertEqual(sample.sut_hostname, "api.example.com")
        self.assertEqual(sample.hostname, "loadgen-01")
        self.assertIsNone(sample.failure_message)

        row = sample.to_jtl_row()
        self.assertEqual(len(row), len(JTL_HEADERS))
        self.assertEqual(
            row,
            [
                "1770001445123",
                "87",
                "GET /health",
                "200",
                "true",
                "",
                "12",
                "https://api.example.com:8443/health?full=1",
                "loadgen-01",
            ],
        )

        listener_dict = sample.to_listener_dict()
        self.assertEqual(
            listener_dict,
            {
                "timestamp": 1_770_001_445_123,
                "elapsed": 87,
                "label": "GET /health",
                "success": True,
                "allThreads": 12,
                "responseCode": "200",
                "hostname": "loadgen-01",
                "sutHostname": "api.example.com",
            },
        )
        # Never synthesize zero values or JSON nulls for unmeasured fields.
        for forbidden in ("bytes", "sentBytes", "latency", "connect", "grpThreads", "failureMessage"):
            self.assertNotIn(forbidden, listener_dict)

    def test_ignores_non_aiolocust_scope_spans(self) -> None:
        instrumented_span = FakeSpan(
            name="HTTP GET",
            start_time=1_770_001_445_000_000_000,
            end_time=1_770_001_445_050_000_000,
            instrumentation_scope=FakeScope("opentelemetry.instrumentation.aiohttp_client"),
        )
        self.assertIsNone(sample_from_span(instrumented_span, all_threads=5))

    def test_ignores_incomplete_or_blank_label_spans(self) -> None:
        self.assertIsNone(
            sample_from_span(
                FakeSpan(name="GET /", start_time=None, end_time=100),
                all_threads=1,
            )
        )
        self.assertIsNone(
            sample_from_span(
                FakeSpan(name="   ", start_time=1_000_000, end_time=2_000_000),
                all_threads=1,
            )
        )

    def test_extracts_exception_event_for_failed_span(self) -> None:
        span = FakeSpan(
            name="POST /orders",
            start_time=1_770_001_446_000_000_000,
            end_time=1_770_001_446_500_000_000,
            status=FakeStatus(FakeStatusCode.ERROR, "500, message='Internal Server Error'"),
            attributes={"http.status": 500, "http.url": "http://localhost:8080/orders"},
            events=(
                FakeEvent(
                    name="exception",
                    attributes={
                        "exception.type": "ClientResponseError",
                        "exception.message": "500 Internal Server Error",
                    },
                ),
            ),
        )
        sample = sample_from_span(span, all_threads=4)
        assert sample is not None
        self.assertFalse(sample.success)
        self.assertEqual(sample.response_code, "500")
        self.assertEqual(sample.failure_message, "ClientResponseError: 500 Internal Server Error")
        self.assertEqual(sample.to_listener_dict()["failureMessage"], "ClientResponseError: 500 Internal Server Error")

    def test_falls_back_to_status_description_when_exception_event_missing(self) -> None:
        span = FakeSpan(
            name="GET /timeout",
            start_time=1_770_001_446_000_000_000,
            end_time=1_770_001_447_000_000_000,
            status=FakeStatus(FakeStatusCode.ERROR, "TimeoutError"),
        )
        sample = sample_from_span(span, all_threads=0)
        assert sample is not None
        self.assertFalse(sample.success)
        self.assertEqual(sample.failure_message, "TimeoutError")
        payload = sample.to_listener_dict()
        self.assertNotIn("responseCode", payload)
        self.assertNotIn("sutHostname", payload)
        self.assertNotIn("hostname", payload)


if __name__ == "__main__":
    unittest.main()

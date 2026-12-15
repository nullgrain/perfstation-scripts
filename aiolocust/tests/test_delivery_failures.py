"""The run must not look successful when PerfStation did not get all results."""

from __future__ import annotations

import asyncio
import gzip
import json
import logging
import tempfile
import threading
import tracemalloc
import unittest
from dataclasses import replace
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest.mock import Mock, patch

from perfstation_aiolocust.adapter import enable_jtl_export, enable_listener_streaming
from perfstation_aiolocust.jtl_writer import JtlUploadConfig, JtlWriterSink, _multipart_form_data
from perfstation_aiolocust.listener_client import MonitorSample
from perfstation_aiolocust.sample import PerfStationSample
from test_adapter_lifecycle import FakeEventsModule, FakeRunner, FakeSpan, FakeTracerProvider

UPLOAD = JtlUploadConfig(
    backend_url="http://127.0.0.1:1", api_token="t", project="p", scenario="s", environment="staging"
)


def make_span(**attributes: Any) -> FakeSpan:
    return FakeSpan(
        name="GET /",
        start_time=1_770_001_445_000_000_000,
        end_time=1_770_001_445_010_000_000,
        attributes=attributes,
    )


class FakePerfStation:
    """Local backend and listener.

    ``responses`` maps the end of a path to the status codes of its requests; the last code repeats.
    """

    def __init__(self, start: dict[str, Any] | None = None, upload: bytes = b"{}", **responses: list[int]) -> None:
        self.stops: list[dict[str, Any]] = []
        self.batches: list[dict[str, Any]] = []
        outer = self
        start = start or {"itemId": "item-1", "ingestionToken": "token"}

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"name": "s", "data": [], "total": 0}')

            def do_POST(self) -> None:  # noqa: N802
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                key = self.path.rsplit("/", 1)[-1].replace("-", "_")
                if key == "stop_async":
                    outer.stops.append(json.loads(raw))
                if key == "log_samples":
                    outer.batches.append(json.loads(raw))
                codes = responses.get(key, [201])
                self.send_response(codes.pop(0) if len(codes) > 1 else codes[0])
                self.send_header("Location", self.path)
                self.end_headers()
                self.wfile.write({"start_async": json.dumps(start).encode(), "items": upload}.get(key, b""))

            def log_message(self, format: str, *args: object) -> None:
                return

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"

    def __enter__(self) -> FakePerfStation:
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return self

    def __exit__(self, *exc: object) -> None:
        self.server.shutdown()
        self.server.server_close()


class DeliveryFailureTests(unittest.TestCase):
    def setUp(self) -> None:
        logging.disable(logging.CRITICAL)
        self.addCleanup(logging.disable, logging.NOTSET)
        tmpdir = tempfile.TemporaryDirectory()
        self.addCleanup(tmpdir.cleanup)
        self.tmp = Path(tmpdir.name)
        self.events = FakeEventsModule()
        self.provider = FakeTracerProvider()
        self.runner = FakeRunner(running_users=range(1))

    def run_test(self, spans: int = 1) -> None:
        """Fire the events as aiolocust does: an exception from a handler does not stop the run."""

        async def scenario() -> None:
            for hook in (self.events.startup, self.events.shutdown_completed):
                try:
                    await hook.fire(self.runner)
                except Exception:
                    pass
                if hook is self.events.startup:
                    for _ in range(spans):
                        self.provider.emit(make_span())

        asyncio.run(scenario())

    def export(self, path: Path, upload: JtlUploadConfig | None = None) -> Any:
        return enable_jtl_export(
            path, upload_config=upload, tracer_provider=self.provider, events_module=self.events
        )

    def stream(self, url: str, **kwargs: Any) -> Any:
        return enable_listener_streaming(
            url, url, "token", "p", "s", "staging",
            flush_interval_s=0.05, tracer_provider=self.provider, events_module=self.events, **kwargs,
        )

    def test_jtl_file_that_cannot_be_opened_fails_the_process(self) -> None:
        (self.tmp / "file").write_text("")
        self.export(self.tmp / "file" / "results.jtl")
        self.run_test()
        self.assertEqual(self.runner.exit_code, 1)

    def test_incomplete_jtl_is_not_uploaded(self) -> None:
        handle = self.export(self.tmp / "results.jtl", UPLOAD)
        with (
            patch("perfstation_aiolocust.sample.PerfStationSample.to_jtl_row", side_effect=OSError("disk full")),
            patch("perfstation_aiolocust.adapter.upload_jtl_to_perfstation") as upload,
        ):
            self.run_test()
        upload.assert_not_called()
        self.assertTrue(handle.sink.is_incomplete)
        self.assertEqual(self.runner.exit_code, 1)

    def test_failed_upload_fails_the_process_and_keeps_the_file(self) -> None:
        self.export(self.tmp / "results.jtl", UPLOAD)
        self.run_test()
        self.assertEqual(self.runner.exit_code, 1)
        self.assertTrue((self.tmp / "results.jtl").is_file())

    def test_exit_code_of_the_locustfile_is_kept(self) -> None:
        self.runner.exit_code = 3
        self.export(self.tmp / "results.jtl", UPLOAD)
        self.run_test()
        self.assertEqual(self.runner.exit_code, 3)

    def test_rejected_start_async_fails_the_process(self) -> None:
        with FakePerfStation(start_async=[403]) as server:
            self.stream(server.url)
            self.run_test()
        self.assertEqual(self.runner.exit_code, 1)
        self.assertEqual(server.stops, [])

    def test_lost_batch_marks_the_run_as_incomplete(self) -> None:
        with FakePerfStation(log_samples=[500]) as server:
            handle = self.stream(server.url)
            self.run_test()
        self.assertEqual(handle.sink.samples_failed, 1)
        self.assertEqual(server.stops, [{"status": "1"}])
        self.assertEqual(self.runner.exit_code, 1)

    def test_complete_delivery_does_not_claim_a_completed_test(self) -> None:
        with FakePerfStation() as server:
            handle = self.stream(server.url)
            self.run_test(spans=3)
        self.assertEqual(handle.sink.samples_sent, 3)
        self.assertEqual(server.stops, [{"status": "10"}])
        self.assertIsNone(self.runner.exit_code)

    def test_failed_host_metrics_do_not_stop_samples(self) -> None:
        with FakePerfStation() as server:
            handle = self.stream(server.url, enable_host_monitor=True)
            handle.sink._monitor_collector = lambda: 1 / 0
            self.run_test()
        self.assertEqual(handle.sink.samples_sent, 1)
        self.assertIsNone(self.runner.exit_code)

    def test_source_identity_needs_both_values(self) -> None:
        with self.assertRaises(ValueError):
            self.stream("http://127.0.0.1:1", source_system="ci")

    def test_redirected_upload_fails(self) -> None:
        with FakePerfStation(items=[301]) as server:
            self.export(self.tmp / "results.jtl", replace(UPLOAD, backend_url=server.url))
            self.run_test()
        self.assertEqual(self.runner.exit_code, 1)

    def test_upload_without_item_id_fails(self) -> None:
        with FakePerfStation(upload=b'{"name": "s", "data": []}') as server:
            self.export(self.tmp / "results.jtl", replace(UPLOAD, backend_url=server.url))
            self.run_test()
        self.assertEqual(self.runner.exit_code, 1)

    def test_accepted_upload_is_a_success(self) -> None:
        with FakePerfStation(upload=b'{"itemId": "item-1"}') as server:
            handle = self.export(self.tmp / "results.jtl.gz", replace(UPLOAD, backend_url=server.url))
            self.run_test()
        self.assertEqual(handle.upload_result, {"itemId": "item-1"})
        self.assertIsNone(self.runner.exit_code)

    def test_error_while_closing_the_file_makes_it_incomplete(self) -> None:
        sink = JtlWriterSink(self.tmp / "results.jtl")
        sink.start()
        assert sink._file is not None
        self.addCleanup(sink._file.close)
        sink._file = Mock(close=Mock(side_effect=OSError("disk full")))
        sink.close()
        self.assertTrue(sink.is_incomplete)

    def test_invalid_utf8_in_an_error_message_does_not_stop_the_export(self) -> None:
        for name in ("results.jtl", "results.jtl.gz"):
            sink = JtlWriterSink(self.tmp / name)
            sink.start()
            for _ in range(2):
                sink.enqueue(PerfStationSample(1, 1, "GET /", False, 1, failure_message="syst\udce8me"))
            sink.close()
            self.assertFalse(sink.is_incomplete)
            self.assertEqual(sink.samples_written, 2)

    def test_upload_body_is_not_kept_in_memory(self) -> None:
        path = self.tmp / "results.jtl.gz"
        size = 30 * 1024 * 1024
        with gzip.open(path, "wb") as f:
            for _ in range(30):
                f.write(b"x" * (size // 30))
        tracemalloc.start()
        self.addCleanup(tracemalloc.stop)
        body, length, _ = _multipart_form_data([("environment", "staging")], [("kpi", "results.jtl", path)])
        self.assertEqual(sum(len(chunk) for chunk in body), length)
        self.assertGreater(length, size)
        self.assertLess(tracemalloc.get_traced_memory()[1], size // 3)

    def test_all_threads_counts_active_users_only(self) -> None:
        self.runner.current_user_count = 50  # type: ignore[attr-defined]
        with FakePerfStation() as server:
            self.stream(server.url)
            self.run_test()
        self.assertEqual(server.batches[0]["samples"][0]["allThreads"], 1)

    def test_run_of_an_earlier_execution_is_not_reused(self) -> None:
        start = {"itemId": "item-1", "ingestionToken": "token", "replayed": True}
        with FakePerfStation(start=start) as server:
            self.stream(server.url)
            self.run_test()
        self.assertEqual((server.batches, server.stops), ([], []))
        self.assertEqual(self.runner.exit_code, 1)

    def test_stop_async_is_retried_after_temporary_errors(self) -> None:
        with (
            patch("perfstation_aiolocust.listener_client.STOP_RETRY_DELAYS_S", (0, 0, 0)),
            FakePerfStation(stop_async=[502, 503, 200]) as server,
        ):
            self.stream(server.url)
            self.run_test()
        self.assertEqual(len(server.stops), 3)
        self.assertIsNone(self.runner.exit_code)

    def test_stop_async_is_not_retried_after_a_rejection(self) -> None:
        with FakePerfStation(stop_async=[403]) as server:
            self.stream(server.url)
            self.run_test()
        self.assertEqual(len(server.stops), 1)
        self.assertEqual(self.runner.exit_code, 1)

    def test_only_requests_cancelled_by_the_shutdown_are_skipped(self) -> None:
        handle = self.export(self.tmp / "results.jtl")
        cancelled = make_span(**{"error.type": "CancelledError"})

        async def scenario() -> None:
            await self.events.startup.fire(self.runner)
            self.provider.emit(cancelled)  # asyncio.timeout() in the locustfile
            self.runner.running = False
            self.provider.emit(cancelled)
            self.provider.emit(make_span())
            await self.events.shutdown_completed.fire(self.runner)

        asyncio.run(scenario())
        self.assertEqual(handle.sink.samples_written, 2)

    def test_host_metrics_are_not_sent_again_after_an_error(self) -> None:
        with FakePerfStation(log_samples=[500, 201]) as server:
            sink = self.stream(server.url, batch_size=1).sink
            sink._pending_monitors.append(MonitorSample(1, "host", 1.0, 1.0))
            self.run_test(spans=2)
        self.assertEqual(["monitor" in batch for batch in server.batches], [True, False])


if __name__ == "__main__":
    unittest.main()

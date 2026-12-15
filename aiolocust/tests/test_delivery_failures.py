"""The run must not look successful when PerfStation did not get all results."""

from __future__ import annotations

import asyncio
import json
import logging
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest.mock import patch

from perfstation_aiolocust.adapter import enable_jtl_export, enable_listener_streaming
from perfstation_aiolocust.jtl_writer import JtlUploadConfig
from test_adapter_lifecycle import FakeEventsModule, FakeRunner, FakeSpan, FakeTracerProvider

UPLOAD = JtlUploadConfig(
    backend_url="http://127.0.0.1:1", api_token="t", project="p", scenario="s", environment="staging"
)


def make_span() -> FakeSpan:
    return FakeSpan(name="GET /", start_time=1_770_001_445_000_000_000, end_time=1_770_001_445_010_000_000)


class FakePerfStation:
    """Local backend and listener. ``responses`` maps the end of a path to a status code."""

    def __init__(self, **responses: int) -> None:
        self.stops: list[dict[str, Any]] = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                if self.path.endswith("/stop-async"):
                    outer.stops.append(body)
                key = self.path.rsplit("/", 1)[-1].replace("-", "_")
                self.send_response(responses.get(key, 201))
                self.end_headers()
                if key == "start_async":
                    self.wfile.write(b'{"itemId": "item-1", "ingestionToken": "token"}')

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
        self.runner = FakeRunner(current_user_count=1)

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
        with FakePerfStation(start_async=403) as server:
            self.stream(server.url)
            self.run_test()
        self.assertEqual(self.runner.exit_code, 1)
        self.assertEqual(server.stops, [])

    def test_lost_batch_marks_the_run_as_incomplete(self) -> None:
        with FakePerfStation(log_samples=500) as server:
            handle = self.stream(server.url)
            self.run_test()
        self.assertEqual(handle.sink.samples_failed, 1)
        self.assertEqual(server.stops, [{"status": "1"}])
        self.assertEqual(self.runner.exit_code, 1)

    def test_complete_delivery_is_a_completed_run(self) -> None:
        with FakePerfStation() as server:
            handle = self.stream(server.url)
            self.run_test(spans=3)
        self.assertEqual(handle.sink.samples_sent, 3)
        self.assertEqual(server.stops, [{"status": "0"}])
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


if __name__ == "__main__":
    unittest.main()

from __future__ import annotations

import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

from perfstation_aiolocust.listener_client import MonitorSample, PerfStationListenerSink
from perfstation_aiolocust.sample import PerfStationSample


class ListenerClientTests(unittest.TestCase):
    def test_start_batch_stream_and_stop_async(self) -> None:
        requests_log: list[dict[str, Any]] = []
        item_uuid = "00000000-0000-4000-8000-000000000042"
        ingestion_jwt = "ing-jwt-token"

        class MockServerHandler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length).decode("utf-8")
                body = json.loads(raw) if raw else {}
                requests_log.append(
                    {
                        "path": self.path,
                        "token": self.headers.get("x-access-token"),
                        "idempotency": self.headers.get("Idempotency-Key"),
                        "body": body,
                    }
                )
                if self.path.endswith("/items/start-async"):
                    self.send_response(201)
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(
                        json.dumps({"itemId": item_uuid, "ingestionToken": ingestion_jwt}).encode("utf-8")
                    )
                elif self.path == "/api/v1/test-run/log-samples":
                    self.send_response(201)
                    self.end_headers()
                elif self.path.endswith("/stop-async"):
                    self.send_response(200)
                    self.end_headers()
                else:
                    self.send_response(404)
                    self.end_headers()

            def log_message(self, format: str, *args: object) -> None:
                return

        server = ThreadingHTTPServer(("127.0.0.1", 0), MockServerHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            host, port = server.server_address
            base_url = f"http://{host}:{port}"

            mon_calls = 0

            def fake_monitor() -> MonitorSample | None:
                nonlocal mon_calls
                mon_calls += 1
                if mon_calls == 1:
                    return MonitorSample(timestamp=1_770_001_445_000, name="loadgen-1", cpu=37.5, mem=41.2)
                return None

            sink = PerfStationListenerSink(
                backend_url=base_url,
                listener_url=base_url,
                api_token="api-rw-token",
                project="shop",
                scenario="checkout",
                environment="staging",
                hostname="loadgen-1",
                source_system="github-actions",
                source_run_id="42",
                idempotency_key="idem-42",
                batch_size=500,
                flush_interval_s=0.05,
                enable_host_monitor=True,
                monitor_interval_s=0.5,
                monitor_collector=fake_monitor,
            )
            sink.start_run()
            self.assertEqual(sink.item_id, item_uuid)

            # Enqueue 650 samples -> listener batches must never exceed 500
            for idx in range(650):
                sink.enqueue(
                    PerfStationSample(
                        timestamp=1_770_001_445_000 + idx,
                        elapsed=15 + (idx % 10),
                        label="GET /health",
                        success=(idx % 50 != 0),
                        all_threads=20,
                        response_code="200" if (idx % 50 != 0) else "503",
                        failure_message=None if (idx % 50 != 0) else "Service Unavailable",
                        sut_hostname="sut.internal",
                        hostname="loadgen-1",
                    )
                )

            sink.stop_run(status="0")

            self.assertEqual(sink.samples_sent, 650)
            self.assertEqual(sink.samples_failed, 0)
            self.assertGreaterEqual(sink.batches_sent, 2)

            start_req = requests_log[0]
            self.assertEqual(start_req["path"], "/api/v1/projects/shop/scenarios/checkout/items/start-async")
            self.assertEqual(start_req["token"], "api-rw-token")
            self.assertEqual(start_req["idempotency"], "idem-42")
            self.assertEqual(start_req["body"]["sourceSystem"], "github-actions")

            sample_reqs = [r for r in requests_log if r["path"] == "/api/v1/test-run/log-samples"]
            self.assertGreaterEqual(len(sample_reqs), 2)
            total_sent = 0
            for req in sample_reqs:
                self.assertEqual(req["token"], ingestion_jwt)
                self.assertFalse(str(req["token"]).startswith("Bearer "))
                batch_samples = req["body"]["samples"]
                self.assertGreaterEqual(len(batch_samples), 1)
                self.assertLessEqual(len(batch_samples), 500)
                total_sent += len(batch_samples)
                for s in batch_samples:
                    for val in s.values():
                        self.assertIsNotNone(val)
            self.assertEqual(total_sent, 650)

            stop_req = requests_log[-1]
            self.assertEqual(
                stop_req["path"],
                f"/api/v1/projects/shop/scenarios/checkout/items/{item_uuid}/stop-async",
            )
            self.assertEqual(stop_req["token"], "api-rw-token")
            self.assertEqual(stop_req["body"], {"status": "0"})
        finally:
            server.shutdown()
            server.server_close()

    def test_records_failed_batch_without_duplicate_retry(self) -> None:
        call_count = 0

        class FailingListenerHandler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802
                nonlocal call_count
                length = int(self.headers.get("Content-Length", "0"))
                _ = self.rfile.read(length)
                if self.path.endswith("/items/start-async"):
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(
                        json.dumps(
                            {
                                "itemId": "00000000-0000-4000-8000-000000000099",
                                "ingestionToken": "jwt-99",
                                "replayed": True,
                            }
                        ).encode("utf-8")
                    )
                elif self.path == "/api/v1/test-run/log-samples":
                    call_count += 1
                    self.send_response(500)
                    self.end_headers()
                    self.wfile.write(b"Error while saving data to the DB")
                elif self.path.endswith("/stop-async"):
                    self.send_response(200)
                    self.end_headers()

            def log_message(self, format: str, *args: object) -> None:
                return

        server = ThreadingHTTPServer(("127.0.0.1", 0), FailingListenerHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            host, port = server.server_address
            base_url = f"http://{host}:{port}"
            sink = PerfStationListenerSink(
                backend_url=base_url,
                listener_url=base_url,
                api_token="tok",
                project="p",
                scenario="s",
                environment="staging",
                flush_interval_s=0.05,
            )
            sink.start_run()
            self.assertTrue(sink.replayed)
            sink.enqueue(
                PerfStationSample(
                    timestamp=1_770_001_445_000,
                    elapsed=10,
                    label="GET /",
                    success=True,
                    all_threads=1,
                )
            )
            sink.stop_run(status="1")
            self.assertEqual(call_count, 1)
            self.assertEqual(sink.batches_failed, 1)
            self.assertEqual(sink.samples_failed, 1)
            self.assertEqual(sink.samples_sent, 0)
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()

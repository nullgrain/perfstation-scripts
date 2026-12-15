from __future__ import annotations

import csv
import gzip
import json
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from perfstation_aiolocust.jtl_writer import JtlUploadConfig, JtlWriterSink, upload_jtl_to_perfstation
from perfstation_aiolocust.sample import JTL_HEADERS, PerfStationSample


class JtlWriterTests(unittest.TestCase):
    def test_writes_plain_and_gzipped_jtl_with_rfc4180_escaping(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            plain_path = Path(tmpdir) / "results.jtl"
            gz_path = Path(tmpdir) / "results.jtl.gz"

            samples = [
                PerfStationSample(
                    timestamp=1_770_001_445_000,
                    elapsed=42,
                    label='GET /items?q="a,b"',
                    success=True,
                    all_threads=10,
                    response_code="200",
                    url="https://sut.local/items",
                    hostname="gen-1",
                ),
                PerfStationSample(
                    timestamp=1_770_001_445_100,
                    elapsed=125,
                    label="POST /orders",
                    success=False,
                    all_threads=10,
                    response_code="500",
                    failure_message='AssertionError: bad "quote", retry',
                    url="https://sut.local/orders",
                    hostname="gen-1",
                ),
            ]

            for path in (plain_path, gz_path):
                sink = JtlWriterSink(path, flush_every=1)
                sink.start()
                for s in samples:
                    sink.enqueue(s)
                sink.close()
                self.assertEqual(sink.samples_written, 2)
                self.assertIsNone(sink.write_error)

            with open(plain_path, encoding="utf-8", newline="") as f:
                plain_rows = list(csv.reader(f))
            with gzip.open(gz_path, mode="rt", encoding="utf-8", newline="") as f:
                gz_rows = list(csv.reader(f))

            self.assertEqual(plain_rows[0], list(JTL_HEADERS))
            self.assertEqual(plain_rows, gz_rows)
            self.assertEqual(len(plain_rows), 3)
            self.assertEqual(plain_rows[1][2], 'GET /items?q="a,b"')
            self.assertEqual(plain_rows[1][4], "true")
            self.assertEqual(plain_rows[2][4], "false")
            self.assertEqual(plain_rows[2][5], 'AssertionError: bad "quote", retry')

    def test_concurrent_enqueues_lose_zero_samples(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            out_path = Path(tmpdir) / "concurrent.jtl.gz"
            sink = JtlWriterSink(out_path, flush_every=100)
            sink.start()

            thread_count = 8
            per_thread = 250

            def worker(tid: int) -> None:
                for idx in range(per_thread):
                    sink.enqueue(
                        PerfStationSample(
                            timestamp=1_770_001_445_000 + idx,
                            elapsed=10 + (idx % 5),
                            label=f"GET /t/{tid}",
                            success=True,
                            all_threads=thread_count,
                        )
                    )

            threads = [threading.Thread(target=worker, args=(i,)) for i in range(thread_count)]
            for t in threads:
                t.start()
            for t in threads:
                t.join()
            sink.close()

            self.assertEqual(sink.samples_written, thread_count * per_thread)
            with gzip.open(out_path, mode="rt", encoding="utf-8", newline="") as f:
                rows = list(csv.reader(f))
            self.assertEqual(len(rows), 1 + thread_count * per_thread)

    def test_upload_jtl_decompresses_gz_and_sends_multipart_fields(self) -> None:
        captured: dict[str, object] = {}

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length", "0"))
                captured["path"] = self.path
                captured["token"] = self.headers.get("x-access-token")
                captured["idempotency"] = self.headers.get("Idempotency-Key")
                captured["content_type"] = self.headers.get("Content-Type")
                captured["body"] = self.rfile.read(length)
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({"itemId": "11111111-1111-4111-8111-111111111111"}).encode("utf-8"))

            def log_message(self, format: str, *args: object) -> None:
                return

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        try:
            with tempfile.TemporaryDirectory() as tmpdir:
                jtl_gz = Path(tmpdir) / "run.jtl.gz"
                mon_csv = Path(tmpdir) / "monitor.csv"
                mon_csv.write_text("ts,cpu,mem,name\n1770001445,25.5,40.1,gen-1\n", encoding="utf-8")

                sink = JtlWriterSink(jtl_gz)
                sink.start()
                sink.enqueue(
                    PerfStationSample(
                        timestamp=1_770_001_445_000,
                        elapsed=12,
                        label="GET /",
                        success=True,
                        all_threads=5,
                    )
                )
                sink.close()

                host, port = server.server_address
                result = upload_jtl_to_perfstation(
                    jtl_gz,
                    JtlUploadConfig(
                        backend_url=f"http://{host}:{port}",
                        api_token="secret-token",
                        project="my shop",
                        scenario="checkout flow",
                        environment="staging",
                        name="nightly",
                        source_system="github-actions",
                        source_run_id="run-99",
                        idempotency_key="idem-99",
                        monitoring_path=mon_csv,
                    ),
                )

                self.assertEqual(result["itemId"], "11111111-1111-4111-8111-111111111111")
                self.assertEqual(captured["path"], "/api/v1/projects/my%20shop/scenarios/checkout%20flow/items")
                self.assertEqual(captured["token"], "secret-token")
                self.assertEqual(captured["idempotency"], "idem-99")
                raw_body = captured["body"]
                assert isinstance(raw_body, bytes)
                self.assertIn(b"timeStamp,elapsed,label", raw_body)
                self.assertIn(b"1770001445000,12,GET /,,true,,5,,", raw_body)
                self.assertIn(b'name="monitoring"', raw_body)
                self.assertIn(b'name="sourceSystem"\r\n\r\ngithub-actions', raw_body)
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()

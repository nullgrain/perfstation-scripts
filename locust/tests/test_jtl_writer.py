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

import csv
import gzip
import os
import sys
import tempfile
import time
import types
import unittest
from pathlib import Path
from unittest import mock

LOCUST_DIR = Path(__file__).resolve().parents[1]
if str(LOCUST_DIR) not in sys.path:
    sys.path.insert(0, str(LOCUST_DIR))

import perfstation_jtl  # noqa: E402
from perfstation_jtl import JTL_HEADERS, PerfStationJtlWriter, PerfStationStatus  # noqa: E402


class FakeEventHook:
    def __init__(self):
        self._handlers = []

    def add_listener(self, handler):
        self._handlers.append(handler)
        return handler

    def fire(self, *args, **kwargs):
        for handler in list(self._handlers):
            handler(*args, **kwargs)


class FakeEvents:
    def __init__(self):
        self.request = FakeEventHook()
        self.test_start = FakeEventHook()
        self.test_stop = FakeEventHook()
        self.report_to_master = FakeEventHook()
        self.worker_report = FakeEventHook()
        self.worker_connect = FakeEventHook()
        self.heartbeat_received = FakeEventHook()


class FakeLocalRunner:
    def __init__(self, user_count=1):
        self.user_count = user_count


class FakeMasterRunner:
    def __init__(self, user_count=1):
        self.user_count = user_count
        self.clients = {}
        self._messages = {}
        self.sent_to_clients = []

    def register_message(self, msg_type, handler):
        self._messages[msg_type] = handler

    def send_message(self, msg_type, data=None, client_id=None):
        self.sent_to_clients.append((msg_type, data, client_id))


class FakeWorkerRunner:
    def __init__(self, user_count=1, client_id="worker-1"):
        self.user_count = user_count
        self.worker_state = "running" if user_count > 0 else "stopped"
        self.client_id = client_id
        self._messages = {}
        self.sent_to_master = []

    def stop(self):
        self.user_count = 0
        self.worker_state = "stopped"

    def register_message(self, msg_type, handler):
        self._messages[msg_type] = handler

    def send_message(self, msg_type, data=None, client_id=None):
        del client_id
        self.sent_to_master.append((msg_type, data))


class FakeEnvironment:
    def __init__(self, runner):
        self.runner = runner
        self.events = FakeEvents()


class FakeResponse:
    def __init__(self, status_code=200, reason="OK", url=None, request_url=None):
        self.status_code = status_code
        self.reason = reason
        self.url = url
        self.request = types.SimpleNamespace(url=request_url) if request_url else None


def _fake_locust_runners_module():
    mod = types.ModuleType("locust.runners")
    mod.MasterRunner = FakeMasterRunner
    mod.WorkerRunner = FakeWorkerRunner
    return mod


class TestPerfStationJtlWriter(unittest.TestCase):
    def setUp(self):
        self.runners_patch = mock.patch.dict(
            sys.modules,
            {
                "locust": types.ModuleType("locust"),
                "locust.runners": _fake_locust_runners_module(),
            },
        )
        self.runners_patch.start()

    def tearDown(self):
        self.runners_patch.stop()

    def test_standalone_csv_export_matches_perfstation_contract(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            runner = FakeLocalRunner(user_count=12)
            env = FakeEnvironment(runner)
            writer = PerfStationJtlWriter(
                env=env,
                output_dir=tmpdir,
                filename="run.jtl",
                hostname="gen-1",
                flush_size=2,
            )

            env.events.test_start.fire(environment=env)

            # Successful request with response object and explicit URL
            env.events.request.fire(
                request_type="GET",
                name="GET /items, \"quoted\"",
                response_time=123.6,
                response_length=512,
                response=FakeResponse(200, "OK", url="https://sut.example.com/items"),
                context={},
                exception=None,
                start_time=1770001445.123,
            )

            # Failed request with response=None and multiline failureMessage
            runner.user_count = 15
            env.events.request.fire(
                request_type="POST",
                name="POST /checkout",
                response_time=45.2,
                response_length=0,
                response=None,
                context={},
                exception=RuntimeError('line1\n"line2", failed'),
            )

            # Request with optional Latency/Connect/sent_bytes and request.url fallback
            env.events.request.fire(
                request_type="GET",
                name="GET /health",
                response_time=10.0,
                response_length=64,
                response=FakeResponse(204, "No Content", request_url="https://api.example.com/health"),
                context={},
                exception=None,
                latency=8,
                connect=3,
                sent_bytes=120,
            )

            env.events.test_stop.fire(environment=env)

            output_path = Path(tmpdir) / "run.jtl"
            self.assertEqual(writer.last_output_path, output_path)
            self.assertEqual(writer.written_rows, 3)
            self.assertIsNone(writer._file)

            with open(output_path, "r", encoding="utf-8", newline="") as fp:
                rows = list(csv.reader(fp))

            self.assertEqual(rows[0], JTL_HEADERS)
            self.assertEqual(len(rows), 4)

            first = dict(zip(JTL_HEADERS, rows[1]))
            self.assertEqual(first["timeStamp"], "1770001445123")
            self.assertEqual(first["elapsed"], "124")
            self.assertEqual(first["label"], 'GET /items, "quoted"')
            self.assertEqual(first["responseCode"], "200")
            self.assertEqual(first["responseMessage"], "OK")
            self.assertEqual(first["success"], "true")
            self.assertEqual(first["failureMessage"], "")
            self.assertEqual(first["bytes"], "512")
            self.assertEqual(first["sentBytes"], "")
            self.assertEqual(first["allThreads"], "12")
            self.assertEqual(first["Latency"], "")
            self.assertEqual(first["Connect"], "")
            self.assertEqual(first["Hostname"], "gen-1")
            self.assertEqual(first["URL"], "https://sut.example.com/items")

            second = dict(zip(JTL_HEADERS, rows[2]))
            self.assertEqual(second["success"], "false")
            self.assertEqual(second["responseCode"], "")
            self.assertEqual(second["responseMessage"], "")
            self.assertEqual(second["failureMessage"], 'line1\n"line2", failed')
            self.assertEqual(second["allThreads"], "15")
            self.assertEqual(second["URL"], "")

            third = dict(zip(JTL_HEADERS, rows[3]))
            self.assertEqual(third["Latency"], "8")
            self.assertEqual(third["Connect"], "3")
            self.assertEqual(third["sentBytes"], "120")
            self.assertEqual(third["URL"], "https://api.example.com/health")

    def test_gzip_output_writes_valid_gzip_csv(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            env = FakeEnvironment(FakeLocalRunner(user_count=4))
            writer = PerfStationJtlWriter(
                env=env,
                output_dir=tmpdir,
                filename="run.jtl.gz",
                gzip_output=True,
                hostname="gen-gz",
            )

            env.events.test_start.fire(environment=env)
            env.events.request.fire(
                request_type="GET",
                name="GET /ping",
                response_time=5.0,
                response_length=16,
                response=FakeResponse(200, "OK"),
                context={},
                exception=None,
            )
            env.events.test_stop.fire(environment=env)

            gz_path = Path(tmpdir) / "run.jtl.gz"
            self.assertEqual(writer.last_output_path, gz_path)
            with gzip.open(gz_path, "rt", encoding="utf-8", newline="") as fp:
                rows = list(csv.reader(fp))

            self.assertEqual(rows[0], JTL_HEADERS)
            self.assertEqual(len(rows), 2)
            row = dict(zip(JTL_HEADERS, rows[1]))
            self.assertEqual(row["label"], "GET /ping")
            self.assertEqual(row["allThreads"], "4")
            self.assertEqual(row["Hostname"], "gen-gz")

    def test_distributed_master_worker_stamps_global_all_threads_and_preserves_hostname(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            worker_runner = FakeWorkerRunner(user_count=5, client_id="worker-a")
            master_runner = FakeMasterRunner(user_count=25)
            master_runner.clients = {"worker-a": worker_runner}
            worker_env = FakeEnvironment(worker_runner)
            master_env = FakeEnvironment(master_runner)

            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if msg_type in worker_runner._messages:
                    worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

            master_runner.send_message = master_send

            PerfStationJtlWriter(env=worker_env, hostname="worker-node-a")
            master_writer = PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="dist.jtl",
                hostname="master-node",
                stop_wait_seconds=0.0,
                flush_size=1,
            )

            master_env.events.test_start.fire(environment=master_env)

            worker_env.events.request.fire(
                request_type="GET",
                name="GET /catalog",
                response_time=30.0,
                response_length=250,
                response=FakeResponse(200, "OK"),
                context={},
                exception=None,
            )

            report_payload = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=report_payload)
            self.assertIn("perfstation_jtl_samples", report_payload)

            master_env.events.worker_report.fire(client_id="worker-a", data=report_payload)
            master_env.events.test_stop.fire(environment=master_env)

            self.assertEqual(master_writer.written_rows, 1)
            with open(Path(tmpdir) / "dist.jtl", "r", encoding="utf-8", newline="") as fp:
                rows = list(csv.reader(fp))

            row = dict(zip(JTL_HEADERS, rows[1]))
            self.assertEqual(row["allThreads"], "25")
            self.assertEqual(row["Hostname"], "worker-node-a")

    def test_validation_errors(self):
        env = FakeEnvironment(FakeLocalRunner())

        with self.assertRaises(ValueError):
            PerfStationJtlWriter(env=env, flush_size=0)

        with self.assertRaises(ValueError):
            PerfStationJtlWriter(env=env, source_system="github-actions")

        with self.assertRaises(ValueError):
            PerfStationJtlWriter(
                env=env,
                auto_upload=True,
                gzip_output=True,
                backend_url="https://perfstation.example.com",
                project_name="p",
                scenario_name="s",
                environment="staging",
                api_token="tok",
            )

        with mock.patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(ValueError):
                PerfStationJtlWriter(
                    env=env,
                    auto_upload=True,
                    backend_url="https://perfstation.example.com",
                    project_name="p",
                    scenario_name="s",
                    environment="staging",
                )

    def test_auto_upload_closes_file_and_posts_to_api_v1(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            env = FakeEnvironment(FakeLocalRunner(user_count=3))
            writer = PerfStationJtlWriter(
                env=env,
                output_dir=tmpdir,
                filename="upload.jtl",
                hostname="ci-runner-1",
                auto_upload=True,
                backend_url="https://perfstation.example.com/",
                project_name="my project",
                scenario_name="checkout/flow",
                environment="staging",
                api_token="secret-token",
                run_name="nightly-1",
                note="smoke",
                source_system="github-actions",
                source_run_id="run-42",
                idempotency_key="idem-42",
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )

            captured = {}

            def fake_post(url, headers=None, data=None, files=None, timeout=None):
                captured["url"] = url
                captured["headers"] = headers
                captured["data"] = data
                captured["timeout"] = timeout
                captured["file_closed_before_upload"] = writer._file is None
                file_tuple = files["kpi"]
                captured["filename"] = file_tuple[0]
                captured["uploaded_bytes"] = file_tuple[1].read()
                captured["content_type"] = file_tuple[2]

                resp = mock.Mock()
                resp.content = b'{"itemId":"item-123"}'
                resp.json.return_value = {"itemId": "item-123"}
                resp.raise_for_status.return_value = None
                return resp

            with mock.patch.object(perfstation_jtl.requests, "post", side_effect=fake_post):
                env.events.test_start.fire(environment=env)
                env.events.request.fire(
                    request_type="GET",
                    name="GET /",
                    response_time=15.0,
                    response_length=100,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                )
                env.events.test_stop.fire(environment=env)

            self.assertTrue(captured["file_closed_before_upload"])
            self.assertEqual(
                captured["url"],
                "https://perfstation.example.com/api/v1/projects/my%20project/scenarios/checkout%2Fflow/items",
            )
            self.assertEqual(
                captured["headers"],
                {"x-access-token": "secret-token", "Idempotency-Key": "idem-42"},
            )
            self.assertEqual(
                captured["data"],
                {
                    "environment": "staging",
                    "status": "0",
                    "name": "nightly-1",
                    "note": "smoke",
                    "hostname": "ci-runner-1",
                    "sourceSystem": "github-actions",
                    "sourceRunId": "run-42",
                },
            )
            self.assertEqual(captured["filename"], "upload.jtl")
            self.assertEqual(captured["content_type"], "text/csv")
            csv_text = captured["uploaded_bytes"].decode("utf-8")
            self.assertIn("timeStamp,elapsed,label", csv_text)
            self.assertIn("GET /", csv_text)

    def test_consecutive_runs_create_separate_files_without_leaking_rows(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            env = FakeEnvironment(FakeLocalRunner(user_count=2))
            writer = PerfStationJtlWriter(env=env, output_dir=tmpdir, hostname="runner")

            with mock.patch("perfstation_jtl.datetime") as mock_dt:
                mock_dt.now.side_effect = [
                    mock.Mock(strftime=mock.Mock(return_value="20261207_210001")),
                    mock.Mock(strftime=mock.Mock(return_value="20261207_210002")),
                ]

                env.events.test_start.fire(environment=env)
                env.events.request.fire(
                    request_type="GET",
                    name="GET /first",
                    response_time=10.0,
                    response_length=10,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                )
                env.events.test_stop.fire(environment=env)
                first_path = writer.last_output_path

                env.events.test_start.fire(environment=env)
                env.events.request.fire(
                    request_type="GET",
                    name="GET /second",
                    response_time=20.0,
                    response_length=20,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                )
                env.events.test_stop.fire(environment=env)
                second_path = writer.last_output_path

            self.assertNotEqual(first_path, second_path)
            with open(first_path, "r", encoding="utf-8") as fp:
                first_text = fp.read()
            with open(second_path, "r", encoding="utf-8") as fp:
                second_text = fp.read()
            self.assertIn("GET /first", first_text)
            self.assertNotIn("GET /second", first_text)
            self.assertIn("GET /second", second_text)
            self.assertNotIn("GET /first", second_text)

    def test_distributed_vu_timeline_preserves_active_vu_when_master_is_stopping(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            worker_runner = FakeWorkerRunner(user_count=5, client_id="worker-a")
            master_runner = FakeMasterRunner(user_count=20)
            master_runner.clients = {"worker-a": worker_runner}
            worker_env = FakeEnvironment(worker_runner)
            master_env = FakeEnvironment(master_runner)

            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if msg_type in worker_runner._messages:
                    worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

            master_runner.send_message = master_send

            PerfStationJtlWriter(env=worker_env, hostname="worker-a")
            PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="timeline.jtl",
                stop_wait_seconds=0.0,
                flush_size=1,
            )

            master_env.events.test_start.fire(environment=master_env)
            sample_start_sec = 1770001445.0
            with mock.patch("perfstation_jtl.time.time", return_value=sample_start_sec):
                worker_env.events.request.fire(
                    request_type="GET",
                    name="GET /during-peak",
                    response_time=25.0,
                    response_length=100,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                    start_time=sample_start_sec,
                )

            # Master drops to 0 users before late worker_report arrives.
            master_runner.user_count = 0
            report_payload = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=report_payload)
            with mock.patch("perfstation_jtl.time.time", return_value=sample_start_sec + 5.0):
                master_env.events.worker_report.fire(client_id="worker-a", data=report_payload)
            master_env.events.test_stop.fire(environment=master_env)

            with open(Path(tmpdir) / "timeline.jtl", "r", encoding="utf-8", newline="") as fp:
                rows = list(csv.reader(fp))
            row = dict(zip(JTL_HEADERS, rows[1]))
            self.assertEqual(row["allThreads"], "20")

    def test_worker_retains_unacked_samples_and_master_deduplicates(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            worker_runner = FakeWorkerRunner(user_count=4, client_id="worker-a")
            master_runner = FakeMasterRunner(user_count=12)
            master_runner.clients = {"worker-a": worker_runner}
            worker_env = FakeEnvironment(worker_runner)
            master_env = FakeEnvironment(master_runner)

            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if msg_type == "perfstation_jtl_start" and msg_type in worker_runner._messages:
                    worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

            master_runner.send_message = master_send

            PerfStationJtlWriter(env=worker_env, hostname="worker-a")
            master_writer = PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="ack.jtl",
                stop_wait_seconds=0.0,
                flush_size=10,
            )

            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.request.fire(
                request_type="GET",
                name="GET /retry-safe",
                response_time=10.0,
                response_length=50,
                response=FakeResponse(200, "OK"),
                context={},
                exception=None,
            )

            # Simulate failed RPC: report_to_master fires, but no ACK returns.
            first_attempt = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=first_attempt)
            self.assertEqual(len(first_attempt["perfstation_jtl_samples"]), 1)

            # Next report_to_master must still include the un-ACKed sample with same seq.
            second_attempt = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=second_attempt)
            self.assertEqual(second_attempt["perfstation_jtl_seq"], first_attempt["perfstation_jtl_seq"])
            self.assertEqual(len(second_attempt["perfstation_jtl_samples"]), 1)

            # Master receives both (e.g. lost ACK) -> deduplicates and sends ACK.
            master_runner.sent_to_clients.clear()
            master_env.events.worker_report.fire(client_id="worker-a", data=first_attempt)
            master_env.events.worker_report.fire(client_id="worker-a", data=second_attempt)
            self.assertEqual(master_runner.sent_to_clients[0][0], "perfstation_jtl_ack")
            ack_msg = types.SimpleNamespace(data=master_runner.sent_to_clients[0][1])
            worker_runner._messages["perfstation_jtl_ack"](worker_env, ack_msg)

            third_attempt = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=third_attempt)
            self.assertNotIn("perfstation_jtl_samples", third_attempt)

            master_env.events.test_stop.fire(environment=master_env)
            self.assertEqual(master_writer.written_rows, 1)

    def test_master_drain_flushes_worker_and_ignores_late_post_stop_report(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            worker_runner = FakeWorkerRunner(user_count=3, client_id="worker-a")
            master_runner = FakeMasterRunner(user_count=9)
            master_runner.clients = {"worker-a": worker_runner}
            worker_env = FakeEnvironment(worker_runner)
            master_env = FakeEnvironment(master_runner)

            # Wire master <-> worker custom messages synchronously.
            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if msg_type in worker_runner._messages:
                    worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

            def worker_send(msg_type, data=None, client_id=None):
                del client_id
                worker_runner.sent_to_master.append((msg_type, data))
                if msg_type in master_runner._messages:
                    master_runner._messages[msg_type](
                        master_env, types.SimpleNamespace(node_id="worker-a", data=data)
                    )

            master_runner.send_message = master_send
            worker_runner.send_message = worker_send

            PerfStationJtlWriter(env=worker_env, hostname="worker-a")
            master_writer = PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="drain.jtl",
                stop_wait_seconds=5.0,
                flush_size=10,
            )

            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.request.fire(
                request_type="GET",
                name="GET /final",
                response_time=15.0,
                response_length=40,
                response=FakeResponse(200, "OK"),
                context={},
                exception=None,
            )

            start_t = time.monotonic()
            master_env.events.test_stop.fire(environment=master_env)
            elapsed = time.monotonic() - start_t

            self.assertLess(elapsed, 1.0)
            self.assertEqual(master_writer.written_rows, 1)

            # Late report after stop must not sit in buffer for the next run.
            master_env.events.worker_report.fire(
                client_id="worker-a",
                data={"perfstation_jtl_samples": [{"timeStamp": "1770001445000", "elapsed": "5", "label": "late", "success": "true", "allThreads": "1"}]},
            )
            self.assertEqual(master_writer._buffer, [])

    def test_distributed_vu_timeline_multi_phase_with_real_epoch_timestamps(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            worker_runner = FakeWorkerRunner(user_count=5, client_id="worker-a")
            master_runner = FakeMasterRunner(user_count=10)
            master_runner.clients = {"worker-a": worker_runner}
            worker_env = FakeEnvironment(worker_runner)
            master_env = FakeEnvironment(master_runner)

            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if msg_type in worker_runner._messages:
                    worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

            master_runner.send_message = master_send

            PerfStationJtlWriter(env=worker_env, hostname="worker-a")
            PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="multi_phase.jtl",
                stop_wait_seconds=0.0,
                flush_size=1,
            )

            t1, t2, t3, t_stop = 1770001445.123, 1770001455.123, 1770001465.123, 1770001475.123
            with mock.patch("perfstation_jtl.time.time", return_value=t1):
                master_env.events.test_start.fire(environment=master_env)
                worker_env.events.request.fire(
                    request_type="GET",
                    name="GET /phase1",
                    response_time=10.0,
                    response_length=50,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                    start_time=t1,
                )

            master_runner.user_count = 30
            with mock.patch("perfstation_jtl.time.time", return_value=t2):
                master_env.events.worker_report.fire(client_id="worker-a", data={})
                worker_env.events.request.fire(
                    request_type="GET",
                    name="GET /phase2",
                    response_time=10.0,
                    response_length=50,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                    start_time=t2,
                )

            master_runner.user_count = 5
            with mock.patch("perfstation_jtl.time.time", return_value=t3):
                master_env.events.worker_report.fire(client_id="worker-a", data={})
                worker_env.events.request.fire(
                    request_type="GET",
                    name="GET /phase3",
                    response_time=10.0,
                    response_length=50,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                    start_time=t3,
                )

            master_runner.user_count = 0
            report_payload = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=report_payload)
            with mock.patch("perfstation_jtl.time.time", return_value=t_stop):
                master_env.events.worker_report.fire(client_id="worker-a", data=report_payload)
            master_env.events.test_stop.fire(environment=master_env)

            with open(Path(tmpdir) / "multi_phase.jtl", "r", encoding="utf-8", newline="") as fp:
                rows = list(csv.DictReader(fp))
            self.assertEqual(
                [(r["label"], r["allThreads"]) for r in rows],
                [("GET /phase1", "10"), ("GET /phase2", "30"), ("GET /phase3", "5")],
            )

    def test_immutable_in_flight_batch_does_not_lose_new_samples_on_delayed_ack(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            worker_runner = FakeWorkerRunner(user_count=4, client_id="worker-a")
            master_runner = FakeMasterRunner(user_count=12)
            master_runner.clients = {"worker-a": worker_runner}
            worker_env = FakeEnvironment(worker_runner)
            master_env = FakeEnvironment(master_runner)

            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if msg_type == "perfstation_jtl_start" and msg_type in worker_runner._messages:
                    worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

            master_runner.send_message = master_send

            PerfStationJtlWriter(env=worker_env, hostname="worker-a")
            master_writer = PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="immutable_ack.jtl",
                stop_wait_seconds=0.0,
                flush_size=10,
            )

            master_env.events.test_start.fire(environment=master_env)
            for lbl in ("A", "B"):
                worker_env.events.request.fire(
                    request_type="GET", name=lbl, response_time=5.0, response_length=10,
                    response=FakeResponse(200, "OK"), context={}, exception=None,
                )
            attempt1 = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=attempt1)
            self.assertEqual([s["label"] for s in attempt1["perfstation_jtl_samples"]], ["A", "B"])

            for lbl in ("C", "D"):
                worker_env.events.request.fire(
                    request_type="GET", name=lbl, response_time=5.0, response_length=10,
                    response=FakeResponse(200, "OK"), context={}, exception=None,
                )
            attempt2 = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=attempt2)
            self.assertEqual(attempt2["perfstation_jtl_seq"], attempt1["perfstation_jtl_seq"])
            self.assertEqual([s["label"] for s in attempt2["perfstation_jtl_samples"]], ["A", "B"])

            master_runner.sent_to_clients.clear()
            master_env.events.worker_report.fire(client_id="worker-a", data=attempt1)
            master_env.events.worker_report.fire(client_id="worker-a", data=attempt2)
            ack_msg = types.SimpleNamespace(data=master_runner.sent_to_clients[0][1])
            worker_runner._messages["perfstation_jtl_ack"](worker_env, ack_msg)

            attempt3 = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=attempt3)
            self.assertGreater(attempt3["perfstation_jtl_seq"], attempt1["perfstation_jtl_seq"])
            self.assertEqual([s["label"] for s in attempt3["perfstation_jtl_samples"]], ["C", "D"])
            master_env.events.worker_report.fire(client_id="worker-a", data=attempt3)
            master_env.events.test_stop.fire(environment=master_env)

            with open(Path(tmpdir) / "immutable_ack.jtl", "r", encoding="utf-8", newline="") as fp:
                labels = [r["label"] for r in csv.DictReader(fp)]
            self.assertEqual(labels, ["A", "B", "C", "D"])
            self.assertEqual(master_writer.written_rows, 4)

    def test_mutable_mapping_clients_and_incomplete_drain_marks_error_status(self):
        from collections.abc import MutableMapping

        class FakeWorkerNodes(MutableMapping):
            def __init__(self, inner):
                self._inner = inner

            def __getitem__(self, key):
                return self._inner[key]

            def __setitem__(self, key, value):
                self._inner[key] = value

            def __delitem__(self, key):
                del self._inner[key]

            def __iter__(self):
                return iter(self._inner)

            def __len__(self):
                return len(self._inner)

        with tempfile.TemporaryDirectory() as tmpdir:
            master_runner = FakeMasterRunner(user_count=5)
            master_runner.clients = FakeWorkerNodes({"silent-worker": object()})
            master_env = FakeEnvironment(master_runner)
            writer = PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="incomplete.jtl",
                stop_wait_seconds=0.05,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )

            master_env.events.test_start.fire(environment=master_env)
            master_env.events.test_stop.fire(environment=master_env)

            self.assertTrue(writer.incomplete_worker_drain)
            self.assertEqual(writer.get_test_status(), PerfStationStatus.ERROR)

    def test_unique_default_filenames_and_refuse_overwrite_by_default(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            env1 = FakeEnvironment(FakeLocalRunner(user_count=1))
            env2 = FakeEnvironment(FakeLocalRunner(user_count=1))
            w1 = PerfStationJtlWriter(env=env1, output_dir=tmpdir)
            w2 = PerfStationJtlWriter(env=env2, output_dir=tmpdir)

            fixed_now = mock.Mock(strftime=mock.Mock(return_value="20261208_210000_123456"))
            with mock.patch("perfstation_jtl.datetime") as mock_dt:
                mock_dt.now.return_value = fixed_now
                env1.events.test_start.fire(environment=env1)
                env2.events.test_start.fire(environment=env2)
            env1.events.test_stop.fire(environment=env1)
            env2.events.test_stop.fire(environment=env2)
            self.assertNotEqual(w1.last_output_path, w2.last_output_path)

            env3 = FakeEnvironment(FakeLocalRunner(user_count=1))
            PerfStationJtlWriter(env=env3, output_dir=tmpdir, filename="fixed.jtl")
            env3.events.test_start.fire(environment=env3)
            env3.events.test_stop.fire(environment=env3)
            with self.assertRaises(FileExistsError):
                env3.events.test_start.fire(environment=env3)

    def test_worker_stop_updates_state_even_when_worker_state_remains_running(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            worker_runner = FakeWorkerRunner(user_count=3, client_id="worker-a")
            worker_runner.worker_state = "running"
            worker_runner.state = "running"

            # Replicate real Locust Runner.stop(): updates .state and .user_count, NOT .worker_state.
            def real_like_stop():
                worker_runner.state = "stopped"
                worker_runner.user_count = 0

            worker_runner.stop = real_like_stop
            master_runner = FakeMasterRunner(user_count=3)
            master_runner.clients = {"worker-a": worker_runner}
            worker_env = FakeEnvironment(worker_runner)
            master_env = FakeEnvironment(master_runner)

            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if msg_type in worker_runner._messages:
                    worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

            def worker_send(msg_type, data=None, client_id=None):
                del client_id
                worker_runner.sent_to_master.append((msg_type, data))
                if msg_type in master_runner._messages:
                    master_runner._messages[msg_type](
                        master_env, types.SimpleNamespace(node_id="worker-a", data=data)
                    )

            master_runner.send_message = master_send
            worker_runner.send_message = worker_send

            PerfStationJtlWriter(env=worker_env, hostname="worker-a")
            master_writer = PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="real_state.jtl",
                stop_wait_seconds=2.0,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )

            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.request.fire(
                request_type="GET", name="GET /ok", response_time=10.0, response_length=20,
                response=FakeResponse(200, "OK"), context={}, exception=None,
            )
            master_env.events.test_stop.fire(environment=master_env)

            self.assertFalse(master_writer.incomplete_worker_drain)
            self.assertEqual(master_writer.get_test_status(), PerfStationStatus.PASSED)
            self.assertEqual(master_writer.written_rows, 1)

    def test_worker_test_start_and_run_id_prevent_cross_run_sample_leakage(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            worker_runner = FakeWorkerRunner(user_count=2, client_id="worker-a")
            master_runner = FakeMasterRunner(user_count=2)
            master_runner.clients = {"worker-a": worker_runner}
            worker_env = FakeEnvironment(worker_runner)
            master_env = FakeEnvironment(master_runner)

            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if msg_type in worker_runner._messages:
                    worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

            master_runner.send_message = master_send

            PerfStationJtlWriter(env=worker_env, hostname="worker-a")
            master_writer = PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                stop_wait_seconds=0.0,
                flush_size=10,
            )

            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.request.fire(
                request_type="GET", name="GET /run1", response_time=10.0, response_length=20,
                response=FakeResponse(200, "OK"), context={}, exception=None,
            )
            stale_payload = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=stale_payload)
            master_env.events.test_stop.fire(environment=master_env)

            # Start Run 2: worker receives perfstation_jtl_start + test_start, clearing Run 1 buffer;
            # stale Run 1 payload arriving late must also be rejected by run_id check.
            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.test_start.fire(environment=worker_env)
            master_env.events.worker_report.fire(client_id="worker-a", data=stale_payload)

            run2_payload = {}
            worker_env.events.report_to_master.fire(client_id="worker-a", data=run2_payload)
            self.assertNotIn("perfstation_jtl_samples", run2_payload)
            master_env.events.test_stop.fire(environment=master_env)
            self.assertEqual(master_writer.written_rows, 0)
            self.assertTrue(master_writer._run_id_mismatch)
            self.assertEqual(master_writer.get_test_status(), PerfStationStatus.ERROR)

    def test_late_joining_worker_receives_run_id_and_missing_run_id_marks_error(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            master_runner = FakeMasterRunner(user_count=5)
            master_env = FakeEnvironment(master_runner)
            late_worker = FakeWorkerRunner(user_count=5, client_id="late-worker")
            late_env = FakeEnvironment(late_worker)

            def master_send(msg_type, data=None, client_id=None):
                master_runner.sent_to_clients.append((msg_type, data, client_id))
                if client_id == "late-worker" and msg_type in late_worker._messages:
                    late_worker._messages[msg_type](late_env, types.SimpleNamespace(data=data))

            master_runner.send_message = master_send

            PerfStationJtlWriter(env=late_env, hostname="late-worker")
            master_writer = PerfStationJtlWriter(
                env=master_env,
                output_dir=tmpdir,
                filename="late_join.jtl",
                stop_wait_seconds=0.0,
                flush_size=1,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )

            master_env.events.test_start.fire(environment=master_env)
            # Worker joins mid-run.
            master_runner.clients["late-worker"] = late_worker
            master_env.events.worker_connect.fire(client_id="late-worker")

            late_env.events.request.fire(
                request_type="GET", name="GET /late-join", response_time=10.0, response_length=20,
                response=FakeResponse(200, "OK"), context={}, exception=None,
            )
            payload = {}
            late_env.events.report_to_master.fire(client_id="late-worker", data=payload)
            master_env.events.worker_report.fire(client_id="late-worker", data=payload)
            self.assertEqual(master_writer.written_rows, 1)
            self.assertEqual(master_writer.get_test_status(), PerfStationStatus.PASSED)

            # Payload without run_id must be rejected and mark ERROR.
            master_env.events.worker_report.fire(
                client_id="late-worker",
                data={"perfstation_jtl_samples": [{"timeStamp": "1770001445000", "elapsed": "5", "label": "no-id", "success": "true", "allThreads": "1"}]},
            )
            master_env.events.test_stop.fire(environment=master_env)
            self.assertEqual(master_writer.written_rows, 1)
            self.assertEqual(master_writer.get_test_status(), PerfStationStatus.ERROR)


if __name__ == "__main__":
    unittest.main()

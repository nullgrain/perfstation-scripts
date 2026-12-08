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

import os
import sys
import threading
import time
import types
import unittest
from pathlib import Path
from unittest import mock

LOCUST_DIR = Path(__file__).resolve().parents[1]
if str(LOCUST_DIR) not in sys.path:
    sys.path.insert(0, str(LOCUST_DIR))

from perfstation_listener import (  # noqa: E402
    MAX_BATCH_SIZE,
    PERFSTATION_INT32_MAX,
    PerfStationListener,
    PerfStationStatus,
)

ALLOWED_START_ASYNC_KEYS = {
    "environment",
    "hostname",
    "note",
    "resourcesLink",
    "keepTestRunsPeriod",
    "sourceSystem",
    "sourceRunId",
}

ALLOWED_SAMPLE_KEYS = {
    "timestamp",
    "elapsed",
    "label",
    "responseCode",
    "responseMessage",
    "threadName",
    "success",
    "bytes",
    "sentBytes",
    "grpThreads",
    "allThreads",
    "latency",
    "hostname",
    "sutHostname",
    "connect",
    "failureMessage",
}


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
    def __init__(self, user_count=1, cpu=12.5, mem=256.0):
        self.user_count = user_count
        self.current_cpu_usage = cpu
        self.current_memory_usage = mem


class FakeMasterRunner:
    def __init__(self, user_count=1, cpu=5.0, mem=128.0):
        self.user_count = user_count
        self.current_cpu_usage = cpu
        self.current_memory_usage = mem
        self.clients = {}
        self._messages = {}
        self.sent_to_clients = []

    def register_message(self, msg_type, handler):
        self._messages[msg_type] = handler

    def send_message(self, msg_type, data=None, client_id=None):
        self.sent_to_clients.append((msg_type, data, client_id))


class FakeWorkerRunner:
    def __init__(self, user_count=1, cpu=42.0, mem=512.0, client_id="worker-1"):
        self.user_count = user_count
        self.worker_state = "running" if user_count > 0 else "stopped"
        self.current_cpu_usage = cpu
        self.current_memory_usage = mem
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
    def __init__(self, status_code=200, reason="OK", url=None):
        self.status_code = status_code
        self.reason = reason
        self.url = url


class FakeGreenlet:
    def __init__(self, fn, *args, **kwargs):
        self._thread = threading.Thread(target=fn, args=args, kwargs=kwargs, daemon=True)
        self._thread.start()

    def join(self, timeout=None):
        self._thread.join(timeout=timeout)


def _fake_gevent_module():
    mod = types.ModuleType("gevent")
    mod.spawn = lambda fn, *args, **kwargs: FakeGreenlet(fn, *args, **kwargs)
    mod.sleep = lambda seconds: time.sleep(min(seconds, 0.01))
    return mod


def _fake_locust_runners_module():
    mod = types.ModuleType("locust.runners")
    mod.MasterRunner = FakeMasterRunner
    mod.WorkerRunner = FakeWorkerRunner
    return mod


def _make_http_response(status_code, json_body=None, text=""):
    resp = mock.Mock()
    resp.status_code = status_code
    resp.text = text
    resp.json.return_value = json_body if json_body is not None else {}
    if status_code >= 400:
        resp.raise_for_status.side_effect = RuntimeError(f"HTTP {status_code}")
    else:
        resp.raise_for_status.return_value = None
    return resp


def _assert_valid_v1_sample(testcase, sample):
    testcase.assertTrue(set(sample.keys()).issubset(ALLOWED_SAMPLE_KEYS))
    for required_key in ("timestamp", "elapsed", "label", "success", "allThreads"):
        testcase.assertIn(required_key, sample)

    testcase.assertIsInstance(sample["timestamp"], int)
    testcase.assertGreaterEqual(sample["timestamp"], 0)
    testcase.assertIsInstance(sample["elapsed"], int)
    testcase.assertGreaterEqual(sample["elapsed"], 0)
    testcase.assertLessEqual(sample["elapsed"], PERFSTATION_INT32_MAX)
    testcase.assertIsInstance(sample["label"], str)
    testcase.assertTrue(sample["label"].strip())
    testcase.assertIs(type(sample["success"]), bool)
    testcase.assertIsInstance(sample["allThreads"], int)
    testcase.assertGreaterEqual(sample["allThreads"], 0)

    for key, val in sample.items():
        testcase.assertIsNotNone(val, f"Sample field {key} must not be JSON null")


class TestPerfStationListener(unittest.TestCase):
    def setUp(self):
        self.modules_patch = mock.patch.dict(
            sys.modules,
            {
                "locust": types.ModuleType("locust"),
                "locust.runners": _fake_locust_runners_module(),
                "gevent": _fake_gevent_module(),
            },
        )
        self.modules_patch.start()

    def tearDown(self):
        self.modules_patch.stop()

    def test_standalone_lifecycle_validates_against_listener_v1_schema(self):
        env = FakeEnvironment(FakeLocalRunner(user_count=8, cpu=25.5, mem=300.0))
        calls = []

        def fake_post(url, json=None, headers=None, timeout=None):
            calls.append({"url": url, "json": json, "headers": headers, "timeout": timeout})
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "11111111-1111-1111-1111-111111111111", "ingestionToken": "ing-jwt"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=env,
                project_name="my project",
                scenario_name="checkout/flow",
                environment="staging",
                backend_url="https://backend.example.com/",
                listener_url="https://listener.example.com/",
                api_token="api-tok",
                hostname="lg-1",
                note="nightly",
                source_system="github-actions",
                source_run_id="gh-99",
                idempotency_key="idem-99",
                flush_interval=0.02,
                monitor_interval=0.02,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )

            env.events.test_start.fire(environment=env)
            env.events.request.fire(
                request_type="GET",
                name="GET /orders",
                response_time=87.4,
                response_length=400,
                response=FakeResponse(200, "OK", url="https://sut.internal:8443/orders"),
                context={},
                exception=None,
                start_time=1770001445.123,
            )
            env.events.request.fire(
                request_type="POST",
                name="POST /pay",
                response_time=150.0,
                response_length=0,
                response=None,
                context={},
                exception=TimeoutError("upstream timed out"),
            )
            time.sleep(0.05)
            env.events.test_stop.fire(environment=env)

        start_call = calls[0]
        self.assertEqual(
            start_call["url"],
            "https://backend.example.com/api/v1/projects/my%20project/scenarios/checkout%2Fflow/items/start-async",
        )
        self.assertEqual(
            start_call["headers"],
            {"x-access-token": "api-tok", "Idempotency-Key": "idem-99"},
        )
        self.assertTrue(set(start_call["json"].keys()).issubset(ALLOWED_START_ASYNC_KEYS))
        self.assertNotIn("name", start_call["json"])
        self.assertNotIn("status", start_call["json"])
        self.assertEqual(start_call["json"]["sourceSystem"], "github-actions")
        self.assertEqual(start_call["json"]["sourceRunId"], "gh-99")

        log_calls = [c for c in calls if c["url"].endswith("/api/v1/test-run/log-samples")]
        self.assertGreaterEqual(len(log_calls), 1)
        all_samples = []
        for lc in log_calls:
            self.assertEqual(lc["url"], "https://listener.example.com/api/v1/test-run/log-samples")
            self.assertEqual(lc["headers"], {"x-access-token": "ing-jwt"})
            self.assertEqual(lc["json"]["itemId"], "11111111-1111-1111-1111-111111111111")
            self.assertGreaterEqual(len(lc["json"]["samples"]), 1)
            self.assertLessEqual(len(lc["json"]["samples"]), MAX_BATCH_SIZE)
            for sample in lc["json"]["samples"]:
                _assert_valid_v1_sample(self, sample)
            all_samples.extend(lc["json"]["samples"])

        self.assertEqual(len(all_samples), 2)
        ok_sample, err_sample = all_samples[0], all_samples[1]
        self.assertEqual(ok_sample["timestamp"], 1770001445123)
        self.assertEqual(ok_sample["elapsed"], 87)
        self.assertIs(ok_sample["success"], True)
        self.assertEqual(ok_sample["allThreads"], 8)
        self.assertEqual(ok_sample["bytes"], 400)
        self.assertEqual(ok_sample["sutHostname"], "sut.internal")
        self.assertNotIn("failureMessage", ok_sample)
        self.assertNotIn("latency", ok_sample)
        self.assertNotIn("connect", ok_sample)

        self.assertIs(err_sample["success"], False)
        self.assertEqual(err_sample["failureMessage"], "upstream timed out")
        self.assertNotIn("responseCode", err_sample)

        stop_call = calls[-1]
        self.assertEqual(
            stop_call["url"],
            "https://backend.example.com/api/v1/projects/my%20project/scenarios/checkout%2Fflow/items/11111111-1111-1111-1111-111111111111/stop-async",
        )
        self.assertEqual(stop_call["headers"], {"x-access-token": "api-tok"})
        self.assertEqual(stop_call["json"], {"status": "0"})
        session_mock.close.assert_called_once()

    def test_start_async_replay_200_succeeds_and_batch_chunking_caps_at_500(self):
        env = FakeEnvironment(FakeLocalRunner(user_count=10))
        log_payloads = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    200,
                    {
                        "itemId": "22222222-2222-2222-2222-222222222222",
                        "ingestionToken": "ing-replay",
                        "replayed": True,
                        "reportStatus": "in_progress",
                    },
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                log_payloads.append(json)
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            listener = PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="prod",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                enable_monitoring=False,
                flush_size=500,
            )
            listener._start_run()
            for i in range(1120):
                env.events.request.fire(
                    request_type="GET",
                    name=f"GET /item/{i % 5}",
                    response_time=12.0,
                    response_length=50,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                )
            listener._monitor.extend(
                [{"timestamp": 1770001445000 + i, "name": "n", "cpu": 10.0, "mem": 100.0} for i in range(600)]
            )
            listener._drain_pending_batches(force=True)
            listener._stop_run()

        self.assertEqual([len(p["samples"]) for p in log_payloads], [500, 500, 120])
        self.assertEqual([len(p["monitor"]) for p in log_payloads[:2]], [500, 100])
        self.assertNotIn("monitor", log_payloads[2])

    def test_conflict_409_stops_streaming_cleanly(self):
        env = FakeEnvironment(FakeLocalRunner(user_count=2))
        log_calls = 0

        def fake_post(url, json=None, headers=None, timeout=None):
            nonlocal log_calls
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "33333333-3333-3333-3333-333333333333", "ingestionToken": "ing-409"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                log_calls += 1
                return _make_http_response(409, text="Test run is no longer accepting samples")
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            listener = PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                enable_monitoring=False,
                flush_size=1,
            )
            listener._start_run()
            for _ in range(3):
                env.events.request.fire(
                    request_type="GET",
                    name="GET /",
                    response_time=5.0,
                    response_length=10,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                )
            listener._drain_pending_batches(force=True)

        self.assertTrue(listener._run_closed)
        self.assertEqual(log_calls, 1)

    def test_distributed_worker_does_not_need_token_and_master_stamps_all_threads(self):
        worker_runner = FakeWorkerRunner(user_count=3, cpu=55.5, mem=700.0, client_id="worker-1")
        with mock.patch.dict(os.environ, {}, clear=True):
            worker_env = FakeEnvironment(worker_runner)
            PerfStationListener(
                env=worker_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="worker-1",
            )

        master_runner = FakeMasterRunner(user_count=30)
        master_runner.clients = {"worker-1": worker_runner}
        master_env = FakeEnvironment(master_runner)

        def master_send(msg_type, data=None, client_id=None):
            master_runner.sent_to_clients.append((msg_type, data, client_id))
            if msg_type in worker_runner._messages:
                worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

        master_runner.send_message = master_send
        posted_batches = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "44444444-4444-4444-4444-444444444444", "ingestionToken": "ing-dist"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                posted_batches.append(json)
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-token",
                hostname="master",
                enable_monitoring=False,
                stop_wait_seconds=0.0,
                flush_interval=0.02,
            )

            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.request.fire(
                request_type="GET",
                name="GET /distributed",
                response_time=21.0,
                response_length=128,
                response=FakeResponse(200, "OK"),
                context={},
                exception=None,
            )

            report = {}
            worker_env.events.report_to_master.fire(client_id="worker-1", data=report)
            master_env.events.worker_report.fire(client_id="worker-1", data=report)
            time.sleep(0.05)
            master_env.events.test_stop.fire(environment=master_env)

        self.assertEqual(len(posted_batches), 1)
        sample = posted_batches[0]["samples"][0]
        self.assertEqual(sample["allThreads"], 30)
        self.assertEqual(sample["hostname"], "worker-1")
        self.assertEqual(len(posted_batches[0]["monitor"]), 1)
        self.assertEqual(posted_batches[0]["monitor"][0]["name"], "worker-1")
        self.assertEqual(posted_batches[0]["monitor"][0]["cpu"], 55.5)

    def test_init_validation_errors(self):
        env = FakeEnvironment(FakeLocalRunner())

        with self.assertRaises(ValueError):
            PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                flush_size=501,
            )

        with self.assertRaises(ValueError):
            PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                flush_size=0,
            )

        with self.assertRaises(ValueError):
            PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                source_system="github-actions",
            )

        with mock.patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(ValueError):
                PerfStationListener(
                    env=env,
                    project_name="p",
                    scenario_name="s",
                    environment="staging",
                    backend_url="https://perfstation.example.com",
                )

    def test_failed_batch_marks_run_status_as_error_despite_passed_callback(self):
        env = FakeEnvironment(FakeLocalRunner(user_count=4))
        stop_statuses = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "55555555-5555-5555-5555-555555555555", "ingestionToken": "ing-err"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                return _make_http_response(500, text="DB error")
            if url.endswith("/stop-async"):
                stop_statuses.append(json["status"])
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            listener = PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                enable_monitoring=False,
                flush_interval=0.02,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )
            env.events.test_start.fire(environment=env)
            env.events.request.fire(
                request_type="GET",
                name="GET /",
                response_time=10.0,
                response_length=20,
                response=FakeResponse(200, "OK"),
                context={},
                exception=None,
            )
            time.sleep(0.05)
            env.events.test_stop.fire(environment=env)

        self.assertTrue(listener.has_delivery_errors)
        self.assertGreaterEqual(listener.failed_batches, 1)
        self.assertEqual(listener.dropped_samples, 1)
        self.assertEqual(stop_statuses, [PerfStationStatus.ERROR])

    def test_shutdown_timeout_kills_stalled_greenlet_and_marks_error(self):
        env = FakeEnvironment(FakeLocalRunner(user_count=2))
        stop_payloads = []
        session_mock = mock.Mock()

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "66666666-6666-6666-6666-666666666666", "ingestionToken": "ing-stall"},
                )
            if url.endswith("/stop-async"):
                stop_payloads.append(json)
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock.post.side_effect = fake_post

        stalled_greenlet = mock.Mock()
        stalled_greenlet.dead = False

        def kill_greenlet(block=True):
            del block
            stalled_greenlet.dead = True

        stalled_greenlet.kill.side_effect = kill_greenlet

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            listener = PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                enable_monitoring=False,
                shutdown_timeout=0.05,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )
            listener._start_run()
            listener._flush_greenlet = stalled_greenlet
            listener._samples.append({"timestamp": 1770001445000, "elapsed": 10, "label": "GET /", "success": True, "allThreads": 2})

            env.events.test_stop.fire(environment=env)

        stalled_greenlet.kill.assert_called_once_with(block=True)
        session_mock.close.assert_called_once()
        self.assertTrue(listener.has_delivery_errors)
        self.assertEqual(listener.dropped_samples, 1)
        self.assertEqual(stop_payloads, [{"status": PerfStationStatus.ERROR}])

    def test_distributed_worker_ack_drain_and_vu_timeline(self):
        worker_runner = FakeWorkerRunner(user_count=4, cpu=30.0, mem=400.0, client_id="worker-1")
        master_runner = FakeMasterRunner(user_count=20)
        master_runner.clients = {"worker-1": worker_runner}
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
                    master_env, types.SimpleNamespace(node_id="worker-1", data=data)
                )

        master_runner.send_message = master_send
        worker_runner.send_message = worker_send

        posted_batches = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "77777777-7777-7777-7777-777777777777", "ingestionToken": "ing-dist-2"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                posted_batches.append(json)
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=worker_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="worker-1",
            )
            PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=5.0,
                flush_interval=0.02,
            )

            master_env.events.test_start.fire(environment=master_env)
            sample_ts = 1770001445.0
            with mock.patch("perfstation_listener.time.time", return_value=sample_ts):
                worker_env.events.request.fire(
                    request_type="GET",
                    name="GET /peak",
                    response_time=12.0,
                    response_length=64,
                    response=FakeResponse(200, "OK"),
                    context={},
                    exception=None,
                    start_time=sample_ts,
                )

            # Simulate master dropping to 0 before drain flush arrives.
            master_runner.user_count = 0
            start_t = time.monotonic()
            master_env.events.test_stop.fire(environment=master_env)
            elapsed = time.monotonic() - start_t

        self.assertLess(elapsed, 1.0)
        self.assertEqual(len(posted_batches), 1)
        self.assertEqual(posted_batches[0]["samples"][0]["allThreads"], 20)
        self.assertEqual(posted_batches[0]["samples"][0]["hostname"], "worker-1")

    def test_distributed_vu_timeline_multi_phase_with_real_epoch_timestamps(self):
        worker_runner = FakeWorkerRunner(user_count=5, client_id="worker-1")
        master_runner = FakeMasterRunner(user_count=10)
        worker_env = FakeEnvironment(worker_runner)
        master_env = FakeEnvironment(master_runner)

        posted_batches = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "88888888-8888-8888-8888-888888888888", "ingestionToken": "ing-mp"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                posted_batches.append(json)
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=worker_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="worker-1",
            )
            listener = PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=0.0,
            )

            t1, t2, t3, t_stop = 1770001445.123, 1770001455.123, 1770001465.123, 1770001475.123
            with mock.patch("perfstation_listener.time.time", return_value=t1):
                listener._start_run()
                listener._user_timeline.record(int(round(t1 * 1000)), 10)
                worker_env.events.request.fire(
                    request_type="GET", name="p1", response_time=10.0, response_length=20,
                    response=FakeResponse(200, "OK"), context={}, exception=None, start_time=t1,
                )

            master_runner.user_count = 30
            with mock.patch("perfstation_listener.time.time", return_value=t2):
                master_env.events.worker_report.fire(client_id="worker-1", data={})
                worker_env.events.request.fire(
                    request_type="GET", name="p2", response_time=10.0, response_length=20,
                    response=FakeResponse(200, "OK"), context={}, exception=None, start_time=t2,
                )

            master_runner.user_count = 5
            with mock.patch("perfstation_listener.time.time", return_value=t3):
                master_env.events.worker_report.fire(client_id="worker-1", data={})
                worker_env.events.request.fire(
                    request_type="GET", name="p3", response_time=10.0, response_length=20,
                    response=FakeResponse(200, "OK"), context={}, exception=None, start_time=t3,
                )

            master_runner.user_count = 0
            report = {}
            worker_env.events.report_to_master.fire(client_id="worker-1", data=report)
            with mock.patch("perfstation_listener.time.time", return_value=t_stop):
                master_env.events.worker_report.fire(client_id="worker-1", data=report)
            listener._drain_pending_batches(force=True)
            listener._stop_run()

        samples = [s for batch in posted_batches for s in batch["samples"]]
        self.assertEqual([(s["label"], s["allThreads"]) for s in samples], [("p1", 10), ("p2", 30), ("p3", 5)])

    def test_immutable_in_flight_batch_does_not_lose_new_samples_on_delayed_ack(self):
        worker_runner = FakeWorkerRunner(user_count=4, client_id="worker-1")
        master_runner = FakeMasterRunner(user_count=12)
        worker_env = FakeEnvironment(worker_runner)
        master_env = FakeEnvironment(master_runner)

        posted = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "99999999-9999-9999-9999-999999999999", "ingestionToken": "ing-ack"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                posted.extend(json["samples"])
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=worker_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="worker-1",
                enable_monitoring=False,
            )
            listener = PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=0.0,
            )
            listener._start_run()

            for lbl in ("A", "B"):
                worker_env.events.request.fire(
                    request_type="GET", name=lbl, response_time=5.0, response_length=10,
                    response=FakeResponse(200, "OK"), context={}, exception=None,
                )
            attempt1 = {}
            worker_env.events.report_to_master.fire(client_id="worker-1", data=attempt1)
            self.assertEqual([s["label"] for s in attempt1["perfstation_samples"]], ["A", "B"])

            for lbl in ("C", "D"):
                worker_env.events.request.fire(
                    request_type="GET", name=lbl, response_time=5.0, response_length=10,
                    response=FakeResponse(200, "OK"), context={}, exception=None,
                )
            attempt2 = {}
            worker_env.events.report_to_master.fire(client_id="worker-1", data=attempt2)
            self.assertEqual(attempt2["perfstation_seq"], attempt1["perfstation_seq"])
            self.assertEqual([s["label"] for s in attempt2["perfstation_samples"]], ["A", "B"])

            master_env.events.worker_report.fire(client_id="worker-1", data=attempt1)
            master_env.events.worker_report.fire(client_id="worker-1", data=attempt2)
            ack_msg = types.SimpleNamespace(data=master_runner.sent_to_clients[0][1])
            worker_runner._messages["perfstation_listener_ack"](worker_env, ack_msg)

            attempt3 = {}
            worker_env.events.report_to_master.fire(client_id="worker-1", data=attempt3)
            self.assertGreater(attempt3["perfstation_seq"], attempt1["perfstation_seq"])
            self.assertEqual([s["label"] for s in attempt3["perfstation_samples"]], ["C", "D"])
            master_env.events.worker_report.fire(client_id="worker-1", data=attempt3)
            listener._drain_pending_batches(force=True)
            listener._stop_run()

        self.assertEqual([s["label"] for s in posted], ["A", "B", "C", "D"])

    def test_start_async_failure_disables_sample_collection(self):
        env = FakeEnvironment(FakeLocalRunner(user_count=2))
        session_mock = mock.Mock()
        session_mock.post.return_value = _make_http_response(500, text="Backend down")

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            listener = PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                enable_monitoring=False,
            )
            with self.assertRaises(RuntimeError):
                env.events.test_start.fire(environment=env)

            for i in range(5):
                env.events.request.fire(
                    request_type="GET", name=f"GET /{i}", response_time=10.0, response_length=10,
                    response=FakeResponse(200, "OK"), context={}, exception=None,
                )
            self.assertEqual(listener._samples, [])
            env.events.test_stop.fire(environment=env)
            session_mock.close.assert_called()

    def test_max_buffer_size_applies_backpressure_and_marks_error(self):
        env = FakeEnvironment(FakeLocalRunner(user_count=2))
        stop_statuses = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "ingestionToken": "ing-bp"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                stop_statuses.append(json["status"])
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            listener = PerfStationListener(
                env=env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="tok",
                enable_monitoring=False,
                max_buffer_size=3,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )
            listener._start_run()
            for i in range(5):
                env.events.request.fire(
                    request_type="GET", name=f"GET /{i}", response_time=10.0, response_length=10,
                    response=FakeResponse(200, "OK"), context={}, exception=None,
                )
            self.assertEqual(len(listener._samples), 3)
            self.assertEqual(listener.dropped_samples, 2)
            self.assertTrue(listener.has_delivery_errors)
            listener._drain_pending_batches(force=True)
            listener._stop_run()

        self.assertEqual(stop_statuses, [PerfStationStatus.ERROR])

    def test_mutable_mapping_clients_and_incomplete_drain_marks_error(self):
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

        master_runner = FakeMasterRunner(user_count=5)
        master_runner.clients = FakeWorkerNodes({"silent-worker": object()})
        master_env = FakeEnvironment(master_runner)
        stop_statuses = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", "ingestionToken": "ing-mm"},
                )
            if url.endswith("/stop-async"):
                stop_statuses.append(json["status"])
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            listener = PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=0.05,
                flush_interval=0.02,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )
            master_env.events.test_start.fire(environment=master_env)
            master_env.events.test_stop.fire(environment=master_env)

        self.assertTrue(listener.has_delivery_errors)
        self.assertEqual(stop_statuses, [PerfStationStatus.ERROR])

    def test_drain_stops_still_running_worker_in_headless_quit_mode(self):
        worker_runner = FakeWorkerRunner(user_count=3, cpu=20.0, mem=200.0, client_id="worker-1")
        worker_runner.worker_state = "running"

        def stop_worker():
            worker_runner.worker_state = "stopped"
            worker_runner.user_count = 0

        worker_runner.stop = mock.Mock(side_effect=stop_worker)
        master_runner = FakeMasterRunner(user_count=3)
        master_runner.clients = {"worker-1": worker_runner}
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
                    master_env, types.SimpleNamespace(node_id="worker-1", data=data)
                )

        master_runner.send_message = master_send
        worker_runner.send_message = worker_send

        posted_batches = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "cccccccc-cccc-cccc-cccc-cccccccccccc", "ingestionToken": "ing-quit"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                posted_batches.append(json)
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=worker_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="worker-1",
                enable_monitoring=False,
            )
            PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=2.0,
                flush_interval=0.02,
            )

            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.request.fire(
                request_type="GET", name="GET /late-before-quit", response_time=10.0, response_length=30,
                response=FakeResponse(200, "OK"), context={}, exception=None,
            )
            master_env.events.test_stop.fire(environment=master_env)

        worker_runner.stop.assert_called_once()
        self.assertEqual(len(posted_batches), 1)
        self.assertEqual(posted_batches[0]["samples"][0]["label"], "GET /late-before-quit")

    def test_worker_overflow_propagates_to_master_and_marks_error(self):
        worker_runner = FakeWorkerRunner(user_count=2, client_id="worker-1")
        master_runner = FakeMasterRunner(user_count=2)
        master_runner.clients = {"worker-1": worker_runner}
        worker_env = FakeEnvironment(worker_runner)
        master_env = FakeEnvironment(master_runner)

        def master_send(msg_type, data=None, client_id=None):
            if msg_type in worker_runner._messages:
                worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

        def worker_send(msg_type, data=None, client_id=None):
            del client_id
            if msg_type in master_runner._messages:
                master_runner._messages[msg_type](
                    master_env, types.SimpleNamespace(node_id="worker-1", data=data)
                )

        master_runner.send_message = master_send
        worker_runner.send_message = worker_send

        stop_statuses = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "dddddddd-dddd-dddd-dddd-dddddddddddd", "ingestionToken": "ing-wov"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                stop_statuses.append(json["status"])
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=worker_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="worker-1",
                max_buffer_size=2,
                enable_monitoring=False,
            )
            master_listener = PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=2.0,
                flush_interval=0.02,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )

            master_env.events.test_start.fire(environment=master_env)
            for i in range(5):
                worker_env.events.request.fire(
                    request_type="GET", name=f"GET /{i}", response_time=10.0, response_length=20,
                    response=FakeResponse(200, "OK"), context={}, exception=None,
                )
            master_env.events.test_stop.fire(environment=master_env)

        self.assertEqual(master_listener.dropped_samples, 3)
        self.assertTrue(master_listener.has_delivery_errors)
        self.assertEqual(stop_statuses, [PerfStationStatus.ERROR])

    def test_worker_stop_updates_state_even_when_worker_state_remains_running(self):
        worker_runner = FakeWorkerRunner(user_count=3, client_id="worker-1")
        worker_runner.worker_state = "running"
        worker_runner.state = "running"

        def real_like_stop():
            worker_runner.state = "stopped"
            worker_runner.user_count = 0

        worker_runner.stop = real_like_stop
        master_runner = FakeMasterRunner(user_count=3)
        master_runner.clients = {"worker-1": worker_runner}
        worker_env = FakeEnvironment(worker_runner)
        master_env = FakeEnvironment(master_runner)

        def master_send(msg_type, data=None, client_id=None):
            if msg_type in worker_runner._messages:
                worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

        def worker_send(msg_type, data=None, client_id=None):
            del client_id
            if msg_type in master_runner._messages:
                master_runner._messages[msg_type](
                    master_env, types.SimpleNamespace(node_id="worker-1", data=data)
                )

        master_runner.send_message = master_send
        worker_runner.send_message = worker_send

        stop_statuses = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee", "ingestionToken": "ing-rs"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                stop_statuses.append(json["status"])
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=worker_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="worker-1",
                enable_monitoring=False,
            )
            master_listener = PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=2.0,
                flush_interval=0.02,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )

            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.request.fire(
                request_type="GET", name="GET /ok", response_time=10.0, response_length=20,
                response=FakeResponse(200, "OK"), context={}, exception=None,
            )
            master_env.events.test_stop.fire(environment=master_env)

        self.assertFalse(master_listener.has_delivery_errors)
        self.assertEqual(stop_statuses, [PerfStationStatus.PASSED])

    def test_worker_test_start_and_run_id_prevent_cross_run_sample_leakage(self):
        worker_runner = FakeWorkerRunner(user_count=2, client_id="worker-1")
        master_runner = FakeMasterRunner(user_count=2)
        master_runner.clients = {"worker-1": worker_runner}
        worker_env = FakeEnvironment(worker_runner)
        master_env = FakeEnvironment(master_runner)

        def master_send(msg_type, data=None, client_id=None):
            if msg_type in worker_runner._messages:
                worker_runner._messages[msg_type](worker_env, types.SimpleNamespace(data=data))

        master_runner.send_message = master_send
        posted = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "ffffffff-ffff-ffff-ffff-ffffffffffff", "ingestionToken": "ing-rid"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                posted.extend(json["samples"])
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=worker_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="worker-1",
                enable_monitoring=False,
            )
            listener = PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=0.0,
                flush_interval=0.02,
            )

            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.request.fire(
                request_type="GET", name="GET /run1", response_time=10.0, response_length=20,
                response=FakeResponse(200, "OK"), context={}, exception=None,
            )
            stale_payload = {}
            worker_env.events.report_to_master.fire(client_id="worker-1", data=stale_payload)
            master_env.events.test_stop.fire(environment=master_env)

            posted.clear()
            master_env.events.test_start.fire(environment=master_env)
            worker_env.events.test_start.fire(environment=worker_env)
            master_env.events.worker_report.fire(client_id="worker-1", data=stale_payload)
            run2_payload = {}
            worker_env.events.report_to_master.fire(client_id="worker-1", data=run2_payload)
            self.assertNotIn("perfstation_samples", run2_payload)
            listener._drain_pending_batches(force=True)
            master_env.events.test_stop.fire(environment=master_env)

        self.assertEqual(posted, [])

    def test_max_monitor_size_bounds_monitor_buffer(self):
        env = FakeEnvironment(FakeLocalRunner(user_count=1))
        listener = PerfStationListener(
            env=env,
            project_name="p",
            scenario_name="s",
            environment="staging",
            backend_url="https://perfstation.example.com",
            api_token="tok",
            max_monitor_size=3,
        )
        entries = [{"timestamp": 1770001445000 + i, "name": "n", "cpu": float(i), "mem": 100.0} for i in range(6)]
        listener._enqueue_monitor(entries)
        self.assertEqual(len(listener._monitor), 3)
        self.assertEqual([m["cpu"] for m in listener._monitor], [3.0, 4.0, 5.0])

    def test_late_joining_worker_receives_run_id_and_missing_run_id_marks_error(self):
        master_runner = FakeMasterRunner(user_count=5)
        master_env = FakeEnvironment(master_runner)
        late_worker = FakeWorkerRunner(user_count=5, client_id="late-worker")
        late_env = FakeEnvironment(late_worker)

        def master_send(msg_type, data=None, client_id=None):
            master_runner.sent_to_clients.append((msg_type, data, client_id))
            if client_id == "late-worker" and msg_type in late_worker._messages:
                late_worker._messages[msg_type](late_env, types.SimpleNamespace(data=data))

        master_runner.send_message = master_send
        posted_samples = []
        stop_statuses = []

        def fake_post(url, json=None, headers=None, timeout=None):
            if url.endswith("/items/start-async"):
                return _make_http_response(
                    201,
                    {"itemId": "12121212-1212-1212-1212-121212121212", "ingestionToken": "ing-late"},
                )
            if url.endswith("/api/v1/test-run/log-samples"):
                posted_samples.extend(json["samples"])
                return _make_http_response(201)
            if url.endswith("/stop-async"):
                stop_statuses.append(json["status"])
                return _make_http_response(200)
            raise AssertionError(f"Unexpected URL: {url}")

        session_mock = mock.Mock()
        session_mock.post.side_effect = fake_post

        with mock.patch("perfstation_listener.requests.Session", return_value=session_mock):
            PerfStationListener(
                env=late_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                hostname="late-worker",
                enable_monitoring=False,
            )
            listener = PerfStationListener(
                env=master_env,
                project_name="p",
                scenario_name="s",
                environment="staging",
                backend_url="https://perfstation.example.com",
                api_token="master-tok",
                enable_monitoring=False,
                stop_wait_seconds=0.0,
                flush_interval=0.02,
                status_callback=lambda _env: PerfStationStatus.PASSED,
            )

            master_env.events.test_start.fire(environment=master_env)
            master_runner.clients["late-worker"] = late_worker
            master_env.events.worker_connect.fire(client_id="late-worker")

            late_env.events.request.fire(
                request_type="GET", name="GET /late-join", response_time=10.0, response_length=20,
                response=FakeResponse(200, "OK"), context={}, exception=None,
            )
            payload = {}
            late_env.events.report_to_master.fire(client_id="late-worker", data=payload)
            master_env.events.worker_report.fire(client_id="late-worker", data=payload)
            listener._drain_pending_batches(force=True)
            self.assertEqual([s["label"] for s in posted_samples], ["GET /late-join"])
            self.assertFalse(listener.has_delivery_errors)

            # Sample payload without run_id must be rejected and mark delivery error.
            master_env.events.worker_report.fire(
                client_id="late-worker",
                data={"perfstation_samples": [{"timestamp": 1770001445000, "elapsed": 5, "label": "no-id", "success": True, "allThreads": 1}]},
            )
            master_env.events.test_stop.fire(environment=master_env)

        self.assertTrue(listener.has_delivery_errors)
        self.assertEqual(listener.dropped_samples, 1)
        self.assertEqual(stop_statuses, [PerfStationStatus.ERROR])


if __name__ == "__main__":
    unittest.main()

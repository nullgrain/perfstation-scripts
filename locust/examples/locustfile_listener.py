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

"""Example Locust file streaming live samples to the PerfStation listener."""

import os

from locust import HttpUser, between, events, task

from perfstation_listener import PerfStationListener, PerfStationStatus


def evaluate_run_status(env) -> str:
    runner = getattr(env, "runner", None)
    stats = getattr(runner, "stats", None)
    total = getattr(stats, "total", None)
    if total is None:
        return PerfStationStatus.NONE
    if getattr(total, "fail_ratio", 0.0) > 0.05:
        return PerfStationStatus.FAILED
    return PerfStationStatus.PASSED


@events.init.add_listener
def on_locust_init(environment, **_kwargs):
    # Requires PERFSTATION_API_TOKEN on standalone and master processes.
    # Workers do not call PerfStation directly and do not need the token.
    PerfStationListener(
        env=environment,
        project_name=os.environ.get("PERFSTATION_PROJECT", "my-project"),
        scenario_name=os.environ.get("PERFSTATION_SCENARIO", "checkout"),
        environment=os.environ.get("PERFSTATION_ENV", "staging"),
        backend_url=os.environ.get("PERFSTATION_URL", "https://perfstation.example.com"),
        # Optional: pass listener_url when the listener sits on a separate origin/port.
        listener_url=os.environ.get("PERFSTATION_LISTENER_URL"),
        status_callback=evaluate_run_status,
    )


class ExampleUser(HttpUser):
    wait_time = between(1, 2)

    @task
    def get_health(self):
        self.client.get("/health", name="GET /health")

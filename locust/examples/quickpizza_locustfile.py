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

"""End-to-end QuickPizza Locust example supporting both JTL export and live listener streaming."""

import os

from locust import HttpUser, between, events, task

from perfstation_jtl import PerfStationJtlWriter
from perfstation_listener import PerfStationListener, PerfStationStatus

QUICKPIZZA_TOKEN = os.environ.get("QUICKPIZZA_TOKEN", "abcdef0123456789")


def _evaluate_run_status(env) -> str:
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
    mode = os.environ.get("PERFSTATION_MODE", "jtl").strip().lower()
    if mode == "jtl":
        auto_upload = os.environ.get("PERFSTATION_AUTO_UPLOAD", "").lower() in ("1", "true", "yes")
        PerfStationJtlWriter(
            env=environment,
            output_dir=os.environ.get("PERFSTATION_OUTPUT_DIR", "logs"),
            filename=os.environ.get("PERFSTATION_FILENAME") or None,
            gzip_output=os.environ.get("PERFSTATION_GZIP", "").lower() in ("1", "true", "yes"),
            auto_upload=auto_upload,
            backend_url=os.environ.get("PERFSTATION_URL") or None,
            project_name=os.environ.get("PERFSTATION_PROJECT", "quickpizza"),
            scenario_name=os.environ.get("PERFSTATION_SCENARIO", "quickpizza-demo"),
            environment=os.environ.get("PERFSTATION_ENV", "demo"),
            status_callback=_evaluate_run_status,
        )
    elif mode == "listener":
        PerfStationListener(
            env=environment,
            project_name=os.environ.get("PERFSTATION_PROJECT", "quickpizza"),
            scenario_name=os.environ.get("PERFSTATION_SCENARIO", "quickpizza-demo"),
            environment=os.environ.get("PERFSTATION_ENV", "demo"),
            backend_url=os.environ.get("PERFSTATION_URL", "http://127.0.0.1:5000"),
            listener_url=os.environ.get("PERFSTATION_LISTENER_URL") or None,
            flush_interval=float(os.environ.get("PERFSTATION_FLUSH_INTERVAL", "1.0")),
            stop_wait_seconds=float(os.environ.get("PERFSTATION_STOP_WAIT", "3.0")),
            status_callback=_evaluate_run_status,
        )
    else:
        raise ValueError(
            f"Unsupported PERFSTATION_MODE={mode!r}; expected 'jtl' or 'listener'"
        )


class QuickPizzaUser(HttpUser):
    host = "https://quickpizza.grafana.com"
    wait_time = between(1, 2)

    @task(2)
    def get_home(self):
        self.client.get("/", name="GET /")

    @task(2)
    def get_config(self):
        self.client.get("/api/config", name="GET /api/config")

    @task(2)
    def get_quotes(self):
        self.client.get("/api/quotes", name="GET /api/quotes")

    @task(4)
    def recommend_pizza(self):
        self.client.post(
            "/api/pizza",
            name="POST /api/pizza",
            headers={"Authorization": f"Token {QUICKPIZZA_TOKEN}"},
            json={
                "maxCaloriesPerSlice": 800,
                "mustBeVegetarian": False,
                "excludedIngredients": [],
                "excludedTools": [],
                "maxNumberOfToppings": 5,
                "minNumberOfToppings": 2,
            },
        )

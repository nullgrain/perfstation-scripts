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

"""Example Locust file exporting PerfStation-compatible CSV JTL results."""

from locust import HttpUser, between, events, task

from perfstation_jtl import PerfStationJtlWriter


@events.init.add_listener
def on_locust_init(environment, **_kwargs):
    # Writes logs/perfstation_YYYYMMDD_HHMMSS.jtl locally.
    # Upload afterwards via the PerfStation UI or `perfstation publish`:
    #   perfstation publish --project my-project --scenario checkout --env staging logs/perfstation_*.jtl
    #
    # To auto-upload at the end of the run instead, pass:
    #   auto_upload=True,
    #   backend_url="https://perfstation.example.com",
    #   project_name="my-project",
    #   scenario_name="checkout",
    #   environment="staging",
    #   # Uses PERFSTATION_API_TOKEN from the environment.
    PerfStationJtlWriter(
        env=environment,
        output_dir="logs",
        gzip_output=False,
    )


class ExampleUser(HttpUser):
    wait_time = between(1, 2)

    @task
    def get_health(self):
        self.client.get("/health", name="GET /health")

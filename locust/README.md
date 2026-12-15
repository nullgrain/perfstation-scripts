# PerfStation Locust Integrations

Self-contained Locust 2.x adapters for sending load-test results to **PerfStation** (`/api/v1`):

- [`perfstation_jtl.py`](perfstation_jtl.py) — writes PerfStation-compatible CSV JTL files (`.jtl` or `.jtl.gz`) with optional auto-upload on test completion.
- [`perfstation_listener.py`](perfstation_listener.py) — streams live sample batches (`1–500` samples/request) and optional runner CPU/memory metrics to `POST /api/v1/test-run/log-samples`.

## Installation

### Option A: Copy a single file

Both `perfstation_jtl.py` and `perfstation_listener.py` are completely self-contained. Copy whichever file you need next to your `locustfile.py` and ensure `locust` and `requests` are installed.

### Option B: Install with `pip`

From a local clone:

```bash
pip install ./locust
```

Or directly from GitHub:

```bash
pip install "git+https://github.com/nullgrain/perfstation-scripts.git#subdirectory=locust"
```

---

## Mode 1: CSV JTL Export (`perfstation_jtl.py`)

Exports per-request samples into a CSV JTL file containing PerfStation's required columns (`timeStamp`, `elapsed`, `label`, `success`, `allThreads`) plus available optional fields (`responseCode`, `responseMessage`, `failureMessage`, `bytes`, `Hostname`, `URL`, and optional `sentBytes`/`Latency`/`Connect` when explicitly supplied).

Optional metrics that Locust does not measure by default are left blank instead of emitting synthetic `0` values.

### Local JTL export (no API token required)

```python
from locust import events
from perfstation_jtl import PerfStationJtlWriter

@events.init.add_listener
def on_locust_init(environment, **_kwargs):
    PerfStationJtlWriter(
        env=environment,
        output_dir="logs",
        gzip_output=False,  # Set True for .jtl.gz when uploading with `perfstation publish`
    )
```

Upload the generated file via the PerfStation Web UI or the `perfstation` CLI:

```bash
export PERFSTATION_API_TOKEN="your-api-token"
perfstation publish \
  --project my-project \
  --scenario checkout \
  --env staging \
  logs/perfstation_20261207_210000.jtl
```

### Automatic upload on test stop

Pass `auto_upload=True` with your PerfStation backend coordinates (plain CSV only; `gzip_output=True` cannot be combined with `auto_upload=True`):

```python
import os
from locust import events
from perfstation_jtl import PerfStationJtlWriter

@events.init.add_listener
def on_locust_init(environment, **_kwargs):
    PerfStationJtlWriter(
        env=environment,
        output_dir="logs",
        auto_upload=True,
        backend_url="https://perfstation.example.com",
        project_name="my-project",
        scenario_name="checkout",
        environment="staging",
        source_system="github-actions",
        source_run_id=os.environ.get("GITHUB_RUN_ID"),
    )
```

---

## Mode 2: Live Streaming Listener (`perfstation_listener.py`)

Streams live batches to PerfStation during the test run:

1. On `test_start`, calls `POST /api/v1/projects/{project}/scenarios/{scenario}/items/start-async` with `PERFSTATION_API_TOKEN` to create the run and obtain a run-scoped `ingestionToken`.
2. Flushes batches of 1–500 normalized samples (and optional host monitoring records) to `POST /api/v1/test-run/log-samples` using `x-access-token: <ingestionToken>`.
3. On `test_stop`, drains remaining samples and calls `POST .../items/{itemId}/stop-async`.

```python
from locust import events
from perfstation_listener import PerfStationListener

@events.init.add_listener
def on_locust_init(environment, **_kwargs):
    PerfStationListener(
        env=environment,
        project_name="my-project",
        scenario_name="checkout",
        environment="staging",
        backend_url="https://perfstation.example.com",
        # Optional: specify listener_url only if the listener is exposed on a separate origin/port.
        # listener_url="https://listener.example.com",
    )
```

Set `PERFSTATION_API_TOKEN` in the environment of the standalone or `--master` process:

```bash
export PERFSTATION_API_TOKEN="your-api-token"
locust -f locust/examples/locustfile_listener.py --headless -u 20 -r 5 -t 1m --host https://sut.example.com
```

### Reverse proxy vs separate listener URL

When PerfStation sits behind the standard Nginx reverse proxy, both `/api/v1/projects/...` and `/api/v1/test-run/log-samples` share the same origin, so `backend_url` alone is sufficient. If your deployment exposes the listener service on a separate host or port (for example `http://localhost:6000` in local development), pass `listener_url="http://localhost:6000"`.

### Idempotent CI/CD starts

Pass `source_system` + `source_run_id` (both together) and/or `idempotency_key` to `PerfStationListener` or `PerfStationJtlWriter` to tie retries of the same CI execution to a single PerfStation report.

Note that listener batch POSTs (`/api/v1/test-run/log-samples`) are not deduplicated by the listener, so transient network failures are logged rather than blindly retried.

---

## Distributed Locust (`--master` / `--worker`)

Both integrations support distributed Locust:

- **Workers** capture `events.request` (tagging each sample with the worker's `Hostname`) and forward samples (and worker CPU/memory metrics in listener mode) to the master via `report_to_master`. Workers **do not** require `PERFSTATION_API_TOKEN`.
- **Master** receives batches via `worker_report`, stamps every sample's `allThreads` with the global `MasterRunner.user_count` across all workers, and writes the single CSV file or streams batches to PerfStation.
- Use `stop_wait_seconds` (default `3.0`s on master) to give workers a brief grace window to flush their final `report_to_master` payload on stop.

---

## Run status codes vs PerfStation validation

`PerfStationStatus` defines the technical run statuses accepted by PerfStation:

- `PerfStationStatus.PASSED` (`"0"`)
- `PerfStationStatus.ERROR` (`"1"`)
- `PerfStationStatus.TERMINATED` (`"2"`)
- `PerfStationStatus.FAILED` (`"3"`)
- `PerfStationStatus.NONE` (`"10"`, default)

Pass a `status_callback(env) -> str` to customize the technical run status (for example, checking `env.runner.stats.total.fail_ratio`). Technical run status is separate from PerfStation's baseline/capacity validation status, which PerfStation evaluates after ingestion completes.

---

## QuickPizza end-to-end example

[`examples/quickpizza_locustfile.py`](examples/quickpizza_locustfile.py) targets Grafana's public [QuickPizza](https://quickpizza.grafana.com) demo service (`GET /`, `GET /api/config`, `GET /api/quotes`, `POST /api/pizza`) and switches between both PerfStation adapters via `PERFSTATION_MODE`.

### Export CSV JTL from QuickPizza

```bash
PERFSTATION_MODE=jtl \
  locust -f locust/examples/quickpizza_locustfile.py \
  --headless -u 2 -r 2 -t 10s \
  --host https://quickpizza.grafana.com
```

Add `PERFSTATION_AUTO_UPLOAD=1`, `PERFSTATION_URL`, and `PERFSTATION_API_TOKEN` to auto-upload at test stop, or upload the generated `.jtl` file later with `perfstation publish`.

### Stream live QuickPizza results to PerfStation Listener

```bash
export PERFSTATION_API_TOKEN="your-api-token"
PERFSTATION_MODE=listener \
PERFSTATION_URL="https://perfstation.example.com" \
PERFSTATION_PROJECT="quickpizza" \
PERFSTATION_SCENARIO="quickpizza-demo" \
PERFSTATION_ENV="demo" \
  locust -f locust/examples/quickpizza_locustfile.py \
  --headless -u 2 -r 2 -t 10s \
  --host https://quickpizza.grafana.com
```

---

## Running unit tests

The test suite uses Python's standard `unittest` library and mocks Locust/gevent stubs when those packages are not installed:

```bash
python3 -m unittest discover -s locust/tests -p 'test_*.py' -v
```

# perfstation-aiolocust

PerfStation adapter for [`locustio/aiolocust`](https://github.com/locustio/aiolocust).

> **Beta notice:** `aiolocust` is currently in Beta and requires a free-threaded Python build (Python 3.14t / 3.15t). The adapter hooks `aiolocust`'s internal OpenTelemetry spans and lifecycle events (`events.startup` and `events.shutdown_completed`) without blocking worker event loops.

Two delivery modes are supported:

1. **JTL CSV / gzip export (recommended for high-throughput or CI runs)** — writes valid JMeter-compatible JTL CSV (`.jtl` or `.jtl.gz`) on a background writer thread so you can upload it with `perfstation publish` (or directly via REST upload).
2. **Live streaming via PerfStation Listener** — starts an async run (`POST .../items/start-async`), streams batches of up to 500 samples (`POST /api/v1/test-run/log-samples`), optionally collects Linux host CPU/memory records, and finalizes the run (`POST .../items/:itemId/stop-async`).

## Installation

Install alongside `aiolocust` in a free-threaded Python environment (using `uv`):

```sh
uv add aiolocust "git+https://github.com/nullgrain/perfstation-scripts.git#subdirectory=aiolocust"
```

Or with `pip`:

```sh
pip install "git+https://github.com/nullgrain/perfstation-scripts.git#subdirectory=aiolocust"
```

## Option 1: JTL CSV / gzip + `perfstation publish` (recommended)

Add `enable_jtl_export(...)` to your `locustfile.py`:

```python
import asyncio
from aiolocust import HttpUser
from perfstation_aiolocust import enable_jtl_export

enable_jtl_export("results.jtl.gz")


class ApiUser(HttpUser):
    host = "https://staging.example.com"

    async def run(self) -> None:
        async with self.client.get("/health", name="GET /health"):
            pass
        await asyncio.sleep(0.5)
```

Run the load test and publish the output with the PerfStation CLI:

```sh
aiolocust locustfile.py --users 50 --duration 60

perfstation publish \
  --file results.jtl.gz \
  --project shop \
  --scenario checkout \
  --environment staging \
  --wait \
  --json
```

If you want `locustfile.py` itself to upload automatically after `events.shutdown_completed`, pass `upload_config=JtlUploadConfig(...)` or configure `enable_from_env()` with `PERFSTATION_UPLOAD=1`.

## Option 2: Live streaming via PerfStation Listener

```python
import asyncio
from aiolocust import HttpUser
from perfstation_aiolocust import enable_from_env

enable_from_env()


class ApiUser(HttpUser):
    host = "https://staging.example.com"

    async def run(self) -> None:
        async with self.client.get("/health", name="GET /health"):
            pass
        await asyncio.sleep(0.5)
```

Run with environment variables:

```sh
export PERFSTATION_MODE=listener
export PERFSTATION_BACKEND_URL=https://perfstation.example.com
export PERFSTATION_LISTENER_URL=https://listener.perfstation.example.com
export PERFSTATION_API_TOKEN="$PERFSTATION_CLI_API_TOKEN"
export PERFSTATION_PROJECT=shop
export PERFSTATION_SCENARIO=checkout
export PERFSTATION_ENVIRONMENT=staging
export PERFSTATION_ENABLE_HOST_MONITOR=1   # optional Linux /proc CPU+RAM

aiolocust locustfile.py --users 50 --duration 60
```

## Environment variables (`enable_from_env`)

| Variable | Mode | Description |
| --- | --- | --- |
| `PERFSTATION_MODE` | both | `jtl` (default) or `listener` |
| `PERFSTATION_JTL_PATH` | `jtl` | Output path (`.jtl`, `.csv`, or `.jtl.gz`; default `results.jtl.gz`) |
| `PERFSTATION_UPLOAD` | `jtl` | Set `1`/`true` to upload directly after test completion |
| `PERFSTATION_MONITORING_PATH` | `jtl` | Optional monitoring CSV file (`ts,cpu,mem,name`) to upload alongside `kpi` |
| `PERFSTATION_RUN_NAME` | `jtl` | Optional report display name when `PERFSTATION_UPLOAD=1` |
| `PERFSTATION_BACKEND_URL` | `listener`, upload | PerfStation backend base URL |
| `PERFSTATION_LISTENER_URL` | `listener` | PerfStation listener base URL |
| `PERFSTATION_API_TOKEN` | `listener`, upload | Project-scoped `read_write` API token (sent via `x-access-token`) |
| `PERFSTATION_PROJECT` | `listener`, upload | Target project name |
| `PERFSTATION_SCENARIO` | `listener`, upload | Target scenario name |
| `PERFSTATION_ENVIRONMENT` | `listener`, upload | Normalized environment name (e.g. `staging`) |
| `PERFSTATION_NOTE` | `listener`, upload | Optional report note |
| `PERFSTATION_RESOURCES_LINK` | `listener`, upload | Optional link to related resources |
| `PERFSTATION_HOSTNAME` | both | Generator hostname override (defaults to `socket.gethostname()`) |
| `PERFSTATION_SOURCE_SYSTEM` | `listener`, upload | Optional CI producer namespace; set it together with `PERFSTATION_SOURCE_RUN_ID` |
| `PERFSTATION_SOURCE_RUN_ID` | `listener`, upload | Optional upstream execution ID; set it together with `PERFSTATION_SOURCE_SYSTEM`. In `listener` mode it must be new for each test execution, so include the attempt number of a retried CI job |
| `PERFSTATION_IDEMPOTENCY_KEY` | `listener`, upload | Optional `Idempotency-Key` header value; in `listener` mode use a new value for each test execution |
| `PERFSTATION_BATCH_SIZE` | `listener` | Max samples per listener request (`1..500`, default `500`) |
| `PERFSTATION_FLUSH_INTERVAL_S` | `listener` | Max seconds between batch flushes (default `1.0`) |
| `PERFSTATION_ENABLE_HOST_MONITOR` | `listener` | Set `1`/`true` on Linux to include host CPU/RAM in `monitor` batches |

## When PerfStation does not get all results

The load test always runs to its end, but `aiolocust` then exits with code `1` (unless your locustfile set another exit code), so a CI job does not pass without results:

| Problem | Result |
| --- | --- |
| The output file cannot be opened, or `start-async` fails or returns a run that already exists | The test runs without PerfStation results. |
| A write to the JTL file fails | The file is incomplete and the adapter does not upload it. |
| The upload fails | The JTL file stays on disk, so you can publish it with `perfstation publish`. |
| The listener does not accept a batch | The adapter does not send the batch again, because a retry can duplicate samples. PerfStation gets the run as `incomplete`. |
| `stop-async` fails after three retries | The run stays in progress in PerfStation. |

Redirects are errors, so set the final `https://` URLs of the backend and the listener.

In `listener` mode, PerfStation gets the test execution as `incomplete` when the exit code is not `0`, and as not provided in all other cases: aiolocust does not tell an interrupted test from a finished one.

## How aiolocust data maps to PerfStation

`PerfStationSpanProcessor` reads ended spans in the `aiolocust` instrumentation scope (so enabling `aiolocust --instrument` will not duplicate HTTP samples) and forwards lightweight samples through a `queue.SimpleQueue`:

| PerfStation field | Source in `aiolocust` | Notes |
| --- | --- | --- |
| `timeStamp` / `timestamp` | `span.start_time // 1_000_000` | Required Unix ms |
| `elapsed` | `round((span.end_time - span.start_time) / 1_000_000)` | Required integer ms |
| `label` | `span.name` | Required; pass `name="..."` on requests with dynamic URLs |
| `success` | `span.status.status_code != StatusCode.ERROR` | Required boolean |
| `allThreads` | `len(runner.running_users)` | Required observed active VUs; users that crashed or finished are not included |
| `responseCode` | `span.attributes["http.status"]` | Optional; omitted when absent |
| `URL` / `sutHostname` | `span.attributes["http.url"]` | Optional; listener extracts hostname |
| `Hostname` / `hostname` | `socket.gethostname()` or `hostname` arg | Optional generator identity |
| `failureMessage` | Span exception event or `status.description` | Present only when `success` is `false` |

Optional metrics that `aiolocust` does not attach to individual spans (`bytes`, `sentBytes`, `Latency`, `Connect`, `grpThreads`, `responseMessage`) are **omitted** rather than zero-filled so PerfStation records them as `NULL` / unavailable.

Requests that aiolocust cancels when it stops its event loops after the test are not exported.

## Recommendations for accurate analysis

- **Always pass `name="..."` for dynamic URLs:** Without `name=`, `aiolocust` names spans `METHOD <full_url>`. Dynamic path IDs or query strings fragment endpoint stats and baseline comparisons.
- **Prefer steady VU plateaus:** PerfStation's baselines, Capacity Analysis, and SLA Readiness rely on active VU (`allThreads`) plateaus. Avoid running unpaced dynamic concurrency when targeting baseline or capacity checks.

## Development tests

```sh
cd aiolocust
PYTHONPATH=src python3 -m unittest discover -s tests -p 'test_*.py' -v
```

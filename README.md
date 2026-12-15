# perfstation-scripts

Official integration scripts and examples for sending load-test results to [PerfStation](https://perfstation.dev) (`/api/v1`), licensed under [Apache-2.0](LICENSE).

## Available integrations

- **[Locust (`locust/`)](locust/README.md)** — two self-contained integration modes for Locust 2.x:
  1. **CSV JTL export (`perfstation_jtl.py`)** — writes PerfStation-compatible `.jtl` / `.jtl.gz` files for upload via the Web UI, REST API, or `perfstation publish` CLI (with optional auto-upload on test completion).
  2. **Live streaming (`perfstation_listener.py`)** — streams sample batches and optional runner host metrics to the PerfStation listener (`POST /api/v1/test-run/log-samples`) during active runs.

## Prerequisites

- A running PerfStation instance with `/api/v1` endpoints.
- Python 3.9+ and Locust 2.x (`locust>=2.15.0`, `requests>=2.28.0`).
- See [locust/README.md](locust/README.md) for installation, usage, distributed execution, and testing instructions.

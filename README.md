# perfstation-scripts

Official integration scripts and examples for sending load-test results to [PerfStation](https://perfstation.dev) (`/api/v1`), licensed under [Apache-2.0](LICENSE).

## Available integrations

- **[Locust (`locust/`)](locust/README.md)** — two self-contained integration modes for Locust 2.x:
  1. **CSV JTL export (`perfstation_jtl.py`)** — writes PerfStation-compatible `.jtl` / `.jtl.gz` files for upload via the Web UI, REST API, or `perfstation publish` CLI (with optional auto-upload on test completion).
  2. **Live streaming (`perfstation_listener.py`)** — streams sample batches and optional runner host metrics to the PerfStation listener (`POST /api/v1/test-run/log-samples`) during active runs.
- **[aiolocust (`aiolocust/`)](aiolocust/README.md)** — adapter package for [`locustio/aiolocust`](https://github.com/locustio/aiolocust) (beta) with the same two modes: CSV JTL export (`.jtl` / `.jtl.gz`) and live streaming to the PerfStation listener.
- **[JMeter (`jmeter-plugin/`)](jmeter-plugin/README.md)** — a Backend Listener plugin for JMeter 5.x that streams sample batches to the PerfStation listener during active runs.

## Prerequisites

- A running PerfStation instance with `/api/v1` endpoints.
- Locust: Python 3.9+ and Locust 2.x (`locust>=2.15.0`, `requests>=2.28.0`).
- aiolocust: a free-threaded Python 3.14+ build (such as `3.14t`).
- JMeter plugin: JMeter 5.x; a JDK 17+ only to build the plugin from source.
- See [locust/README.md](locust/README.md), [aiolocust/README.md](aiolocust/README.md), and [jmeter-plugin/README.md](jmeter-plugin/README.md) for installation, usage, and testing instructions.

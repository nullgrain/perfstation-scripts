from __future__ import annotations

import asyncio
import csv
import gzip
import os
import tempfile
import unittest
from dataclasses import dataclass, field
from enum import Enum
from pathlib import Path
from typing import Any
from unittest.mock import patch

from perfstation_aiolocust.adapter import enable_from_env, enable_jtl_export


class FakeStatusCode(Enum):
    OK = 1
    ERROR = 2


@dataclass
class FakeScope:
    name: str


@dataclass
class FakeStatus:
    status_code: FakeStatusCode = FakeStatusCode.OK
    description: str | None = None


@dataclass
class FakeSpan:
    name: str
    start_time: int
    end_time: int
    instrumentation_scope: FakeScope = field(default_factory=lambda: FakeScope("aiolocust"))
    status: FakeStatus = field(default_factory=FakeStatus)
    attributes: dict[str, Any] = field(default_factory=dict)
    events: tuple[Any, ...] = ()


class FakeEventHook:
    def __init__(self) -> None:
        self.handlers: list[Any] = []

    def add_listener(self, fn: Any) -> Any:
        self.handlers.append(fn)
        return fn

    async def fire(self, *args: Any, **kwargs: Any) -> None:
        for fn in self.handlers:
            await fn(*args, **kwargs)


class FakeEventsModule:
    def __init__(self) -> None:
        self.startup = FakeEventHook()
        self.shutdown_requested = FakeEventHook()
        self.shutdown_completed = FakeEventHook()


class FakeTracerProvider:
    def __init__(self) -> None:
        self.processors: list[Any] = []

    def add_span_processor(self, processor: Any) -> None:
        self.processors.append(processor)

    def emit(self, span: FakeSpan) -> None:
        for p in self.processors:
            p.on_end(span)


@dataclass
class FakeRunner:
    running_users: Any = ()
    running: bool = True
    exit_code: int | None = None


class AdapterLifecycleTests(unittest.TestCase):
    def test_enable_jtl_export_lifecycle_captures_active_vus_and_flushes(self) -> None:
        events = FakeEventsModule()
        provider = FakeTracerProvider()
        runner = FakeRunner()

        with tempfile.TemporaryDirectory() as tmpdir:
            out_path = Path(tmpdir) / "lifecycle.jtl.gz"
            handle = enable_jtl_export(
                out_path,
                hostname="do-loadgen-01",
                tracer_provider=provider,
                events_module=events,
            )

            async def run_scenario() -> None:
                await events.startup.fire(runner)
                # Firing startup twice must not register duplicate processors.
                await events.startup.fire(runner)
                self.assertEqual(len(provider.processors), 1)

                runner.running_users = range(25)
                provider.emit(
                    FakeSpan(
                        name="GET /api/items",
                        start_time=1_770_001_445_000_000_000,
                        end_time=1_770_001_445_045_000_000,
                        attributes={"http.status": 200, "http.url": "http://10.0.0.5/api/items"},
                    )
                )
                runner.running_users = range(50)
                provider.emit(
                    FakeSpan(
                        name="POST /api/items",
                        start_time=1_770_001_446_000_000_000,
                        end_time=1_770_001_446_120_000_000,
                        status=FakeStatus(FakeStatusCode.ERROR, "HTTP 502"),
                        attributes={"http.status": 502, "http.url": "http://10.0.0.5/api/items"},
                    )
                )
                await events.shutdown_completed.fire(runner)

            asyncio.run(run_scenario())

            self.assertEqual(handle.sink.samples_written, 2)
            with gzip.open(out_path, mode="rt", encoding="utf-8", newline="") as f:
                rows = list(csv.reader(f))
            self.assertEqual(len(rows), 3)
            self.assertEqual(rows[1][6], "25")
            self.assertEqual(rows[2][6], "50")
            self.assertEqual(rows[2][4], "false")
            self.assertEqual(rows[2][8], "do-loadgen-01")

    def test_enable_from_env_jtl_mode(self) -> None:
        events = FakeEventsModule()
        provider = FakeTracerProvider()
        runner = FakeRunner(running_users=range(10))
        with tempfile.TemporaryDirectory() as tmpdir:
            jtl_path = Path(tmpdir) / "env.jtl"
            with patch.dict(
                os.environ,
                {
                    "PERFSTATION_MODE": "jtl",
                    "PERFSTATION_JTL_PATH": str(jtl_path),
                    "PERFSTATION_HOSTNAME": "env-host",
                },
                clear=False,
            ):
                handle = enable_from_env(tracer_provider=provider, events_module=events)

            async def run_scenario() -> None:
                await events.startup.fire(runner)
                provider.emit(
                    FakeSpan(
                        name="GET /ping",
                        start_time=1_770_001_450_000_000_000,
                        end_time=1_770_001_450_008_000_000,
                        attributes={"http.status": 200},
                    )
                )
                await events.shutdown_completed.fire(runner)

            asyncio.run(run_scenario())
            self.assertEqual(handle.sink.samples_written, 1)
            self.assertTrue(jtl_path.is_file())


if __name__ == "__main__":
    unittest.main()

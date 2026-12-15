from __future__ import annotations

import csv
import gzip
import io
import json
import logging
import os
import queue
import threading
import urllib.error
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any, IO
from urllib.parse import quote

from perfstation_aiolocust.sample import JTL_HEADERS, PerfStationSample

logger = logging.getLogger(__name__)

_STOP_SENTINEL = object()


@dataclass(slots=True)
class JtlUploadConfig:
    """Configuration for uploading a generated JTL file to the PerfStation backend."""

    backend_url: str
    api_token: str
    project: str
    scenario: str
    environment: str
    name: str | None = None
    hostname: str | None = None
    note: str | None = None
    resources_link: str | None = None
    status: str = "10"
    source_system: str | None = None
    source_run_id: str | None = None
    idempotency_key: str | None = None
    monitoring_path: str | Path | None = None
    timeout_s: float = 120.0


class JtlWriterSink:
    """Thread-safe buffered JTL CSV/gzip writer backed by a dedicated writer thread."""

    def __init__(
        self,
        output_path: str | Path,
        *,
        flush_every: int = 500,
    ) -> None:
        self.output_path = Path(output_path)
        self.flush_every = max(1, int(flush_every))
        self._queue: queue.SimpleQueue[PerfStationSample | object] = queue.SimpleQueue()
        self._thread: threading.Thread | None = None
        self._file: IO[str] | None = None
        self._started = False
        self._closed = False
        self._lock = threading.Lock()
        self.samples_written = 0
        self.write_error: BaseException | None = None
        self.close_timed_out = False

    @property
    def is_incomplete(self) -> bool:
        """True when the file does not contain all samples of the run."""
        return self.write_error is not None or self.close_timed_out

    def start(self) -> None:
        with self._lock:
            if self._started:
                return
            self.output_path.parent.mkdir(parents=True, exist_ok=True)
            if self.output_path.suffix == ".gz":
                self._file = gzip.open(self.output_path, mode="wt", encoding="utf-8", newline="")
            else:
                self._file = open(self.output_path, mode="w", encoding="utf-8", newline="")
            writer = csv.writer(self._file, lineterminator="\n")
            writer.writerow(JTL_HEADERS)
            self._file.flush()
            self._started = True
            self._closed = False
            self._thread = threading.Thread(
                target=self._run_writer,
                args=(writer,),
                name="perfstation-jtl-writer",
                daemon=True,
            )
            self._thread.start()

    def enqueue(self, sample: PerfStationSample) -> None:
        if self._closed or self.write_error is not None:
            return
        self._queue.put(sample)

    def _run_writer(self, writer: Any) -> None:
        pending_flush = 0
        try:
            while True:
                item = self._queue.get()
                if item is _STOP_SENTINEL:
                    break
                assert isinstance(item, PerfStationSample)
                writer.writerow(item.to_jtl_row())
                self.samples_written += 1
                pending_flush += 1
                if pending_flush >= self.flush_every and self._file is not None:
                    self._file.flush()
                    pending_flush = 0
        except BaseException as exc:
            self.write_error = exc
            logger.exception("Error while writing JTL output to %s", self.output_path)
        finally:
            if self._file is not None:
                try:
                    self._file.flush()
                finally:
                    self._file.close()
                    self._file = None

    def close(self, timeout: float = 30.0) -> None:
        with self._lock:
            if not self._started or self._closed:
                return
            self._closed = True
            self._queue.put(_STOP_SENTINEL)
            thread = self._thread
        if thread is not None:
            thread.join(timeout=timeout)
            if thread.is_alive():
                self.close_timed_out = True
                logger.error("Timed out waiting for JTL writer thread to flush %s", self.output_path)


def _encode_multipart_form_data(
    fields: list[tuple[str, str]],
    files: list[tuple[str, str, str, bytes]],
) -> tuple[bytes, str]:
    boundary = f"----perfstation-{uuid.uuid4().hex}"
    buf = io.BytesIO()
    for name, value in fields:
        buf.write(f"--{boundary}\r\n".encode("ascii"))
        buf.write(f'Content-Disposition: form-data; name="{name}"\r\n\r\n'.encode("utf-8"))
        buf.write(value.encode("utf-8"))
        buf.write(b"\r\n")
    for field_name, filename, content_type, data in files:
        buf.write(f"--{boundary}\r\n".encode("ascii"))
        buf.write(
            f'Content-Disposition: form-data; name="{field_name}"; filename="{filename}"\r\n'.encode("utf-8")
        )
        buf.write(f"Content-Type: {content_type}\r\n\r\n".encode("ascii"))
        buf.write(data)
        buf.write(b"\r\n")
    buf.write(f"--{boundary}--\r\n".encode("ascii"))
    return buf.getvalue(), f"multipart/form-data; boundary={boundary}"


def _read_jtl_bytes(jtl_path: Path) -> tuple[str, bytes]:
    if jtl_path.suffix == ".gz":
        with gzip.open(jtl_path, mode="rb") as f:
            data = f.read()
        upload_name = jtl_path.stem if jtl_path.stem.endswith((".jtl", ".csv")) else f"{jtl_path.stem}.jtl"
        return upload_name, data
    return jtl_path.name, jtl_path.read_bytes()


def upload_jtl_to_perfstation(jtl_path: str | Path, config: JtlUploadConfig) -> dict[str, Any]:
    """Upload a plain or gzipped JTL CSV file to PerfStation's report import endpoint."""
    path = Path(jtl_path)
    filename, kpi_bytes = _read_jtl_bytes(path)

    fields: list[tuple[str, str]] = [
        ("environment", config.environment),
        ("status", config.status),
    ]
    if config.name:
        fields.append(("name", config.name))
    if config.hostname:
        fields.append(("hostname", config.hostname))
    if config.note:
        fields.append(("note", config.note))
    if config.resources_link:
        fields.append(("resourcesLink", config.resources_link))
    if config.source_system and config.source_run_id:
        fields.append(("sourceSystem", config.source_system))
        fields.append(("sourceRunId", config.source_run_id))

    files: list[tuple[str, str, str, bytes]] = [
        ("kpi", filename, "text/csv", kpi_bytes),
    ]
    if config.monitoring_path is not None:
        mon_path = Path(config.monitoring_path)
        if mon_path.is_file():
            files.append(("monitoring", mon_path.name, "text/csv", mon_path.read_bytes()))

    body, content_type = _encode_multipart_form_data(fields, files)
    base_url = config.backend_url.rstrip("/")
    project = quote(config.project, safe="")
    scenario = quote(config.scenario, safe="")
    url = f"{base_url}/api/v1/projects/{project}/scenarios/{scenario}/items"

    headers = {
        "Content-Type": content_type,
        "x-access-token": config.api_token,
    }
    if config.idempotency_key:
        headers["Idempotency-Key"] = config.idempotency_key

    req = urllib.request.Request(url, data=body, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=config.timeout_s) as resp:
            raw = resp.read().decode("utf-8")
            return json.loads(raw) if raw else {}
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"PerfStation JTL upload failed ({exc.code}): {detail}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"PerfStation JTL upload failed: {exc.reason}") from exc

from __future__ import annotations

import csv
import gzip
import json
import logging
import queue
import threading
import uuid
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import IO, Any
from urllib.parse import quote

from perfstation_aiolocust.http_client import PerfStationRequestError, post
from perfstation_aiolocust.sample import JTL_HEADERS, PerfStationSample

logger = logging.getLogger(__name__)

_STOP_SENTINEL = object()
_CHUNK_BYTES = 1024 * 1024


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
            # aiohttp keeps invalid UTF-8 in headers and reasons as lone surrogates. A locustfile can put
            # such text in an error message. Escape it: a strict encoder would stop the export.
            text_options = {"encoding": "utf-8", "errors": "backslashreplace", "newline": ""}
            if self.output_path.suffix == ".gz":
                self._file = gzip.open(self.output_path, mode="wt", **text_options)
            else:
                self._file = open(self.output_path, mode="w", **text_options)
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
            self._close_file()

    def _close_file(self) -> None:
        file, self._file = self._file, None
        if file is None:
            return
        try:
            # close() writes the buffered rows and the gzip trailer, so it can fail as a write can.
            file.close()
        except Exception as exc:
            if self.write_error is None:
                self.write_error = exc
                logger.exception("Error while closing JTL output %s", self.output_path)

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


def _open_unpacked(path: Path) -> IO[bytes]:
    return gzip.open(path, mode="rb") if path.suffix == ".gz" else open(path, mode="rb")


def _read_chunks(path: Path) -> Iterator[bytes]:
    with _open_unpacked(path) as f:
        while chunk := f.read(_CHUNK_BYTES):
            yield chunk


def _multipart_form_data(
    fields: list[tuple[str, str]],
    files: list[tuple[str, str, Path]],
) -> tuple[Iterator[bytes], int, str]:
    """Return the body, its length and its content type.

    The body is read from disk in chunks, because the JTL of a long run can be larger than the memory.
    """
    boundary = f"----perfstation-{uuid.uuid4().hex}"
    parts: list[bytes | Path] = [
        f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode("utf-8")
        for name, value in fields
    ]
    for field_name, filename, path in files:
        parts += [
            f'--{boundary}\r\nContent-Disposition: form-data; name="{field_name}"; filename="{filename}"\r\n'
            "Content-Type: text/csv\r\n\r\n".encode("utf-8"),
            path,
            b"\r\n",
        ]
    parts.append(f"--{boundary}--\r\n".encode("ascii"))

    length = sum(
        len(part) if isinstance(part, bytes) else sum(len(chunk) for chunk in _read_chunks(part)) for part in parts
    )

    def body() -> Iterator[bytes]:
        for part in parts:
            if isinstance(part, bytes):
                yield part
            else:
                yield from _read_chunks(part)

    return body(), length, f"multipart/form-data; boundary={boundary}"


def _upload_name(path: Path) -> str:
    if path.suffix != ".gz":
        return path.name
    return path.stem if path.stem.endswith((".jtl", ".csv")) else f"{path.stem}.jtl"


def upload_jtl_to_perfstation(jtl_path: str | Path, config: JtlUploadConfig) -> dict[str, Any]:
    """Upload a plain or gzipped JTL CSV file to PerfStation's report import endpoint."""
    path = Path(jtl_path)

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

    files: list[tuple[str, str, Path]] = [("kpi", _upload_name(path), path)]
    if config.monitoring_path is not None:
        mon_path = Path(config.monitoring_path)
        if mon_path.is_file():
            files.append(("monitoring", mon_path.name, mon_path))

    body, content_length, content_type = _multipart_form_data(fields, files)
    base_url = config.backend_url.rstrip("/")
    project = quote(config.project, safe="")
    scenario = quote(config.scenario, safe="")
    url = f"{base_url}/api/v1/projects/{project}/scenarios/{scenario}/items"

    headers = {
        "Content-Type": content_type,
        "Content-Length": str(content_length),
        "x-access-token": config.api_token,
    }
    if config.idempotency_key:
        headers["Idempotency-Key"] = config.idempotency_key

    try:
        raw = post(url, body, headers, config.timeout_s)
    except PerfStationRequestError as exc:
        raise PerfStationRequestError(f"PerfStation JTL upload failed: {exc}", exc.status) from exc
    try:
        result = json.loads(raw)
    except ValueError:
        result = None
    if not isinstance(result, dict) or not result.get("itemId"):
        raise PerfStationRequestError(f"PerfStation JTL upload did not return an itemId (response={raw[:300]!r})")
    return result

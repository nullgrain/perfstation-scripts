from __future__ import annotations

import http.client
import urllib.error
import urllib.request
from collections.abc import Iterable


class PerfStationRequestError(RuntimeError):
    """A request to PerfStation failed. ``status`` is None when there was no HTTP response."""

    def __init__(self, message: str, status: int | None = None) -> None:
        super().__init__(message)
        self.status = status


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    """urllib follows a redirected POST with a GET: the data is lost, but the answer can be 200."""

    def redirect_request(self, *args: object, **kwargs: object) -> None:
        return None


_opener = urllib.request.build_opener(_NoRedirectHandler)


def post(url: str, data: bytes | Iterable[bytes], headers: dict[str, str], timeout_s: float) -> str:
    """Send a POST request and return the response body. Redirects are errors."""
    req = urllib.request.Request(url, data=data, headers=headers, method="POST")
    try:
        with _opener.open(req, timeout=timeout_s) as resp:
            return resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        with exc:
            if 300 <= exc.code < 400:
                detail = f"redirect to {exc.headers.get('Location')}; configure the final URL"
            else:
                detail = exc.read().decode("utf-8", errors="replace")
        raise PerfStationRequestError(f"HTTP {exc.code} from {url}: {detail}", exc.code) from exc
    except (OSError, http.client.HTTPException) as exc:
        raise PerfStationRequestError(f"Request to {url} failed: {exc}") from exc

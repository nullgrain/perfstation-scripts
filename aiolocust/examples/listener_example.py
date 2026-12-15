import asyncio

from aiolocust import HttpUser
from perfstation_aiolocust import enable_from_env

# Set PERFSTATION_MODE=listener and PERFSTATION_* environment variables before running.
enable_from_env()


class ApiUser(HttpUser):
    host = "http://localhost:8080"

    async def run(self) -> None:
        async with self.client.get("/", name="GET /"):
            pass
        await asyncio.sleep(0.1)

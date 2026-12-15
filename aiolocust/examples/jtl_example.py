import asyncio

from aiolocust import HttpUser
from perfstation_aiolocust import enable_jtl_export

enable_jtl_export("results.jtl.gz")


class ApiUser(HttpUser):
    host = "http://localhost:8080"

    async def run(self) -> None:
        async with self.client.get("/", name="GET /"):
            pass
        await asyncio.sleep(0.1)

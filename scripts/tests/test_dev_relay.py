"""Socket integration tests using a StubEchoServer, with no models or business DB access."""
import asyncio
import importlib.util
import os
import unittest
from pathlib import Path

SPEC = importlib.util.spec_from_file_location("dev_relay", Path(__file__).parents[1] / "dev/relay.py")
relay = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(relay)


class StubEchoServer:
    @staticmethod
    async def handle(reader, writer):
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
        writer.close()
        await writer.wait_closed()


class RelayTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.previous = {key: os.environ.get(key) for key in ("PM_RELAY_HOST", "PM_RELAY_PORT")}
        self.echo = await asyncio.start_server(StubEchoServer.handle, "127.0.0.1", 0)
        os.environ["PM_RELAY_HOST"] = "127.0.0.1"
        os.environ["PM_RELAY_PORT"] = str(self.echo.sockets[0].getsockname()[1])
        self.proxy = await asyncio.start_server(relay.relay, "127.0.0.1", 0)

    async def asyncTearDown(self):
        for server in (self.proxy, self.echo):
            server.close()
            await server.wait_closed()
        for key, value in self.previous.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value

    async def roundtrip(self, payload):
        reader, writer = await asyncio.open_connection("127.0.0.1", self.proxy.sockets[0].getsockname()[1])
        writer.write(payload)
        await writer.drain()
        result = await asyncio.wait_for(reader.readexactly(len(payload)), 3)
        writer.write_eof()
        self.assertEqual(await asyncio.wait_for(reader.read(), 3), b"")
        writer.close()
        await writer.wait_closed()
        return result

    async def test_large_payload_and_half_close_are_preserved(self):
        payload = bytes(range(256)) * 1024
        self.assertEqual(await self.roundtrip(payload), payload)

    async def test_concurrent_streams_do_not_mix(self):
        payloads = [bytes([index]) * 10000 for index in range(8)]
        self.assertEqual(await asyncio.gather(*(self.roundtrip(p) for p in payloads)), payloads)

    async def test_unavailable_backend_closes_without_fabricating_a_response(self):
        self.echo.close()
        await self.echo.wait_closed()
        reader, writer = await asyncio.open_connection("127.0.0.1", self.proxy.sockets[0].getsockname()[1])
        self.assertEqual(await asyncio.wait_for(reader.read(), 3), b"")
        writer.close()
        await writer.wait_closed()


if __name__ == "__main__":
    unittest.main()

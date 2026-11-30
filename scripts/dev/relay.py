"""Development-only TCP relay. Never interprets, records or manufactures application responses."""
from __future__ import annotations

import asyncio
import os
import sys
import urllib.request


async def forward(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
        if writer.can_write_eof():
            writer.write_eof()
    except (ConnectionError, OSError):
        pass


async def relay(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    upstream = None
    try:
        remote, upstream = await asyncio.wait_for(
            asyncio.open_connection(os.environ["PM_RELAY_HOST"], int(os.environ["PM_RELAY_PORT"])),
            timeout=5,
        )
        await asyncio.gather(forward(reader, upstream), forward(remote, writer))
    except (ConnectionError, OSError, TimeoutError):
        # Do not log traffic, credentials, prompts or exception strings.
        pass
    finally:
        for stream in (upstream, writer):
            if stream is not None:
                stream.close()
                try:
                    await stream.wait_closed()
                except (ConnectionError, OSError):
                    pass


async def main() -> None:
    server = await asyncio.start_server(relay, "0.0.0.0", 8080)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    if "--health" in sys.argv:
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with opener.open("http://127.0.0.1:8080/actuator/health/readiness", timeout=3) as response:
                sys.exit(0 if response.status == 200 else 1)
        except (OSError, ValueError):
            sys.exit(1)
    asyncio.run(main())

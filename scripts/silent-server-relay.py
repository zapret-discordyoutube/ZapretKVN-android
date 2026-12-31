#!/usr/bin/env python3
"""The way to a real server that a device test can cut and give back (SilentServerInstrumentedTest).

Run it on the machine of the emulator (10.0.2.2 of the guest is its loopback): scripts/silent-server-relay.py
Port 28443 carries connections to the target. Port 28444 takes one command a connection:
  target HOST:PORT | open | cut (accepted connections stay without a byte) | count (connections accepted so far)
  freeze | thaw (nothing passes for a while and then goes on, no connection is lost) | slow BYTES (every connection carries so many a second, 0 = no limit) | hush | speak (new connections get no byte, the old ones go on; and back)
"""
import asyncio

state = {"target": None, "open": True, "count": 0, "rate": 0}
held = set()
flows = asyncio.Event()


def drop():
    for writer in list(held):
        writer.transport.abort()
    held.clear()


async def pipe(reader, writer):
    try:
        while data := await reader.read(8192 if state["rate"] else 65536):
            await flows.wait()
            writer.write(data)
            await writer.drain()
            if state["rate"]:
                await asyncio.sleep(len(data) / state["rate"])
    except OSError:
        pass
    finally:
        writer.close()


async def carry(reader, writer):
    state["count"] += 1
    held.add(writer)
    if not state["open"] or state["target"] is None:
        return
    try:
        r, w = await asyncio.open_connection(*state["target"])
    except OSError:
        writer.transport.abort()
        return
    held.add(w)
    await asyncio.gather(pipe(reader, w), pipe(r, writer))
    held.discard(w)
    held.discard(writer)


async def control(reader, writer):
    command, _, rest = (await reader.readline()).decode().strip().partition(" ")
    answer = "ok"
    if command == "target":
        host, _, port = rest.rpartition(":")
        state["target"] = (host, int(port))
    elif command in ("open", "cut"):
        state["open"] = command == "open"
        state["rate"] = 0
        flows.set()
        drop()
    elif command == "freeze":
        flows.clear()
    elif command == "thaw":
        flows.set()
    elif command == "slow":
        state["rate"] = int(rest)
    elif command in ("hush", "speak"):
        state["open"] = command == "speak"
    elif command == "count":
        answer = str(state["count"])
    else:
        answer = "?"
    writer.write((answer + "\n").encode())
    await writer.drain()
    writer.close()


async def main():
    flows.set()
    a = await asyncio.start_server(carry, "127.0.0.1", 28443)
    b = await asyncio.start_server(control, "127.0.0.1", 28444)
    await asyncio.gather(a.serve_forever(), b.serve_forever())


asyncio.run(main())

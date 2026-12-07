#!/usr/bin/env python3
"""Loopback benchmark for a durable group journal. Uses synthetic ciphertext only."""

import argparse
import asyncio
import json
import math
import sqlite3
import tempfile
import time
from pathlib import Path


class Journal:
    def __init__(self, path):
        self.db = sqlite3.connect(path)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=FULL")
        self.db.execute(
            """CREATE TABLE IF NOT EXISTS entry (
                seq INTEGER PRIMARY KEY,
                event_id TEXT NOT NULL UNIQUE,
                payload TEXT NOT NULL
            )"""
        )

    def append(self, event_id, payload):
        self.db.execute(
            "INSERT INTO entry(event_id,payload) VALUES (?,?) ON CONFLICT(event_id) DO NOTHING",
            (event_id, payload),
        )
        sequence, original = self.db.execute(
            "SELECT seq,payload FROM entry WHERE event_id=?", (event_id,)
        ).fetchone()
        if original != payload:
            raise ValueError("conflicting event ID")
        return sequence

    def read(self, after):
        return self.db.execute(
            "SELECT seq,event_id,payload FROM entry WHERE seq>? ORDER BY seq LIMIT 64", (after,)
        ).fetchall()


async def run_case(directory, members, messages, rate, burst, slow_members, slow_delay):
    journal = Journal(directory / f"journal-{members}.sqlite")
    handlers = set()
    send_started = {}
    confirmed = []
    received = []
    received_slow = []
    changed = asyncio.Event()
    published = asyncio.Event()
    pages = {}
    latest = 0
    writes = asyncio.Queue(maxsize=4096)

    async def publish_batches():
        nonlocal published
        while True:
            await changed.wait()
            await asyncio.sleep(0.01)
            changed.clear()
            pages.clear()
            ready, published = published, asyncio.Event()
            ready.set()

    publisher = asyncio.create_task(publish_batches())

    async def commit_writes():
        nonlocal latest
        while True:
            batch = [await writes.get()]
            await asyncio.sleep(0.004)
            for _ in range(63):
                if writes.empty():
                    break
                batch.append(writes.get_nowait())
            results = []
            with journal.db:
                for event_id, payload, _ in batch:
                    try:
                        results.append(journal.append(event_id, payload))
                    except ValueError as error:
                        results.append({"error": str(error)})
            for (_, _, reply), result in zip(batch, results):
                if isinstance(result, int) and result > latest:
                    latest = result
                    changed.set()
                if not reply.done():
                    reply.set_result(result)

    committer = asyncio.create_task(commit_writes())

    async def serve(reader, writer):
        handler = asyncio.current_task()
        handlers.add(handler)
        try:
            while line := await reader.readline():
                request = json.loads(line)
                try:
                    if request["operation"] == "append":
                        reply = asyncio.get_running_loop().create_future()
                        await writes.put((request["id"], request["payload"], reply))
                        result = await reply
                    elif request["operation"] == "subscribe":
                        cursor = request["after"]
                        while True:
                            if cursor >= latest:
                                await published.wait()
                            else:
                                page = pages.get(cursor)
                                if page is None:
                                    entries = journal.read(cursor)
                                    page = entries[-1][0], json.dumps(entries, separators=(",", ":")).encode() + b"\n"
                                    pages[cursor] = page
                                cursor, batch = page
                                writer.write(batch)
                                await writer.drain()
                    else:
                        raise ValueError("unknown operation")
                    reply = json.dumps(result, separators=(",", ":")).encode() + b"\n"
                except ValueError as error:
                    reply = json.dumps({"error": str(error)}).encode() + b"\n"
                writer.write(reply)
                await writer.drain()
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            handlers.discard(handler)
            writer.close()

    server = await asyncio.start_server(serve, "127.0.0.1", 0, backlog=2048, limit=1_048_576)
    address = server.sockets[0].getsockname()

    async def request(client, operation, **fields):
        reader, writer = client
        writer.write(json.dumps({"operation": operation, **fields}).encode() + b"\n")
        await writer.drain()
        response = await reader.readline()
        if not response:
            raise RuntimeError("journal connection closed")
        return json.loads(response)

    async def consume(client, slow):
        cursor = 0
        reader, writer = client
        writer.write(b'{"operation":"subscribe","after":0}\n')
        await writer.drain()
        timings = received_slow if slow else received
        while cursor < messages + burst:
            if slow:
                await asyncio.sleep(slow_delay)
            entries = json.loads(await reader.readline())
            for sequence, event_id, payload in entries:
                assert sequence == cursor + 1 and len(payload) == 1024
                cursor = sequence
                timings.append(time.perf_counter() - send_started[event_id])
        return cursor

    async def publish(client, event_id):
        payload = "x" * 1024
        started = time.perf_counter()
        send_started[event_id] = started
        position = await request(client, "append", id=event_id, payload=payload)
        confirmed.append(time.perf_counter() - started)
        return position

    clients = []
    consumers = []
    try:
        for start in range(0, members, 64):
            clients.extend(await asyncio.gather(*(
                asyncio.open_connection(*address, limit=1_048_576)
                for _ in range(start, min(start + 64, members))
            )))
        consumers = [asyncio.create_task(consume(client, index < slow_members)) for index, client in enumerate(clients)]
        producers = [await asyncio.open_connection(*address, limit=1_048_576)
                     for _ in range(max(1, min(members, burst)))]
        clients.extend(producers)
        for number in range(messages):
            assert await publish(producers[0], f"steady-{number}") == number + 1
            await asyncio.sleep(1 / rate)
        steady_commit = confirmed[:]
        if burst:
            async def burst_sender(index, client):
                for number in range(index, burst, len(producers)):
                    await publish(client, f"burst-{number}")

            await asyncio.gather(*(burst_sender(index, client) for index, client in enumerate(producers)))
        assert await asyncio.wait_for(asyncio.gather(*consumers), 30) == [messages + burst] * members
        duplicate = await request(producers[0], "append", id="steady-0", payload="x" * 1024)
        conflict = await request(producers[0], "append", id="steady-0", payload="y" * 1024)
        assert duplicate == 1 and conflict == {"error": "conflicting event ID"}
        last_position = messages + burst
        reconnect = await asyncio.open_connection(*address, limit=1_048_576)
        clients.append(reconnect)
        reader, writer = reconnect
        writer.write(json.dumps({"operation": "subscribe", "after": last_position - 1}).encode() + b"\n")
        await writer.drain()
        resumed = json.loads(await asyncio.wait_for(reader.readline(), 5))
        assert [entry[0] for entry in resumed] == [last_position]
        reopened = sqlite3.connect(directory / f"journal-{members}.sqlite")
        try:
            assert reopened.execute("SELECT COUNT(*) FROM entry").fetchone()[0] == last_position
        finally:
            reopened.close()
        return {
            "members": members,
            "events": messages + burst,
            "deliveries": len(received) + len(received_slow),
            "steady_commit_p95_ms": percentile(steady_commit),
            "burst_commit_p95_ms": percentile(confirmed[messages:]) if burst else None,
            "receive_p95_ms": percentile(received) if received else None,
            "slow_receive_p95_ms": percentile(received_slow) if received_slow else None,
        }
    finally:
        publisher.cancel()
        committer.cancel()
        await asyncio.gather(publisher, committer, return_exceptions=True)
        for task in consumers:
            task.cancel()
        if consumers:
            await asyncio.gather(*consumers, return_exceptions=True)
        for _, writer in clients:
            writer.close()
        await asyncio.gather(*(writer.wait_closed() for _, writer in clients), return_exceptions=True)
        server.close()
        active = list(handlers)
        for handler in active:
            handler.cancel()
        await asyncio.gather(*active, return_exceptions=True)
        await server.wait_closed()
        journal.db.close()


def percentile(samples):
    return round(sorted(samples)[math.ceil(len(samples) * 0.95) - 1] * 1000, 2)


async def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--members", nargs="+", type=int, default=[10, 100, 1000])
    parser.add_argument("--messages", type=int, default=30)
    parser.add_argument("--rate", type=float, default=20)
    parser.add_argument("--burst", type=int, default=0)
    parser.add_argument("--slow-members", type=int, default=0)
    parser.add_argument("--slow-delay-ms", type=int, default=250)
    args = parser.parse_args()
    if (not all(1 <= count <= 1000 for count in args.members) or args.messages < 1 or args.rate <= 0
        or args.burst < 0 or not 0 <= args.slow_members <= min(args.members) or args.slow_delay_ms < 0):
        parser.error("invalid workload")
    with tempfile.TemporaryDirectory(prefix="submarine-journal-") as directory:
        for count in args.members:
            results = await run_case(Path(directory), count, args.messages, args.rate, args.burst,
                                     args.slow_members, args.slow_delay_ms / 1000)
            print(json.dumps(results), flush=True)


if __name__ == "__main__":
    asyncio.run(main())

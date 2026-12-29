#!/usr/bin/env python3
"""Counts the bytes between the app and its yabrp server, request by request. See docs/measuring.md.

usage: counter.py <listen port> <server port> <log file>

The app calls 10.0.2.2:<listen port>, which is this machine. Each line of the log is one request:
{"t0": ms, "t1": ms, "method", "route", "up": bytes, "down": bytes, "status"}, with "up" and "down" the bytes on the TCP
connection, headers included. The app sends one request at a time on a connection and waits for the whole answer, so the
answer is everything that comes back until the next request.
"""
import asyncio
import json
import re
import signal
import sys
import time

ID = re.compile(r"^(?=.*\d)[A-Za-z0-9_-]{8,}$")


def route(path):
    path = path.split("?")[0].removeprefix("/api/v1")
    return "/".join("{id}" if ID.match(part) else part for part in path.split("/"))


class Connection:
    count = 0

    def __init__(self, log):
        Connection.count += 1
        self.number = Connection.count
        self.requests = 0
        self.log = log
        self.current = None

    def up(self, data):
        now = time.time() * 1000
        # A request starts when the app sends after the server answered, or at the start of the connection.
        if self.current is None or self.current["down"] > 0:
            self.finish()
            head = data.split(b"\r\n\r\n", 1)[0].decode("latin-1").lower()
            line = data.split(b"\r\n", 1)[0].decode("latin-1").split(" ")
            self.requests += 1
            # A new connection is a new TLS handshake on a server behind https.
            self.current = {"t0": round(now), "t1": round(now), "method": line[0], "route": route(line[1]) if len(line) > 1 else "?", "up": 0, "down": 0, "status": 0,
                            "connection": self.number, "newConnection": self.requests == 1, "asksGzip": bool(re.search(r"^accept-encoding:.*gzip", head, re.M)),
                            "sendsGzip": bool(re.search(r"^content-encoding:.*gzip", head, re.M))}
        self.current["up"] += len(data)
        self.current["t1"] = round(now)

    def down(self, data):
        if self.current is None:
            return
        if self.current["down"] == 0 and data.startswith(b"HTTP/"):
            self.current["status"] = int(data.split(b" ", 2)[1])
            head = data.split(b"\r\n\r\n", 1)[0].decode("latin-1").lower()
            self.current["gzipped"] = bool(re.search(r"^content-encoding:.*gzip", head, re.M))
        self.current["down"] += len(data)
        self.current["t1"] = round(time.time() * 1000)

    def finish(self):
        if self.current:
            self.log.write(json.dumps(self.current) + "\n")
            self.log.flush()
        self.current = None


async def pump(reader, writer, seen):
    try:
        while data := await reader.read(65536):
            seen(data)
            writer.write(data)
            await writer.drain()
    except (ConnectionError, asyncio.CancelledError):
        pass
    finally:
        writer.close()


async def main(listen, target, path):
    log = open(path, "a")
    open_connections = set()
    stop = asyncio.Event()
    # The last request of a connection is written when it ends, so a stop writes them all.
    asyncio.get_running_loop().add_signal_handler(signal.SIGTERM, stop.set)

    async def handle(app_reader, app_writer):
        try:
            server_reader, server_writer = await asyncio.open_connection("127.0.0.1", target)
        except OSError:
            app_writer.close()
            return
        connection = Connection(log)
        open_connections.add(connection)
        await asyncio.gather(pump(app_reader, server_writer, connection.up), pump(server_reader, app_writer, connection.down))
        connection.finish()
        open_connections.discard(connection)

    server = await asyncio.start_server(handle, "127.0.0.1", listen)
    async with server:
        await stop.wait()
    for connection in open_connections:
        connection.finish()


if __name__ == "__main__":
    asyncio.run(main(int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]))

#!/usr/bin/env python3
"""A slow mobile line for all traffic of the emulated phone, as an HTTP proxy (CONNECT for HTTPS).

The same model as android/src/test/.../slow/Line.kt: both ways limited, one queue each way that serves the connections in turn, a
round trip for TCP (and one for TLS on plain HTTP, which the real server would have), lost segments a round trip late, gaps and
changes of network. Point the phone at it with `adb shell settings put global http_proxy 10.0.2.2:<port>`. 10.0.2.2 is the host of
the emulator, so a server on this machine is http://10.0.2.2:<its port>.

usage: slow-line.py <port> <control file> <log file> [allowed hosts, comma separated]
Without the list every host may pass. With it, others get 403, so the updates of other apps do not take the line.
The control file takes lines while it runs: `net N2`, `gap 60` (seconds from now), `move` (open connections go silent), `reset`, and
`cut /replan 25`: the next answer to a plain HTTP request with that text in its path stops after its first segment, as `move` and
`gap 25` at that moment. `check 204` (the default) answers Android's own check of a network (http://.../generate_204) here, as a real
network would, without asking anybody. `check 403` refuses it, so Android never calls the network validated.
The log has one JSON line for each request and each tunnel.
"""
import asyncio, collections, json, random, sys, time

NETS = {  # down bit/s, up bit/s, round trip s, lost share
    "N0": (50_000_000, 20_000_000, 0.020, 0.0),
    "N1": (3_000_000, 1_000_000, 0.100, 0.0),
    "N2": (384_000, 128_000, 0.200, 0.01),
    "N3": (100_000, 50_000, 0.500, 0.03),
}
SEGMENT, HEADERS = 1448, 52
SYN_AT = (0, 1, 3, 7)
CONNECT_TIMEOUT = 10
EOF = b""
ALLOWED = set(sys.argv[4].split(",")) if len(sys.argv) > 4 else None

net = NETS["N0"]
net_name = "N0"
gaps = []
links = []
cut = None
check = 204
rand = random.Random(1)
loop = None
log = None


def now():
    return loop.time()


def signal(t):
    while True:
        g = next((g for g in gaps if g[0] <= t <= g[1]), None)
        if g is None:
            return t
        t = g[1] + 0.001


def note(**what):
    what["t"] = round(time.time(), 3)
    log.write(json.dumps(what) + "\n")
    log.flush()


class Pipe:
    def __init__(self, down):
        self.down, self.queues, self.last, self.clock, self.wake, self.idle = down, collections.OrderedDict(), None, 0.0, asyncio.Event(), True

    def put(self, link, chunk):
        self.queues.setdefault(link, collections.deque()).append(chunk)
        self.wake.set()

    def drop(self, link):
        self.queues.pop(link, None)

    async def next(self):
        while True:
            t = now()
            for link, q in self.queues.items():
                if link.dead:
                    q.clear()
            ready = [l for l, q in self.queues.items() if q and l.ready_at <= t]
            if ready:
                order = list(self.queues)
                start = order.index(self.last) if self.last in order else -1
                pick = min(ready, key=lambda l: (order.index(l) - start - 1) % len(order))
                self.last = pick
                q = self.queues[pick]
                return pick, q.popleft(), len(q)
            soonest = min((l.ready_at for l, q in self.queues.items() if q), default=None)
            self.idle = True
            self.wake.clear()
            try:
                await asyncio.wait_for(self.wake.wait(), 0.1 if soonest is None else max(0.001, min(soonest - t, 0.1)))
            except asyncio.TimeoutError:
                pass

    async def run(self):
        while True:
            link, chunk, behind = await self.next()
            down, up, rtt, loss = net
            send = (len(chunk) + HEADERS) * 8 / (down if self.down else up)
            # The clock of a busy line goes on from its last segment, so a sleep that took longer on a busy machine costs no rate.
            self.clock = signal(max(self.clock, now()) if self.idle else self.clock) + send
            self.idle = False
            arrive = self.clock + rtt / 2
            if chunk is not EOF and rand.random() < loss:
                arrive += rtt * (1 if behind >= 3 else 2)
                self.clock += send
            link.deliver(self.down, chunk, signal(arrive))
            ahead = self.clock - now()
            if ahead > 0.002:
                await asyncio.sleep(ahead)


DOWN, UP = None, None


class Link:
    def __init__(self, phone_reader, phone_writer):
        self.pr, self.pw, self.sr, self.sw = phone_reader, phone_writer, None, None
        self.ready_at, self.dead, self.ended = float("inf"), False, False
        self.last = {True: 0.0, False: 0.0}
        self.bytes = {True: 0, False: 0}
        self.opened = now()
        self.what = {}
        self.ask = None

    def asked(self, line):
        """A request on a plain HTTP connection. The one before it ends here."""
        self.done()
        note(kind="asked", req=line[:160])
        self.ask = {"kind": "request", "req": line[:160], "at": round(now() - self.opened, 3), "down": 0}

    def done(self):
        if self.ask:
            note(**self.ask)
            self.ask = None

    def deliver(self, down, chunk, at):
        at = max(at, self.last[down] + 1e-6)
        self.last[down] = at
        loop.call_at(at, self.write, down, chunk)

    def write(self, down, chunk):
        if self.dead or self.ended:
            return
        w = self.pw if down else self.sw
        try:
            if chunk is EOF:
                if w.can_write_eof():
                    w.write_eof()
            else:
                w.write(chunk)
                self.bytes[down] += len(chunk)
                if down and self.ask:
                    self.ask.setdefault("first", round(now() - self.opened - self.ask["at"], 3))
                    self.ask["last"] = round(now() - self.opened - self.ask["at"], 3)
                    self.ask["down"] += len(chunk)
                if down and "first" not in self.what:
                    self.what["first"] = round(now() - self.opened, 3)
                if down and cut and self.ask and cut[0] in self.ask["req"]:
                    cut_now(self.ask["req"])
        except (ConnectionError, RuntimeError):
            self.close()

    def close(self, reset=False):
        if self.ended:
            return
        self.ended = True
        self.done()
        DOWN.drop(self)
        UP.drop(self)
        for w in (self.pw, self.sw):
            if w is None:
                continue
            try:
                if reset:
                    w.transport.abort()
                else:
                    w.close()
            except Exception:
                pass
        note(kind="link", s=round(now() - self.opened, 3), down=self.bytes[True], up=self.bytes[False], net=net_name, dead=self.dead, **self.what)

    async def pump(self, reader, pipe, rewrite=None):
        try:
            while not self.ended:
                data = await reader.read(SEGMENT)
                if not data:
                    pipe.put(self, EOF)
                    return
                if rewrite:
                    data = rewrite(data)
                for i in range(0, len(data), SEGMENT):
                    pipe.put(self, data[i:i + SEGMENT])
        except (ConnectionError, asyncio.IncompleteReadError):
            pipe.put(self, EOF)


def cut_now(req):
    """In the middle of an answer: every open connection goes silent, and nothing passes for a while."""
    global cut
    gaps.append((now(), now() + cut[1]))
    for l in links:
        l.dead = True
    note(kind="cut", req=req, gap=cut[1])
    cut = None


def handshake(link, rtt, extra):
    """When the first byte may go: the SYN that finds a signal and is not lost, plus the round trips. None after the connect timeout."""
    for at in SYN_AT:
        t = link.opened + at
        if signal(t) == t and signal(t + rtt) == t + rtt and rand.random() >= net[3] and rand.random() >= net[3]:
            return t + rtt * (1 + extra)
    return None


def origin_form(data, link=None):
    """http://10.0.2.2:8095/api/... becomes /api/..., because a server routes by the path. Only the start of each request."""
    for method in (b"GET ", b"POST ", b"PUT ", b"DELETE ", b"HEAD "):
        if data.startswith(method) and data[len(method):].startswith(b"http://"):
            rest = data[len(method) + 7:]
            slash = rest.find(b"/")
            if link:
                link.asked((method + rest[slash:]).split(b"\r\n", 1)[0].decode("latin-1"))
            return method + rest[slash:]
    return data


async def serve(reader, writer):
    link = Link(reader, writer)
    links.append(link)
    try:
        head = await reader.readuntil(b"\r\n\r\n")
    except Exception:
        writer.close()
        return
    first = head.split(b"\r\n", 1)[0].decode("latin-1")
    method, target = first.split(" ")[:2]
    if method == "CONNECT":
        host, port = target.rsplit(":", 1)
        extra, reply, rest = 0, b"HTTP/1.1 200 Connection established\r\n\r\n", b""
    else:
        hostport = target[7:].split("/", 1)[0]
        host, port = (hostport.rsplit(":", 1) + ["80"])[:2]
        extra, reply, rest = 1, b"", origin_form(head, link)
    if method == "GET" and target.split("?")[0].endswith(("/generate_204", "/gen_204")):
        writer.write(b"HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" if check == 204 else b"HTTP/1.1 403 Not on this line\r\nContent-Length: 0\r\n\r\n")
        note(kind="check", req=first[:160], answer=check)
        writer.close()
        return
    if host == "10.0.2.2":
        host = "127.0.0.1"
    link.what = {"req": f"{method} {target}"[:160]}
    if ALLOWED and host not in ALLOWED:
        writer.write(b"HTTP/1.1 403 Not on this line\r\nContent-Length: 0\r\n\r\n")
        writer.close()
        return
    note(kind="open", req=link.what["req"], net=net_name)
    ready = handshake(link, net[2], extra)
    if ready is None:
        await asyncio.sleep(max(0, link.opened + CONNECT_TIMEOUT - now()))
        link.what["result"] = "connect timeout"
        return link.close(reset=True)
    try:
        link.sr, link.sw = await asyncio.open_connection(host, int(port))
    except OSError as e:
        link.what["result"] = f"upstream {e}"
        return link.close()
    link.ready_at = ready
    if reply:
        DOWN.put(link, reply)
    if rest:
        UP.put(link, rest)
    await asyncio.gather(link.pump(reader, UP, None if reply else lambda d: origin_form(d, link)), link.pump(link.sr, DOWN))
    await asyncio.sleep(net[2] * 2)
    link.close()


async def control(path):
    global net, net_name, cut, check
    open(path, "a").close()
    with open(path) as f:
        f.seek(0, 2)
        while True:
            line = f.readline()
            if not line:
                await asyncio.sleep(0.2)
                continue
            word = line.split()
            if not word:
                continue
            if word[0] == "net" and word[1] in NETS:
                net, net_name = NETS[word[1]], word[1]
            elif word[0] == "gap":
                gaps.append((now(), now() + float(word[1])))
            elif word[0] == "move":
                for l in links:
                    l.dead = True
            elif word[0] == "cut" and len(word) == 3:
                cut = (word[1], float(word[2]))
            elif word[0] == "check" and word[1:] in (["204"], ["403"]):
                check = int(word[1])
            elif word[0] == "reset":
                for l in list(links):
                    l.close(reset=True)
            note(kind="control", line=line.strip())


async def main():
    global loop, log, DOWN, UP
    loop = asyncio.get_running_loop()
    log = open(sys.argv[3], "a")
    DOWN, UP = Pipe(True), Pipe(False)
    server = await asyncio.start_server(serve, "127.0.0.1", int(sys.argv[1]))
    note(kind="start", port=int(sys.argv[1]))
    await asyncio.gather(server.serve_forever(), DOWN.run(), UP.run(), control(sys.argv[2]))


if __name__ == "__main__":
    asyncio.run(main())

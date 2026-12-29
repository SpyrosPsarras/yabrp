package yabrp.android.slow

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.random.Random

/** A mobile network, both ways limited. Rates in bit/s, the round trip in ms, [loss] is the share of lost segments. */
data class Net(val name: String, val downBps: Long, val upBps: Long, val rttMs: Int, val loss: Double = 0.0)

/** The networks of the brief. N4 is N2 with gaps ([Line.gap]), N5 a change of [Line.net] or [Line.move] in the middle of an answer. */
object Nets {
    val N0 = Net("N0 fast", 50_000_000, 20_000_000, 20)
    val N1 = Net("N1 good 3G", 3_000_000, 1_000_000, 100)
    val N2 = Net("N2 plain 3G", 384_000, 128_000, 200, 0.01)
    val N3 = Net("N3 weak", 100_000, 50_000, 500, 0.03)
    val all = listOf(N0, N1, N2, N3)
}

private const val SEGMENT = 1448
private const val HEADERS = 52

/** Linux sends a SYN again after 1, 3 and 7 seconds. The app gives up after 10 (YabrpClient.connectTimeout). */
private val SYN_AT_MS = listOf(0.0, 1_000.0, 3_000.0, 7_000.0)
private const val CONNECT_TIMEOUT_MS = 10_000.0
private val EOF = ByteArray(0)

/**
 * A TCP proxy on localhost that behaves like a mobile network between the app and its server. Each way has one queue for all
 * connections, served in turn, so a map tile and a plan share the line. A connection needs a round trip for TCP and [tlsRtts] for TLS
 * before its first byte. A lost segment comes a round trip later, at the end of a burst two, and holds up the bytes behind it, as in
 * TCP. During a [gap] nothing moves and no connection opens: a SYN that finds no signal is sent again as Linux does, and after 10 s the
 * connection is reset, as a connect timeout would end it.
 *
 * shortcut: no congestion window. After a loss TCP sends slower for a few round trips, so on N2 and N3 real answers can be slower.
 */
class Line(toPort: Int, net: Net, seed: Long = 1, private val tlsRtts: Int = 1) : AutoCloseable {
    @Volatile
    var net = net

    private val random = Random(seed)
    private val zero = System.nanoTime()
    private val listeners = CopyOnWriteArrayList<ServerSocket>()
    val links = CopyOnWriteArrayList<Link>()

    /** The times at which bytes reached the phone. */
    private val arrivals = CopyOnWriteArrayList<Double>()

    /** When the first byte of an answer came after [t], or null. */
    fun firstByteAfter(t: Double) = arrivals.firstOrNull { it > t }

    /** The first line of each request, in the order the server got them. */
    val requests = CopyOnWriteArrayList<String>()
    private val gaps = CopyOnWriteArrayList<ClosedFloatingPointRange<Double>>()
    private val down = Pipe(true)
    private val up = Pipe(false)
    @Volatile
    private var closed = false

    /** Milliseconds since the line was made. */
    fun now() = (System.nanoTime() - zero) / 1e6

    fun gap(fromMs: Double, lengthMs: Double) {
        gaps += fromMs..fromMs + lengthMs
    }

    /** The first moment from [t] on with a signal. */
    private fun signal(t: Double): Double {
        var at = t
        while (true) at = (gaps.firstOrNull { at in it } ?: return at).endInclusive + 0.001
    }

    private fun lost() = synchronized(random) { random.nextDouble() < net.loss }

    val bytesDown get() = links.sumOf { it.down.get() }
    val bytesUp get() = links.sumOf { it.up.get() }

    /** The phone moved to another network: the open connections get nothing any more, new ones work on [to]. */
    fun move(to: Net) {
        links.forEach { it.dead = true }
        net = to
    }

    /** The open connections end with a reset, as when Android closes the sockets of a lost network. */
    fun reset() = links.forEach { it.close(reset = true) }

    /** The address of the server on [toPort] through this line. Several servers share it, as a map and yabrp do. */
    fun to(toPort: Int): String {
        val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        listeners += listener
        thread(isDaemon = true, name = "line-accept") {
            while (!closed) {
                val client = try { listener.accept() } catch (_: IOException) { break }
                Link(client, toPort).also { links += it }.start()
            }
        }
        return "http://127.0.0.1:${listener.localPort}"
    }

    val url = to(toPort)

    override fun close() {
        closed = true
        listeners.forEach { it.close() }
        links.forEach { it.close(reset = false) }
        down.stop()
        up.stop()
    }

    inner class Link(private val client: Socket, toPort: Int) {
        val openedMs = now()
        val down = AtomicLong()
        val up = AtomicLong()
        @Volatile
        var dead = false
        @Volatile
        var readyAt = Double.MAX_VALUE
        @Volatile
        private var ended = false
        @Volatile
        private var phoneClosed = false

        /** The phone still holds this connection. */
        val open get() = !ended && !phoneClosed
        private val server = Socket(InetAddress.getLoopbackAddress(), toPort)
        private val toClient = Delivery(client, down)
        private val toServer = Delivery(server, up)
        private var firstUp = true

        fun start() = thread(isDaemon = true, name = "line-open") {
            val rtt = net.rttMs.toDouble()
            val syn = SYN_AT_MS.map { openedMs + it }.firstOrNull { at -> signal(at) == at && signal(at + rtt) == at + rtt && !lost() && !lost() }
            if (syn == null) {
                Thread.sleep(max(0.0, openedMs + CONNECT_TIMEOUT_MS - now()).toLong())
                return@thread close(reset = true)
            }
            readyAt = syn + rtt * (1 + tlsRtts)
            pump(client, this@Line.up)
            pump(server, this@Line.down)
        }

        private fun pump(from: Socket, pipe: Pipe) = thread(isDaemon = true, name = "line-pump") {
            val input = try { from.getInputStream() } catch (_: IOException) { return@thread }
            val buffer = ByteArray(SEGMENT)
            while (!ended) {
                val n = try { input.read(buffer) } catch (_: IOException) { -1 }
                if (n < 0) {
                    if (from === client) phoneClosed = true
                    return@thread pipe.put(this, EOF)
                }
                if (pipe === this@Line.up && firstUp) {
                    firstUp = false
                    requests += String(buffer, 0, n).substringBefore('\r')
                } else if (pipe === this@Line.up) {
                    String(buffer, 0, minOf(n, 8)).takeIf { line -> listOf("GET ", "POST ", "PUT ", "DELETE ").any { line.startsWith(it) } }
                        ?.let { requests += String(buffer, 0, n).substringBefore('\r') }
                }
                pipe.put(this, buffer.copyOf(n))
            }
        }

        fun deliver(toDown: Boolean, chunk: ByteArray, atMs: Double) = (if (toDown) toClient else toServer).put(chunk, atMs)

        fun close(reset: Boolean) {
            if (ended) return
            ended = true
            this@Line.down.drop(this)
            this@Line.up.drop(this)
            listOf(client, server).forEach { socket ->
                runCatching {
                    if (reset) socket.setSoLinger(true, 0)
                    socket.close()
                }
            }
            toClient.stop()
            toServer.stop()
        }

        /** Writes the bytes of one way at the time they arrive. */
        inner class Delivery(private val to: Socket, private val count: AtomicLong) {
            private val queue = LinkedBlockingQueue<Pair<ByteArray, Double>>()
            private var lastMs = 0.0
            private val worker = thread(isDaemon = true, name = "line-deliver") {
                val output = try { to.getOutputStream() } catch (_: IOException) { return@thread }
                while (!ended) {
                    val (chunk, at) = try { queue.take() } catch (_: InterruptedException) { return@thread }
                    val wait = at - now()
                    if (wait > 0) try { Thread.sleep(wait.toLong(), ((wait % 1) * 1e6).toInt()) } catch (_: InterruptedException) { return@thread }
                    if (dead || ended) continue
                    try {
                        if (chunk === EOF) to.shutdownOutput() else output.write(chunk)
                        count.addAndGet(chunk.size.toLong())
                        if (to === client && chunk.isNotEmpty()) arrivals += now()
                    } catch (_: IOException) {
                        return@thread close(reset = false)
                    }
                }
            }

            fun put(chunk: ByteArray, atMs: Double) {
                lastMs = max(lastMs, atMs)
                queue.put(chunk to lastMs)
            }

            fun stop() = worker.interrupt()
        }
    }

    /** One way of the line. It sends the segments of all connections in turn, at the rate of [net]. */
    private inner class Pipe(private val isDown: Boolean) {
        private val lock = Object()
        private val queues = LinkedHashMap<Link, ArrayDeque<ByteArray>>()
        private var last: Link? = null
        private var clockMs = 0.0
        private var idle = true
        @Volatile
        private var stopped = false

        fun put(link: Link, chunk: ByteArray) = synchronized(lock) {
            queues.getOrPut(link) { ArrayDeque() }.addLast(chunk)
            lock.notifyAll()
        }

        fun drop(link: Link) = synchronized(lock) { queues.remove(link) }

        fun stop() {
            stopped = true
            synchronized(lock) { lock.notifyAll() }
        }

        /** The next connection in turn with something to send, its segment and how many wait behind it. */
        private fun next(): Triple<Link, ByteArray, Int>? = synchronized(lock) {
            while (!stopped) {
                val t = now()
                queues.filterKeys { it.dead }.values.forEach { it.clear() }
                val ready = queues.entries.filter { it.value.isNotEmpty() && it.key.readyAt <= t }
                if (ready.isNotEmpty()) {
                    val order = queues.keys.toList()
                    val from = order.indexOf(last)
                    val pick = ready.minBy { (order.indexOf(it.key) - from - 1).mod(order.size) }
                    last = pick.key
                    return@synchronized Triple(pick.key, pick.value.removeFirst(), pick.value.size)
                }
                val soonest = queues.entries.filter { it.value.isNotEmpty() }.minOfOrNull { it.key.readyAt }
                idle = true
                lock.wait(if (soonest == null) 100 else max(1.0, minOf(soonest - t, 100.0)).toLong())
            }
            null
        }

        private val worker = thread(isDaemon = true, name = "line-pipe") {
            while (!stopped) {
                val (link, chunk, behind) = next() ?: break
                val net = net
                val sendMs = (chunk.size + HEADERS) * 8_000.0 / if (isDown) net.downBps else net.upBps
                // A busy line goes on from its last segment, so a sleep that took longer on a busy machine costs no rate.
                clockMs = signal(if (idle) max(clockMs, now()) else clockMs) + sendMs
                idle = false
                var arrive = clockMs + net.rttMs / 2.0
                if (chunk !== EOF && lost()) {
                    // Sent again: a round trip later after three duplicate ACKs, or after a probe at the end of a burst.
                    arrive += net.rttMs * if (behind >= 3) 1.0 else 2.0
                    clockMs += sendMs
                }
                link.deliver(isDown, chunk, signal(arrive))
                val ahead = clockMs - now()
                if (ahead > 2) Thread.sleep(ahead.toLong())
            }
        }
    }
}

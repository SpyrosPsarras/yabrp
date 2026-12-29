package yabrp.server.plugs

import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import yabrp.server.chargers.importClient
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val KEY = "made-up-live-key"

/** All stations are made up. The messages are those of the NOBIL documentation of 16 August 2026, page 18. It never ran against the real stream, because there is no key yet. */
class NobilStreamTest {
    private var clock = Instant.parse("2026-12-28T10:00:00Z")
    private val http = importClient()
    private val keys = CopyOnWriteArrayList<String?>()

    private fun message(station: String, plug: String, status: String) = """{"nobilId":"$station","evseUId":"$plug","status":"$status"}"""

    private fun charger(id: String) = Charger("nobil:$id", "Test", LatLon(60.0, 10.0), null, listOf(Connector(Plug.CCS2, 150.0, 2), Connector(Plug.TYPE2, 22.0, 1)), "nobil", "credit", null)

    /** Enova's service: an address for the key, and behind it the stream. [connections] are the messages of each connection. */
    private fun withService(vararg connections: List<String>, test: suspend (NobilStream) -> Unit) = runBlocking {
        var count = 0
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                get("/real-time/v1/Realtime") {
                    keys += call.request.headers["x-api-key"]
                    if (keys.last() != KEY) return@get call.respond(HttpStatusCode.Unauthorized, "")
                    call.respondText("ws://127.0.0.1:${call.request.local.localPort}/stream?access_token=secret")
                }
                webSocket("/stream") {
                    val messages = connections.getOrNull(count++) ?: awaitCancellation()
                    for (text in messages) send(Frame.Text(text))
                    if (count < connections.size) close() else awaitCancellation()
                }
            }
        }.start()
        val address = "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}/real-time/v1/Realtime"
        val stream = NobilStream(http, KEY, address, pause = 20.milliseconds) { clock }
        val job = CoroutineScope(Dispatchers.Default).launch { stream.run() }
        try {
            withTimeout(20.seconds) { test(stream) }
        } finally {
            job.cancelAndJoin()
            server.stop(0, 0)
        }
    }

    private suspend fun NobilStream.until(size: Int) { while ((snapshot()?.plugs?.values?.sumOf { it.size } ?: 0) < size) delay(10) }
    private suspend fun NobilStream.see(id: String) = FreePlugs(listOf(this), http, CoroutineScope(Dispatchers.Default)) { clock }.now(listOf(charger(id))).single().connectors.map { it.now }

    @Test
    fun `the newest message of each plug counts, for the whole station`() = withService(
        listOf(message("NOR_00001", "a", "AVAILABLE"), message("NOR_00001", "b", "CHARGING"), message("SWE_00002", "c", "AVAILABLE"), message("NOR_00001", "a", "OUTOFORDER"), "not json", message("NOR_00001", "d", "AVAILABLE"), message("NOR_00003", "e", "UNKNOWN")),
    ) { stream ->
        stream.until(4)
        val seen = stream.see("NOR_00001")
        // The stream does not say which plug it is, so both kinds get the count of the station.
        assertEquals(seen[0], seen[1])
        assertEquals(listOf(1, 3, 1, true), seen[0]!!.run { listOf(free, known, broken, wholeStation) })
        assertNull(stream.see("NOR_00003")[0])
        assertNull(stream.see("NOR_99999")[0])
        assertEquals(KEY, keys.single())
    }

    @Test
    fun `a value stays fresh while the stream is open, because only changes come`() = withService(listOf(message("NOR_00001", "a", "AVAILABLE"))) { stream ->
        stream.until(1)
        clock = clock.plusSeconds(3 * 3600)
        assertEquals(clock.toEpochMilli(), stream.see("NOR_00001")[0]!!.atMs)
    }

    @Test
    fun `after a break the old values have the age of the break until they come again`() = withService(
        listOf(message("NOR_00001", "a", "AVAILABLE"), message("NOR_00002", "b", "AVAILABLE")), listOf(message("NOR_00002", "b", "CHARGING")),
    ) { stream ->
        while (stream.see("NOR_00002")[0]?.free != 0) delay(10)
        val broke = clock
        clock = clock.plusSeconds(600)
        assertEquals(broke.toEpochMilli(), stream.see("NOR_00001")[0]!!.atMs)
        assertEquals(clock.toEpochMilli(), stream.see("NOR_00002")[0]!!.atMs)
        assertTrue(keys.size >= 2)
    }

    @Test
    fun `a look while a station comes and goes finds it whole or not at all`() {
        val stream = NobilStream(http, KEY)
        val (come, go) = message("NOR_00001", "a", "AVAILABLE") to message("NOR_00001", "a", "REMOVED")
        val talking = kotlin.concurrent.thread { repeat(150_000) { stream.hear(come); stream.hear(go) } }
        while (talking.isAlive) stream.snapshot()?.let { assertEquals(it.plugs.keys, it.stationTimes.keys) }
        assertNull(stream.snapshot())
    }
}

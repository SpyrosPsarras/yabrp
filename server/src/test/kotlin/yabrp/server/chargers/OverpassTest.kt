package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OverpassTest {
    @Test
    fun `the chargers and the tunnels of a server take turns`() = runBlocking {
        val (now, most) = AtomicInteger() to AtomicInteger()
        val client = HttpClient(MockEngine {
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            delay(20)
            now.decrementAndGet()
            respond("{}")
        })
        List(4) { async { Overpass(client, "http://overpass").ask("query $it") } }.awaitAll()
        assertEquals(1, most.get())
    }

    @Test
    fun `a busy server is asked again later, and a wrong question is not`() = runBlocking {
        var asked = 0
        var status = HttpStatusCode.TooManyRequests
        val pauses = mutableListOf<Long>()
        val overpass = Overpass(HttpClient(MockEngine { asked++; if (asked < 3) respond("", status) else respond("{}") }), "http://overpass") { pauses += it.inWholeSeconds }
        assertEquals("{}", overpass.ask("query"))
        assertEquals(listOf(60L, 120L), pauses)

        asked = 0
        status = HttpStatusCode.BadRequest
        assertFailsWith<IllegalStateException> { overpass.ask("query") }
        assertEquals(1, asked)
    }

    @Test
    fun `an answer that is not the data is asked for again, also with status 200`() = runBlocking {
        val replies = ArrayDeque(listOf("<html>too busy</html>", """{"elements": [""", """{"elements": []}
"""))
        val overpass = Overpass(HttpClient(MockEngine { respond(replies.removeFirst()) }), "http://overpass") {}
        assertEquals("""{"elements": []}
""", overpass.ask("query"))
    }
}

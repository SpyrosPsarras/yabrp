package yabrp.server.files

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import yabrp.server.chargers.importClient
import yabrp.server.structures.STRUCTURE_FILES
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SharedFilesTest {
    @Test
    fun `a data server cannot send the client to another address`() = runBlocking {
        val asked = CopyOnWriteArrayList<String>()
        val inside = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            routing { get("/{path...}") { asked += "inside"; call.respondText("""{"format":1,"files":[]}""") } }
        }.start()
        val port = inside.engine.resolvedConnectors().first().port
        val data = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            routing { get("/v1/files.json") { asked += "data"; call.respondRedirect("http://127.0.0.1:$port/private") } }
        }.start()
        try {
            val shared = SharedFiles(importClient(), "http://127.0.0.1:${data.engine.resolvedConnectors().first().port}")
            assertContains(assertFailsWith<IllegalStateException> { shared.file(STRUCTURE_FILES, "NO") }.message!!, "302")
            assertEquals(listOf("data"), asked.toList())
        } finally {
            data.stop(0, 0)
            inside.stop(0, 0)
        }
    }
}

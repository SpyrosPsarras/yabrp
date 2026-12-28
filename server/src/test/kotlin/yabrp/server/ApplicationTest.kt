package yabrp.server

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class ApplicationTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `healthz says the process is up`() = testApplication {
        application { module(Database(dir.resolve("test.db"))) }

        val reply = client.get("/healthz")

        assertEquals(HttpStatusCode.OK, reply.status)
        assertEquals("""{"status":"ok"}""", reply.bodyAsText())
    }
}

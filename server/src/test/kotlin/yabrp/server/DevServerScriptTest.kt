package yabrp.server

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** scripts/dev-server stop, with a process that only looks like a server or not even that. */
class DevServerScriptTest {
    @TempDir
    lateinit var dir: Path

    private fun stop(): String {
        val script = ProcessBuilder("../scripts/dev-server", "stop").redirectErrorStream(true)
        script.environment()["YABRP_DATA_DIR"] = "$dir"
        val process = script.start()
        return process.inputStream.bufferedReader().readText().also { assertEquals(0, process.waitFor(), it) }
    }

    private fun process(name: String, data: Path): Process =
        ProcessBuilder("bash", "-c", "exec -a $name sleep 60").apply { environment()["YABRP_DATA_DIR"] = "$data" }.start().also {
            dir.resolve("server.pid").writeText("${it.pid()}\n")
            Thread.sleep(300) // until bash has become sleep
        }

    @Test
    fun `it stops its own server`() {
        val server = process("yabrp.server.ApplicationKt", dir)
        assertTrue("Stopped" in stop())
        assertFalse(server.isAlive)
        assertFalse(dir.resolve("server.pid").exists())
    }

    @Test
    fun `it leaves another process alone that has the number of an old server`() {
        for (other in listOf(process("something-else", dir), process("yabrp.server.ApplicationKt", dir.resolve("other")))) {
            dir.resolve("server.pid").writeText("${other.pid()}\n")
            val said = stop()
            assertTrue(other.isAlive, said)
            assertFalse(dir.resolve("server.pid").exists())
            other.destroy()
        }
    }
}

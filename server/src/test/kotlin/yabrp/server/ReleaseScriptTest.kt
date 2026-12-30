package yabrp.server

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** scripts/release-check, in a made-up repository. */
class ReleaseScriptTest {
    @TempDir
    lateinit var dir: Path

    private val script = File("../scripts/release-check").absolutePath

    private fun run(vararg command: String): Pair<Int, String> {
        val process = ProcessBuilder(*command).directory(dir.toFile()).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText().trim()
        return process.waitFor() to text
    }

    private fun git(vararg arguments: String) = run("git", "-c", "user.name=Test", "-c", "user.email=test@example.org", "-c", "commit.gpgsign=false", *arguments).also { assertEquals(0, it.first, it.second) }

    @BeforeTest
    fun repository() {
        git("init", "-q", "-b", "main")
        for (version in listOf("v0.9.0", "v0.10.0")) {
            git("commit", "-q", "--allow-empty", "-m", version)
            git("tag", version)
        }
        git("update-ref", "refs/remotes/origin/main", "HEAD")
    }

    @Test
    fun `only the highest version becomes latest`() {
        assertEquals(0 to "latest=true", run(script, "v0.10.0"))
        assertEquals(0 to "latest=false", run(script, "v0.9.0"))
        git("tag", "v0.11.0-test")
        assertEquals(0 to "latest=true", run(script, "v0.10.0"))
    }

    @Test
    fun `a version that is not on main is refused`() {
        git("checkout", "-q", "-b", "other")
        git("commit", "-q", "--allow-empty", "-m", "not on main")
        git("tag", "v1.0.0")
        val (code, text) = run(script, "v1.0.0")
        assertEquals(1, code)
        assertTrue("main" in text, text)
    }

    @Test
    fun `the workflow publishes only after the tests and this check`() {
        val workflow = File("../.github/workflows/image.yml").readText()
        assertTrue("needs: [test, walks, version]" in workflow)
        assertTrue("latest=\${{ needs.version.outputs.latest }}" in workflow)
        assertTrue("workflow_call:" in File("../.github/workflows/ci.yml").readText())
    }
}

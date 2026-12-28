package yabrp.server

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

class AccessCodeTest {
    @TempDir
    lateinit var dir: Path

    private fun code(vararg env: Pair<String, String>) = AccessCode.of(mapOf(*env), dir)

    @Test
    fun `the first start makes a code, and the next one has the same`() {
        assertTrue(code()!!.isNew)
        val made = code()!!
        assertTrue(Regex("[a-z2-9]{4}-[a-z2-9]{4}-[a-z2-9]{4}").matches(made.current()), made.current())
        assertFalse(code()!!.isNew)
        assertEquals(made.current(), code()!!.current())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("access-code"))))
    }

    @Test
    fun `people may type it with capitals and without the lines`() {
        val made = code()!!
        for (typed in listOf(made.current(), made.current().uppercase(), made.current().replace("-", ""), made.current().replace("-", " "))) assertTrue(made.matches(typed), typed)
        for (wrong in listOf("", "-", made.current().dropLast(1), made.current() + "a")) assertFalse(made.matches(wrong), wrong)
    }

    @Test
    fun `a new code works at once in the server that runs, and the old one no longer`() {
        val running = code()!!
        val old = running.current()

        val new = code()!!.replace()

        assertNotEquals(old, new)
        assertTrue(running.matches(new))
        assertFalse(running.matches(old))
    }

    @Test
    fun `an own code comes from the settings, must be long, and is taken literally`() {
        val own = code("YABRP_TOKEN" to "Correct-Horse-9")!!
        assertTrue(own.matches("Correct-Horse-9"))
        assertFalse(own.matches("correct-horse-9"))
        assertFalse(dir.resolve("access-code").exists())
        assertFailsWith<IllegalStateException> { own.replace() }
        assertFailsWith<IllegalStateException> { code("YABRP_TOKEN" to "short") }
    }

    @Test
    fun `only the test sources go without a code, and then only this machine can connect`() {
        assertNull(code("YABRP_SOURCES" to "dev"))
        assertNotNull(code("YABRP_SOURCES" to "dev", "YABRP_TOKEN" to "made-up-token"))
        assertEquals("127.0.0.1", listenAddress(null))
        assertEquals("0.0.0.0", listenAddress(code()))
    }

    @Test
    fun `ten different wrong codes stop an address for a while, but not the others`() {
        val time = TestTimeSource()
        val guesses = Guesses(time)
        repeat(9) { guesses.wrong("a", "guess $it") }
        assertFalse(guesses.tooMany("a"))
        guesses.wrong("a", "guess 9")
        assertTrue(guesses.tooMany("a"))
        assertFalse(guesses.tooMany("b"))
        time += 11.minutes
        assertFalse(guesses.tooMany("a"))
    }

    @Test
    fun `a phone that still has the old code is not somebody who guesses`() {
        val guesses = Guesses(TestTimeSource())
        repeat(1_000) { guesses.wrong("phone", "the old code") }
        assertFalse(guesses.tooMany("phone"))
    }
}

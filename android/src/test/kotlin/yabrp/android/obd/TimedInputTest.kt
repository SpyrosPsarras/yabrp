package yabrp.android.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream

class TimedInputTest {
    private val dongle = PipedOutputStream()
    private val input = TimedInput(PipedInputStream(dongle))

    @Test
    fun `gives what came, and null after the timeout`() {
        assertNull(input.read(0))
        dongle.write("OK\r\r>".toByteArray())
        dongle.flush()
        assertEquals("OK\r\r>", input.read(5_000)!!.decodeToString())
        assertNull(input.read(20))
    }

    @Test
    fun `a lost link fails every read after the last text`() {
        dongle.write("OK".toByteArray())
        dongle.close()
        assertEquals("OK", input.read(5_000)!!.decodeToString())
        repeat(2) { assertThrows(IOException::class.java) { input.read(5_000) } }
    }
}

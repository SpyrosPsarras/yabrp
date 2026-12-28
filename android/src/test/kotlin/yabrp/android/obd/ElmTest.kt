package yabrp.android.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ElmTest {
    private fun battery(text: String) = parseReply("22028C", text)
    private fun data(vararg bytes: Int) = Reply.Data(bytes.toList())

    @Test
    fun `reads the answer the car gave on 2026-11-15`() {
        assertEquals(data(0xB4), battery("7ED 04 62 02 8C B4\r\r"))
    }

    @Test
    fun `an echo, line feeds, missing spaces and padding do not matter`() {
        assertEquals(data(0xB4), battery("22028C\r7ED 04 62 02 8C B4 \r\r"))
        assertEquals(data(0xB4), battery("22 02 8C\r\n7ED0462028CB4\r\n\r\n"))
        assertEquals(data(0xB4), battery("7ED 04 62 02 8C B4 AA AA AA\r\r"))
    }

    @Test
    fun `puts a long answer together and cuts the padding`() {
        val bytes = listOf(0x62, 0x74, 0xCB) + List(92) { it }
        assertEquals(Reply.Data(bytes.drop(3)), parseReply("2274CB", FakeDongle.isoTp(bytes)))
    }

    @Test
    fun `a long answer with a lost or swapped frame is not used`() {
        val frames = FakeDongle.isoTp(listOf(0x62, 0x74, 0xCB) + List(30) { it }).split("\r")
        assertEquals(Reply.Unusable, parseReply("2274CB", (frames - frames[2]).joinToString("\r")))
        assertEquals(Reply.Unusable, parseReply("2274CB", frames.dropLast(1).joinToString("\r")))
        assertEquals(Reply.Unusable, parseReply("2274CB", listOf(frames[0], frames[2], frames[1]).joinToString("\r")))
    }

    @Test
    fun `waits past an answer that says wait`() {
        assertEquals(data(0xB4), battery("7ED 03 7F 22 78\r7ED 04 62 02 8C B4\r\r"))
        assertEquals(Reply.NoAnswer, battery("7ED 03 7F 22 78\r\r"))
    }

    @Test
    fun `a refusal is an answer`() {
        assertEquals(Reply.Refused(0x31), battery("7ED 03 7F 22 31\r\r"))
    }

    @Test
    fun `no answer from the car`() {
        for (text in listOf("NO DATA", "CAN ERROR", "BUS BUSY", "BUS ERROR", "UNABLE TO CONNECT", "")) {
            assertEquals(text, Reply.NoAnswer, battery("$text\r\r"))
        }
    }

    @Test
    fun `nonsense is not used`() {
        for (text in listOf("?", "7ED 04 62 02", "7ED 04 62 02 8C B4 <RX ERROR", "7ED 04 62 02 8C B4\rBUFFER FULL", "7ED", "7ED 04 6G 02 8C B4", "hello", "7ED 00", "7ED 03 62 02 8C")) {
            assertEquals(text, Reply.Unusable, battery("$text\r\r"))
        }
    }

    @Test
    fun `sleep warnings from the dongle do not spoil an answer`() {
        assertEquals(data(0xB4), battery("ACT ALERT\r7ED 04 62 02 8C B4\r\r"))
    }

    @Test
    fun `an answer that yabrp did not ask for means another device talks to the dongle`() {
        for (text in listOf("7ED 05 62 1E 3B 05 14", "13.1V", "STOPPED", "ELM327 v2.2", "LV RESET", "OK")) {
            assertEquals(text, Reply.NotOurs, battery("$text\r\r"))
        }
    }

    @Test
    fun `a protocol search means the dongle lost its settings`() {
        assertEquals(Reply.NotOurs, battery("SEARCHING...7ED 04 62 02 8C B4\r\r"))
    }

    private val clock = FakeClock()
    private val dongle = FakeDongle(clock).apply { open() }
    private val elm = Elm(dongle, clock)

    @Test
    fun `sets the dongle up like the reader at home and sends the car nothing`() {
        elm.setUp()
        assertEquals(listOf("ATZ", "ATE0", "ATSP6", "ATH1", "ATCRA 7ED", "ATSH 7E5"), dongle.commands)
        assertEquals(13.1, elm.volts()!!, 0.0)
        assertEquals(0, dongle.requests.size)
    }

    @Test
    fun `a dongle that refuses a set-up command never gets a request`() {
        for (command in listOf("ATE0", "ATSP6", "ATH1", "ATCRA 7ED", "ATSH 7E5")) {
            dongle.overrides[command] = "?"
            assertThrows(command, DongleFault::class.java) { elm.setUp() }
            dongle.overrides.clear()
        }
    }

    @Test
    fun `something else than an ELM327 is refused after a second try`() {
        dongle.overrides["ATZ"] = "ERROR"
        assertThrows(DongleFault::class.java) { elm.setUp() }
        assertEquals(listOf("ATZ", "ATZ"), dongle.commands)
    }

    @Test
    fun `a dongle that hangs ends the wait`() {
        dongle.overrides["ATSP6"] = ""
        assertThrows(DongleFault::class.java) { elm.setUp() }
        assertTrue("${clock.now()}", clock.now() < 10_000)
    }

    @Test
    fun `text that was left over does not count as an answer`() {
        elm.setUp()
        dongle.overrides["22028C"] = "7ED 04 62 02 8C B4\r\r>12.9V"
        assertEquals(data(0xB4), elm.request("22028C"))
        dongle.overrides.clear()
        assertEquals(data(0x05, 0x14), elm.request("221E3B"))
    }

    @Test
    fun `a voltage that is not a number is no voltage`() {
        elm.setUp()
        dongle.volts = "?"
        assertEquals(null, elm.volts())
    }
}

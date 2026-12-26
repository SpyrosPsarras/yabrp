package yabrp.android.obd

import java.io.IOException

class FakeClock : Clock {
    private var ms = 0L
    private val events = mutableListOf<Pair<Long, () -> Unit>>()

    override fun now() = ms
    override fun utcMs() = 1_800_000_000_000 + ms
    override fun sleep(ms: Long) {
        val end = this.ms + ms
        while (true) {
            val next = events.filter { it.first <= end }.minByOrNull { it.first } ?: break
            events.remove(next)
            this.ms = maxOf(this.ms, next.first)
            next.second()
        }
        this.ms = end
    }

    fun at(ms: Long, event: () -> Unit) {
        events += ms to event
    }
}

/**
 * Behaves like an ELM327 in the car and counts what reaches the car. It fails the test when the reader sends the car
 * anything but the listed read requests, with the right protocol and address.
 */
class FakeDongle(private val clock: FakeClock) : DongleLink {
    /** The car's answers by identifier. Null is a car that says nothing. */
    var car: (did: String) -> String? = PARKED_ON
    var volts = "13.1V"

    /** What the dongle prints for a command in place of the normal answer. An empty text is a dongle that hangs. */
    val overrides = mutableMapOf<String, String>()
    var onRequest: (String) -> Unit = {}

    var reachable = true
    var isOpen = false
        private set
    var opened = 0
        private set
    val commands = mutableListOf<String>()

    /** Every frame that went to the car, as time and identifier. */
    val requests = mutableListOf<Pair<Long, String>>()

    private val out = StringBuilder()
    private var echo = true
    private var protocol = ""
    private var header = ""
    private var filter = ""
    private var headersOn = false

    /** Text that yabrp did not ask for. */
    fun say(text: String) {
        out.append(text)
    }

    override fun open() {
        if (!reachable) throw IOException("read failed, socket might closed or timeout, read ret: -1")
        isOpen = true
        opened++
    }

    override fun close() {
        isOpen = false
    }

    override fun write(bytes: ByteArray) {
        if (!isOpen) throw IOException("socket closed")
        val text = bytes.decodeToString()
        check(text.endsWith("\r") && text.length > 1) { "A lone return makes an ELM327 repeat its last request" }
        val command = text.dropLast(1)
        commands += command
        if (echo) out.append(command).append('\r')
        val answer = answer(command)
        if (answer != "") out.append(answer).append("\r\r>")
    }

    override fun read(timeoutMs: Long): ByteArray? {
        if (!isOpen) throw IOException("socket closed")
        if (out.isEmpty()) {
            clock.sleep(timeoutMs)
            if (!isOpen) throw IOException("socket closed")
            return null
        }
        clock.sleep(50)
        // Bluetooth cuts the text at any place.
        val part = out.take(7).toString()
        out.delete(0, part.length)
        return part.toByteArray()
    }

    private fun answer(command: String): String {
        val fixed = overrides[command]
        if (command.startsWith("AT")) {
            when {
                fixed != null -> return fixed
                command == "ATZ" -> { echo = true; protocol = ""; header = ""; filter = ""; headersOn = false; return "\r\rELM327 v2.2" }
                command == "ATE0" -> echo = false
                command == "ATSP6" -> protocol = "6"
                command == "ATH1" -> headersOn = true
                command.startsWith("ATCRA") -> filter = command.removePrefix("ATCRA").trim()
                command.startsWith("ATSH") -> header = command.removePrefix("ATSH").trim()
                command == "ATRV" -> return volts
                else -> error("Not a set-up command of design 11.7: $command")
            }
            return "OK"
        }
        check(protocol == "6" && header == "7E5" && filter == "7ED" && headersOn) { "$command went out before the set-up was complete" }
        check(command in ALLOWED) { "$command is not on the list of design 11.6" }
        val did = command.drop(2)
        requests += clock.now() to did
        onRequest(did)
        return fixed ?: car(did) ?: "NO DATA"
    }

    companion object {
        val ALLOWED = listOf("227448", "22028C", "221E3B", "221E3D", "221E0E", "221E0F", "2202BD", "2274CB")

        private val ANSWERS = mapOf(
            "7448" to "7ED 04 62 74 48 01",
            "028C" to "7ED 04 62 02 8C B4",
            "1E3B" to "7ED 05 62 1E 3B 05 14",
            "1E3D" to "7ED 05 62 1E 3D 07 F8",
            "1E0E" to "7ED 05 62 1E 0E 05 40",
            "1E0F" to "7ED 05 62 1E 0F 04 C0",
            "02BD" to "7ED 07 62 02 BD 00 01 86 A0",
            "74CB" to CAPACITY,
        )
        /** 104.71 Ah and 88 cells, in 14 frames. */
        private val CAPACITY get() = isoTp(listOf(0x62, 0x74, 0xCB, 0x28, 0xE7, 0x00, 0x58) + List(88) { 0xE4 })

        val PARKED_ON: (String) -> String? = { ANSWERS.getValue(it) }
        val SILENT: (String) -> String? = { null }
        fun mode(value: Int): (String) -> String? = { if (it == "7448") "7ED 04 62 74 48 %02X".format(value) else PARKED_ON(it) }

        fun isoTp(data: List<Int>): String {
            fun hex(bytes: List<Int>) = bytes.joinToString(" ") { "%02X".format(it) }
            val first = "7ED 1%X %02X ".format(data.size shr 8, data.size and 0xFF) + hex(data.take(6))
            val rest = data.drop(6).chunked(7).mapIndexed { i, part -> "7ED 2%X ".format((i + 1) and 0xF) + hex(part + List(7 - part.size) { 0xAA }) }
            return (listOf(first) + rest).joinToString("\r")
        }
    }
}

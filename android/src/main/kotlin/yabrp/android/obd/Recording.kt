package yabrp.android.obd

import yabrp.shared.api.LiveSample
import java.io.IOException
import java.util.Locale

// shortcut: a recording ends after about 3 hours of driving. Write to a file if a longer one is ever needed.
private const val MAX_LINES = 20_000

/**
 * Writes down what goes to the dongle and what comes back. A line is the time in ms since the first line, then `>` for
 * sent, `<` for received or `!` for a lost link, then the text. Lines with `#` are notes. The set-up and the requests of
 * yabrp have no position, address or vehicle number in their answers, so neither has a recording.
 */
class Recording(private val clock: Clock) {
    private class Line(var ms: Long, val kind: Char, var text: String)

    private val lines = mutableListOf<Line>()

    @Synchronized
    fun text(): String = (listOf("# yabrp dongle recording 1") + lines.map { "${it.ms - lines[0].ms} ${it.kind} ${it.text}".trimEnd() }).joinToString("\n", postfix = "\n")

    @Synchronized
    private fun add(kind: Char, bytes: ByteArray = ByteArray(0)) {
        val text = bytes.decodeToString().filter { it >= ' ' || it == '\r' || it == '\n' }.replace("\r", "\\r").replace("\n", "\\n")
        val last = lines.lastOrNull()
        if (lines.size >= MAX_LINES) return
        // Bluetooth cuts an answer into pieces.
        if (kind == '<' && last?.kind == '<' && '>' !in last.text) {
            last.ms = clock.now()
            last.text += text
        } else {
            lines += Line(clock.now(), kind, text)
        }
    }

    /** Every new connection starts a new recording. */
    fun around(link: DongleLink): DongleLink = object : DongleLink by link {
        override fun open() {
            synchronized(this@Recording) { lines.clear() }
            link.open()
        }

        override fun write(bytes: ByteArray) = watched {
            link.write(bytes)
            add('>', bytes)
        }

        override fun read(timeoutMs: Long) = watched { link.read(timeoutMs)?.also { add('<', it) } }

        private fun <T> watched(action: () -> T): T = try {
            action()
        } catch (e: IOException) {
            add('!')
            throw e
        }
    }
}

/** The text that the owner copies after a test. The notes are on top, so all of it can go into a replay test as it is. */
fun report(state: DongleState, sample: LiveSample?, requests: Int, recording: Recording): String {
    fun line(name: String, value: Double?, unit: String, digits: Int = 1) = "$name: " + (value?.let { "%.${digits}f %s".format(Locale.ROOT, it, unit) } ?: "no value")
    val notes = buildList {
        add("yabrp dongle test")
        if (state is DongleState.Stopped) {
            add(state.reason.text)
            if (state.detail != "") add("Last seen: ${state.detail}")
        }
        add("Requests to the car: $requests")
        if (sample != null) {
            add(line("Battery", sample.soc, "%") + sample.socRaw?.let { " ($it $DASHBOARD_FORMULA)" }.orEmpty())
            add(line("Power", sample.power, "kW"))
            add(line("Voltage", sample.voltage, "V", 2))
            add(line("Current", sample.current, "A", 2))
            add(line("Battery temperature", sample.battTemp, "°C"))
            add(line("Battery health", sample.soh, "%"))
            add(line("Odometer", sample.odometer, "km", 0))
        }
    }
    return notes.joinToString("") { "# $it\n" } + recording.text()
}

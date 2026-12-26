package yabrp.android.obd

import java.io.IOException

/** Plays a recording of [Recording]. It fails when the reader sends something that was not recorded at that place. */
class ReplayDongle(recording: String, private val clock: Clock) : DongleLink {
    private class Line(val ms: Long, val kind: Char, val text: String)

    private val lines = ArrayDeque(
        recording.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map {
            val (ms, kind, text) = Regex("(\\d+) ([<>!]) ?(.*)").matchEntire(it)?.destructured ?: error("Not a line of a recording: $it")
            Line(ms.toLong(), kind.single(), text.replace("\\r", "\r").replace("\\n", "\n"))
        },
    )
    private var last = 0L

    val finished get() = lines.isEmpty()

    override fun open() = Unit
    override fun close() = Unit

    override fun write(bytes: ByteArray) {
        val line = lines.removeFirst()
        if (line.kind == '!') throw IOException("recorded end of the link")
        check(line.kind == '>' && line.text == bytes.decodeToString()) { "Recorded ${line.kind} ${line.text}, now ${bytes.decodeToString()}" }
        last = line.ms
    }

    override fun read(timeoutMs: Long): ByteArray? {
        // The reader empties the line with a timeout of 0 before it writes. What is recorded there came some time before.
        val line = lines.firstOrNull()?.takeIf { it.kind != '>' && (timeoutMs == 0L || it.ms - last <= timeoutMs) }
        if (line == null) {
            clock.sleep(timeoutMs)
            return null
        }
        lines.removeFirst()
        if (timeoutMs > 0) clock.sleep(line.ms - last)
        last = line.ms
        if (line.kind == '!') throw IOException("recorded end of the link")
        return line.text.toByteArray()
    }
}

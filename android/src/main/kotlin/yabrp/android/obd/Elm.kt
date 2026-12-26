package yabrp.android.obd

/** The dongle itself does not answer as an ELM327 does. */
class DongleFault(message: String) : Exception(message)

/** What came back for one request to the car. */
sealed interface Reply {
    /** The bytes after the identifier. */
    data class Data(val bytes: List<Int>) : Reply

    /** The car is awake and says no. */
    data class Refused(val code: Int) : Reply

    /** Something came, but not a whole answer. */
    data object Unusable : Reply
    data object NoAnswer : Reply

    /** An answer to a question that yabrp did not ask. Another device uses the dongle, or the dongle lost its settings. */
    data object NotOurs : Reply
}

private const val PENDING = 0x78
private val NO_ANSWER = setOf("NODATA", "CANERROR", "BUSBUSY", "BUSERROR", "FBERROR", "UNABLETOCONNECT")
private val SLEEP_WARNING = Regex("!?(ACT|LP)ALERT")
private val NOT_OURS = Regex("SEARCHING.*|STOPPED|ELM327.*|LVRESET|OK|[0-9]+(\\.[0-9]+)?V")
private val FRAME = Regex("7ED([0-9A-F]{2})+")

/** Without spaces, the echo of the command and warnings that the dongle wants to sleep. */
private fun lines(command: String, text: String) = text.uppercase().split('\r', '\n')
    .map { line -> line.filter { it > ' ' } }
    .filter { it != "" && it != command.filter { c -> c > ' ' } && !it.matches(SLEEP_WARNING) }

/** Reads an answer that has the sender in front of every frame (ATH1). [command] is `22` and the identifier. */
fun parseReply(command: String, text: String): Reply {
    val lines = lines(command, text)
    if (lines.any { it.matches(NOT_OURS) }) return Reply.NotOurs
    if (lines.any { it in NO_ANSWER }) return Reply.NoAnswer
    if (!lines.all { it.matches(FRAME) }) return Reply.Unusable
    val frames = lines.map { it.drop(3).chunked(2) { byte -> byte.toString().toInt(16) } }
        .filterNot { it.size >= 4 && it[1] == 0x7F && it[3] == PENDING }
    if (frames.isEmpty()) return Reply.NoAnswer
    val answer = join(frames) ?: return Reply.Unusable
    if (answer.size == 3 && answer[0] == 0x7F) return Reply.Refused(answer[2])
    if (answer.size < 4) return Reply.Unusable
    val asked = command.chunked(2) { it.toString().toInt(16) }
    return if (answer.take(3) == listOf(asked[0] + 0x40) + asked.drop(1)) Reply.Data(answer.drop(3)) else Reply.NotOurs
}

/** Joins the frames of one message (ISO 15765-2). Null when a part is missing. */
private fun join(frames: List<List<Int>>): List<Int>? {
    val first = frames[0]
    val (size, bytes) = when (first[0] shr 4) {
        0 -> first[0] to if (frames.size == 1) first.drop(1) else return null
        1 -> {
            if (first.size < 2) return null
            val rest = frames.drop(1)
            if (rest.withIndex().any { (i, frame) -> frame[0] != 0x20 + (i + 1) % 16 }) return null
            ((first[0] and 0xF) shl 8) + first[1] to first.drop(2) + rest.flatMap { it.drop(1) }
        }
        else -> return null
    }
    return bytes.take(size).takeIf { it.size == size }
}

/** Talks to an ELM327. Commands that start with AT end at the dongle. Only [request] reaches the car. */
class Elm(private val link: DongleLink, private val clock: Clock) {
    /**
     * The same set-up that an ESP32 uses on this car. The fixed protocol matters most: with an automatic one, the
     * dongle sends search frames to the car. So a request is only safe when every step here got its OK.
     */
    fun setUp() {
        if (!isElm(send("ATZ")) && !isElm(send("ATZ"))) throw DongleFault("ATZ: not an ELM327")
        for (command in listOf("ATE0", "ATSP6", "ATH1", "ATCRA 7ED", "ATSH 7E5")) {
            if (lines(command, send(command)) != listOf("OK")) throw DongleFault("$command: no OK")
        }
    }

    private fun isElm(text: String) = "ELM327" in text

    /** The car's 12 V, which the dongle measures at its own plug. */
    fun volts(): Double? = lines("ATRV", send("ATRV")).singleOrNull()?.removeSuffix("V")?.toDoubleOrNull()

    /** A car that asks for time gets 5 seconds from the dongle, so this waits longer. */
    fun request(command: String): Reply = parseReply(command, send(command, timeoutMs = 7_000))

    /** Everything up to the prompt. A character sent before the prompt would cut off the dongle's work. */
    private fun send(command: String, timeoutMs: Long = 3_000): String {
        drain()
        link.write("$command\r".toByteArray())
        val end = clock.now() + timeoutMs
        val text = StringBuilder()
        while (true) {
            val left = end - clock.now()
            val part = (if (left > 0) link.read(left) else null) ?: throw DongleFault("$command: no answer from the dongle")
            text.append(part.decodeToString())
            val prompt = text.indexOf(">")
            if (prompt >= 0) return text.substring(0, prompt)
        }
    }

    private fun drain() {
        repeat(100) { link.read(0) ?: return }
    }
}

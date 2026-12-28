package yabrp.server

import yabrp.server.chargers.setting
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/** Without letters and digits that look alike. 12 of them are 59 bits. */
private const val LETTERS = "abcdefghjkmnpqrstuvwxyz23456789"
private const val SHORTEST_OWN = 12

/**
 * The one code of this server, for the phone, the car and the browser. It is in the file `access-code` in the data folder, or in
 * YABRP_TOKEN. The file is read for each request, so a new code works at once.
 */
class AccessCode private constructor(private val own: String?, private val file: Path) {
    /** Nobody has seen the code yet. */
    val isNew = own == null && !file.exists()

    fun current(): String = own ?: file.takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null } ?: replace()

    fun replace(): String {
        check(own == null) { "The code comes from YABRP_TOKEN. Change it there and start the server again" }
        val random = SecureRandom()
        val code = List(3) { List(4) { LETTERS[random.nextInt(LETTERS.length)] }.joinToString("") }.joinToString("-")
        file.parent.createDirectories()
        val part = file.resolveSibling("${file.fileName}.part").apply { deleteIfExists() }
        Files.createFile(part, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        part.writeText("$code\n")
        Files.move(part, file, REPLACE_EXISTING, ATOMIC_MOVE)
        return code
    }

    /** A made code also fits with capitals and without its lines, because people type it on a phone. */
    fun matches(given: String): Boolean {
        if (own == null && !file.exists()) return false
        fun plain(text: String) = if (own != null) text else text.lowercase().filter { it.isLetterOrDigit() }
        return MessageDigest.isEqual(plain(current()).toByteArray(), plain(given).toByteArray())
    }

    companion object {
        /** A second code that may only send live data, for tools of others. It does not exist until somebody asks for it. */
        fun toSend(dataDir: Path) = AccessCode(null, dataDir.resolve("send-token"))

        /** Null for the test sources without YABRP_TOKEN. Then only this machine may connect. */
        fun of(env: Map<String, String>, dataDir: Path): AccessCode? {
            val own = env.setting("YABRP_TOKEN")
            if (own == null && env.setting("YABRP_SOURCES") != null) return null
            check(own == null || own.length >= SHORTEST_OWN) { "YABRP_TOKEN must have at least $SHORTEST_OWN characters. Without it, yabrp makes a code" }
            return AccessCode(own, dataDir.resolve("access-code"))
        }
    }
}

/** An address may send [MOST] different wrong codes in [WINDOW]. After that it only hears that it was too many. The right code still works. */
class Guesses(private val time: TimeSource.WithComparableMarks = TimeSource.Monotonic) {
    private class Tries(val since: ComparableTimeMark, val codes: MutableSet<Int> = mutableSetOf())

    private val tries = object : LinkedHashMap<String, Tries>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Tries>) = size > MOST_ADDRESSES
    }

    @Synchronized
    fun tooMany(address: String): Boolean {
        if ((tries[address] ?: return false).since.elapsedNow() >= WINDOW) tries -= address
        return (tries[address]?.codes?.size ?: 0) >= MOST
    }

    /** The same code again is no guess. It is a phone that still has the old code. */
    @Synchronized
    fun wrong(address: String, code: String) {
        val now = tries.getOrPut(address) { Tries(time.markNow()) }
        if (now.codes.size < MOST) now.codes += code.hashCode()
    }

    companion object {
        const val MOST = 10
        val WINDOW = 10.minutes
        private const val MOST_ADDRESSES = 10_000
    }
}

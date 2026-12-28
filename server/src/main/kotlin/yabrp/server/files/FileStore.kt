package yabrp.server.files

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import yabrp.server.chargers.reason
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeBytes

/**
 * Data that comes as one gzipped file for each country: chargers, tunnels, which plugs are free. A new kind is one of these, with a
 * [FileKeeper] that makes the files on the data server and one that loads them on a yabrp server.
 */
class FileKind(
    /** Its part of the address: `/v1/chargers/NO.json.gz`. */
    val name: String,
    val maxBytes: Int,
    /** False for what is old after minutes. Then the files are only in memory. */
    val onDisk: Boolean = true,
    /** Reads a file the way a yabrp server does and says what is in it. Throws when anything in it cannot be right. */
    val about: (bytes: ByteArray, country: String) -> About,
)

/** The licence travels inside of each file. This is the same for the list. [count] is the number of chargers, tunnels and so on. */
class About(val source: String, val licence: String, val licenceUrl: String, val credit: String, val changes: String, val count: Int)

/** What a data server has: `/v1/files.json`. */
@Serializable
data class FileList(val format: Int, val files: List<FileEntry>)

@Serializable
data class FileEntry(
    val kind: String,
    val country: String,
    val source: String,
    val licence: String,
    val licenceUrl: String,
    val credit: String,
    val changes: String,
    /** How old the data is, ISO 8601. Not in the file itself, so that unchanged data is an unchanged file. */
    val asOf: String,
    val count: Int,
    val size: Int,
    val sha256: String,
)

const val LIST_FORMAT = 1

fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** [checked] is when its source was last asked. */
class StoredFile(val entry: FileEntry, val bytes: ByteArray, val checked: Instant) {
    val etag get() = "\"${entry.sha256}\""
}

/**
 * The last good file of each kind and country, on disk in `<dir>/<kind>/NO.json.gz` and in memory. The time of a file is when its source
 * was last asked. After a restart that is also the age that others see, until the next time.
 */
class FileStore(private val dir: Path, val kinds: List<FileKind>, /** Null for every country. */ countries: Set<String>? = null) {
    private val log = LoggerFactory.getLogger("yabrp.files")

    /** Replaced as a whole, so a request sees one state. */
    @Volatile
    private var files: Map<Pair<String, String>, StoredFile> = kinds.filter { it.onDisk && dir.resolve(it.name).exists() }.flatMap { kind ->
        dir.resolve(kind.name).listDirectoryEntries("??.json.gz").filter { countries == null || it.name.take(2) in countries }.mapNotNull { load(kind, it) }
    }.associateBy { it.entry.kind to it.entry.country }

    val all get() = files.values.sortedWith(compareBy({ it.entry.kind }, { it.entry.country }))

    fun list() = Json.encodeToString(FileList(LIST_FORMAT, all.map { it.entry })).toByteArray()

    fun find(kind: String, country: String): StoredFile? = files[kind to country]

    private fun load(kind: FileKind, file: Path): StoredFile? = try {
        read(kind, file.name.take(2), file.readBytes(), file.getLastModifiedTime().toInstant(), file.getLastModifiedTime().toInstant())
    } catch (e: Exception) {
        log.warn("The stored file ${kind.name}/${file.name} cannot be used. ${reason(e, emptyMap())}")
        null
    }

    private fun read(kind: FileKind, country: String, bytes: ByteArray, checked: Instant, asOf: Instant): StoredFile {
        check(bytes.size <= kind.maxBytes) { "The file ${kind.name} of $country is too large" }
        val about = kind.about(bytes, country)
        return StoredFile(
            FileEntry(kind.name, country, about.source, about.licence, about.licenceUrl, about.credit, about.changes, asOf.toString(), about.count, bytes.size, sha256(bytes)),
            bytes, checked,
        )
    }

    /** Replaces the file of [country], or throws and changes nothing. */
    fun publish(kind: FileKind, country: String, bytes: ByteArray, now: Instant = Instant.now(), asOf: Instant = now): StoredFile {
        val new = read(kind, country, bytes, now, asOf)
        val old = find(kind.name, country)?.entry
        // A source that answers with a part looks fine otherwise. Delete the file to accept the change.
        check(old == null || old.source != new.entry.source || new.entry.count * 2 >= old.count) {
            "The source has only ${new.entry.count} ${kind.name} for $country, it had ${old?.count}"
        }
        if (kind.onDisk) {
            val folder = dir.resolve(kind.name).createDirectories()
            // Moved into place, so that a stopped import leaves no half file.
            folder.resolve("$country.tmp").apply {
                writeBytes(bytes)
                setLastModifiedTime(FileTime.from(now))
            }.moveTo(folder.resolve("$country.json.gz"), overwrite = true)
        }
        synchronized(this) { files = files + ((kind.name to country) to new) }
        return new
    }
}

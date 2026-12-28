package yabrp.server.osm

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.chargers.SHARED_DATA_SERVER
import yabrp.server.chargers.fileJson
import yabrp.server.chargers.reason
import yabrp.server.chargers.setting
import yabrp.server.chargers.sha256
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeBytes
import kotlin.time.Duration.Companion.minutes

/** Raise it when an old yabrp server can no longer read the files, and serve the new ones under /v2 next to /v1. */
const val OSM_FORMAT = 1
const val OSM_LICENCE = "ODbL 1.0"
const val OSM_LICENCE_URL = "https://opendatacommons.org/licenses/odbl/1-0/"

private const val MAX_LIST_BYTES = 1_000_000
private const val MAX_FILE_BYTES = 8_000_000
private const val MAX_UNPACKED_BYTES = 32_000_000

/** This data changes slowly, and a country costs the free servers a lot. */
private val EVERY = Duration.ofDays(30)

/** What a data server has of one kind, for example `/v1/structures.json`. */
@Serializable
data class OsmList(val format: Int, val licence: String, val licenceUrl: String, val credit: String, val countries: List<OsmEntry>) {
    constructor(countries: List<OsmEntry>) : this(OSM_FORMAT, OSM_LICENCE, OSM_LICENCE_URL, OSM_CREDIT, countries)
}

/** [imported] is when OpenStreetMap was last asked, ISO 8601. */
@Serializable
data class OsmEntry(val country: String, val imported: String, val count: Int, val size: Int, val sha256: String)

internal fun gzip(text: String): ByteArray = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(text.toByteArray()) } }.toByteArray()

/** Unpacks a file from the internet. [what] is for the message. */
internal fun gunzip(gzip: ByteArray, what: String): String = try {
    check(gzip.size <= MAX_FILE_BYTES) { "The $what are too large" }
    val text = GZIPInputStream(gzip.inputStream()).use { it.readNBytes(MAX_UNPACKED_BYTES + 1) }
    check(text.size <= MAX_UNPACKED_BYTES) { "The $what are too large" }
    text.decodeToString()
} catch (e: IOException) {
    throw IllegalStateException("The $what have an unexpected format", e)
}

/** The data server to ask. Null when there is none, or when YABRP_CHARGER_SOURCE says otherwise. */
fun sharedServer(env: Map<String, String>): String? = (env.setting("YABRP_DATA_URL") ?: SHARED_DATA_SERVER).takeIf { env.setting("YABRP_CHARGER_SOURCE") in listOf(null, "shared") }

/** The files of one kind from a yabrp data server, for example `structures`. It sees only the country. */
class SharedFiles(private val client: HttpClient, address: String, private val kind: String) {
    private val url = address.trimEnd('/')

    /** Gives back the [known] file when the server has the same one. */
    suspend fun file(country: String, known: ByteArray?): ByteArray {
        val list = fileJson.decodeFromString<OsmList>(get("$kind.json", MAX_LIST_BYTES).decodeToString())
        val entry = checkNotNull(list.countries.find { it.country == country }) { "$url has no $kind for $country" }
        if (known != null && sha256(known) == entry.sha256) return known
        check(entry.size <= MAX_FILE_BYTES) { "The $kind of $country are too large" }
        val bytes = get("$kind/$country.json.gz", entry.size)
        check(sha256(bytes) == entry.sha256) { "The file with the $kind of $country has a wrong checksum" }
        return bytes
    }

    /** Reads at most one byte more than [limit], so a wrong server cannot fill the memory. */
    private suspend fun get(path: String, limit: Int): ByteArray = client.prepareGet("$url/v1/$path").execute { reply ->
        check(reply.status.isSuccess()) { "$url answered with HTTP status ${reply.status.value}" }
        reply.bodyAsChannel().readBuffer(limit + 1L).readByteArray()
    }
}

/**
 * Data of OpenStreetMap, one file for each country in [dir], for a yabrp server and for the data server. The time of a file is when
 * its source was last asked. [what] is for the log. [read] checks a file and throws when anything in it cannot be right. [fetch] gives
 * the file of a country, or throws.
 */
open class OsmFiles<T>(
    private val dir: Path,
    private val what: String,
    private val read: (ByteArray, String) -> List<T>,
    private val tryAgain: Duration = Duration.ofHours(2),
    private val fetch: suspend OsmFiles<T>.(country: String) -> ByteArray,
) {
    protected class Country<T>(val bytes: ByteArray, val things: List<T>, val asked: Instant)

    private val log = LoggerFactory.getLogger("yabrp.osm")
    private val failed = HashMap<String, Instant>()

    /** The times of stored files that cannot be read, so that the log has each only once. */
    private val broken = HashMap<String, Instant>()

    @Volatile
    protected var countries: Map<String, Country<T>> = emptyMap()
        private set

    init {
        look()
    }

    /** For the data server. */
    val list get() = OsmList(countries.toSortedMap().map { (country, it) -> OsmEntry(country, it.asked.toString(), it.things.size, it.bytes.size, sha256(it.bytes)) })

    fun bytes(country: String): ByteArray? = countries[country]?.bytes

    /** Takes the files that are new in the folder, because a command of the user can have put them there. */
    fun look() {
        if (!dir.toFile().isDirectory) return
        for (file in dir.listDirectoryEntries("??.json.gz")) {
            val country = file.name.take(2)
            val time = file.getLastModifiedTime().toInstant()
            if (broken[country] == time) continue
            try {
                if (time > (countries[country]?.asked ?: Instant.MIN)) countries = countries + (country to file.readBytes().let { Country(it, read(it, country), time) })
            } catch (e: Exception) {
                broken[country] = time
                log.warn("$country: the stored $what cannot be used. ${reason(e, emptyMap())}")
            }
        }
    }

    /** Those of [wanted] that are not here or a month old. */
    fun due(wanted: Set<String>, now: Instant = Instant.now()) = wanted.filter { country ->
        (countries[country]?.asked ?: Instant.MIN) < now - EVERY && (failed[country] ?: Instant.MIN) < now - tryAgain
    }.toSet()

    /** Replaces the file of [country], or throws and changes nothing. */
    suspend fun load(country: String) = withContext(Dispatchers.IO) {
        val bytes = fetch(country)
        val things = read(bytes, country)
        val old = countries[country]
        // A source that answers with a part looks fine otherwise. Delete the file to accept the change.
        check(old == null || things.size * 2 >= old.things.size) { "The source has only ${things.size} $what for $country, it had ${old?.things?.size}" }
        dir.createDirectories()
        // Moved into place, so that a stopped server leaves no half file.
        val part = dir.resolve("$country.tmp").apply {
            writeBytes(bytes)
            setLastModifiedTime(FileTime.from(Instant.now()))
        }
        // As the disk has it, so that [look] does not take it for a newer one.
        val new = Country(bytes, things, part.getLastModifiedTime().toInstant())
        part.moveTo(dir.resolve("$country.json.gz"), overwrite = true)
        countries = countries + (country to new)
    }

    /** Loads the countries that [wanted] names, one after the other, until it is cancelled. */
    suspend fun keepFresh(wanted: suspend () -> Set<String>) {
        while (true) {
            withContext(Dispatchers.IO) { look() }
            for (country in due(wanted())) {
                try {
                    val began = Instant.now()
                    load(country)
                    log.info("$country: ${countries.getValue(country).things.size} $what, ${bytes(country)?.size} bytes, in ${Duration.between(began, Instant.now()).seconds} s")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) { // Also when a country does not fit in memory. The old file stays.
                    failed[country] = Instant.now()
                    log.warn("$country: no new $what. ${reason(e, emptyMap())}")
                }
            }
            delay(1.minutes)
        }
    }
}

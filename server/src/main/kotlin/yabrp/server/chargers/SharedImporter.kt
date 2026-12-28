package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import yabrp.server.planner.Charger
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

private const val MAX_LIST_BYTES = 1_000_000

/** A yabrp data server: the shared one or your own. It asks for whole countries, so the server never learns a position. */
class SharedImporter(private val client: HttpClient, address: String, private val cacheDir: Path) : ChargerImporter {
    private val url = address.trimEnd('/')
    override var asOf: Instant? = null
        private set

    override suspend fun chargers(country: String): List<Charger> = withContext(Dispatchers.IO) {
        val list = fileJson.decodeFromString<CountryList>(get("countries.json", MAX_LIST_BYTES).decodeToString())
        check(list.format == FILE_FORMAT) { "$url has format ${list.format}, this version reads $FILE_FORMAT" }
        val entry = checkNotNull(list.countries.find { it.country == country }) {
            "$url has no chargers for $country. It has ${list.countries.joinToString { it.country }}"
        }
        val time = runCatching { Instant.parse(entry.imported) }.getOrNull()
        // An hour, because the clocks of two servers differ.
        check(time != null && time < Instant.now() + Duration.ofHours(1)) { "$url names an impossible time for $country" }
        check(entry.size <= MAX_FILE_BYTES) { "The file for $country is too large" }

        val cache = cacheDir.resolve("shared-$country.json.gz")
        val known = if (cache.exists()) cache.readBytes().takeIf { sha256(it) == entry.sha256 } else null
        val bytes = known ?: get("chargers/$country.json.gz", entry.size)
        check(bytes.size == entry.size) { "The file for $country does not have the size that the list names" }
        check(sha256(bytes) == entry.sha256) { "The file for $country has a wrong checksum" }
        val file = readCountryFile(bytes, country)
        check(file.chargers.size == entry.stations) { "The file for $country does not have the ${entry.stations} stations that the list names" }
        val chargers = file.toChargers()
        if (known == null) {
            cacheDir.createDirectories()
            // Moved into place, so that a stopped import leaves no half file.
            cacheDir.resolve("shared-$country.tmp").apply { writeBytes(bytes) }.moveTo(cache, overwrite = true)
        }
        asOf = time
        chargers
    }

    /** Reads at most one byte more than [limit], so a wrong server cannot fill the memory. */
    private suspend fun get(path: String, limit: Int): ByteArray = try {
        client.prepareGet("$url/v1/$path").execute { reply ->
            check(reply.status.isSuccess()) { "$url answered with HTTP status ${reply.status.value}" }
            reply.bodyAsChannel().readBuffer(limit + 1L).readByteArray()
        }
    } catch (e: IOException) {
        throw IllegalStateException("$url did not answer, or stopped halfway", e)
    }
}

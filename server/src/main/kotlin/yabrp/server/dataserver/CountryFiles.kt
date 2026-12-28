package yabrp.server.dataserver

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import yabrp.server.chargers.Access
import yabrp.server.chargers.CountryEntry
import yabrp.server.chargers.CountryList
import yabrp.server.chargers.FILE_FORMAT
import yabrp.server.chargers.MAX_FILE_BYTES
import yabrp.server.chargers.Source
import yabrp.server.chargers.bestSource
import yabrp.server.chargers.open
import yabrp.server.chargers.readCountryFile
import yabrp.server.chargers.reason
import yabrp.server.chargers.sha256
import yabrp.server.chargers.writeCountryFile
import yabrp.server.planner.Charger
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.moveTo
import kotlin.io.path.readBytes
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeBytes

private val log = LoggerFactory.getLogger("yabrp.dataserver")
private val importEvery = Duration.ofDays(1)

class Published(val bytes: ByteArray) {
    val etag = "\"${sha256(bytes)}\""
}

/**
 * The last good file of each country, on disk and in memory. The time of a file is the time of its last good import. After a restart that
 * is also the age that others see, until the next import.
 */
class CountryFiles(private val dir: Path, val countries: List<String>) {
    private class Country(val entry: CountryEntry, val file: Published, val checked: Instant)
    private class Served(val countries: Map<String, Country>) {
        val list = Published(Json.encodeToString(CountryList(FILE_FORMAT, countries.values.map { it.entry })).toByteArray())
    }

    /** Replaced as a whole, so a request sees one state. */
    @Volatile
    private var served = Served(countries.mapNotNull { country -> load(country)?.let { "$country.json.gz" to it } }.toMap())

    val entries get() = served.countries.values.map { it.entry }
    val list get() = served.list

    fun checked(country: String): Instant? = served.countries["$country.json.gz"]?.checked

    fun file(name: String): Published? = served.countries[name]?.file

    private fun path(country: String) = dir.resolve("$country.json.gz")

    private fun load(country: String): Country? {
        if (!path(country).exists()) return null
        return try {
            country(country, path(country).readBytes(), path(country).getLastModifiedTime().toInstant())
        } catch (e: Exception) {
            log.warn("$country: the stored file cannot be used. ${reason(e, emptyMap())}")
            null
        }
    }

    /** Reads the file the way a yabrp server does, so nothing goes out that they would refuse. */
    private fun country(country: String, bytes: ByteArray, checked: Instant, asOf: Instant = checked): Country {
        check(bytes.size <= MAX_FILE_BYTES) { "The file for $country is too large" }
        val file = readCountryFile(bytes, country)
        val entry = CountryEntry(
            country, file.source, file.licence, file.licenceUrl, file.credit, file.changes,
            asOf.toString(), file.chargers.size, bytes.size, sha256(bytes),
        )
        return Country(entry, Published(bytes), checked)
    }

    /** Replaces the file of [country], or throws and changes nothing. [asOf] is how old the data is. */
    fun publish(country: String, source: Source, chargers: List<Charger>, now: Instant, asOf: Instant = now): CountryEntry {
        val new = country(country, writeCountryFile(country, source, chargers), now, asOf)
        val old = served.countries["$country.json.gz"]?.entry
        // A source that answers with a part of its stations looks fine otherwise. Delete the file to accept the change.
        check(old == null || old.source != source.name || new.entry.stations * 2 >= old.stations) {
            "The source has only ${new.entry.stations} stations for $country, it had ${old?.stations}"
        }
        dir.createDirectories()
        // Moved into place, so that a stopped import leaves no half file.
        dir.resolve("$country.tmp").apply {
            writeBytes(new.file.bytes)
            setLastModifiedTime(FileTime.from(now))
        }.moveTo(path(country), overwrite = true)
        served = Served((served.countries + ("$country.json.gz" to new)).toSortedMap())
        return new.entry
    }
}

class Imports(private val files: CountryFiles, private val env: Map<String, String>, private val client: HttpClient, private val dataDir: Path) {
    val failures = AtomicLong()

    /** Imports the countries that are a day old. A country that fails stays due, so the next call tries it again. */
    suspend fun importDue(now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)) {
        for (country in files.countries) {
            val source = bestSource(country, env)
            val old = files.entries.find { it.country == country }
            if (old != null && old.source == source.name && files.checked(country)!! > now - importEvery) continue
            try {
                val importer = source.open(Access(client, env, dataDir, forSharing = true))
                val chargers = importer.chargers(country)
                val entry = files.publish(country, source, chargers, now, importer.asOf ?: now)
                log.info("$country: ${entry.stations} stations from ${source.name}, ${entry.size} bytes")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // Also when a country does not fit in memory. The others go on.
                failures.incrementAndGet()
                log.warn("$country: import failed, the last good file stays. ${reason(e, env)}")
            }
        }
    }
}

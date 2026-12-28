package yabrp.server.structures

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import yabrp.server.chargers.Borders
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.chargers.reason
import yabrp.server.chargers.sha256
import yabrp.shared.geo.LatLon
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeBytes
import kotlin.time.Duration.Companion.minutes

/** Tunnels and bridges change slowly, and a country costs the free Overpass server some minutes. */
private val EVERY = Duration.ofDays(30)
private val TRY_AGAIN = Duration.ofHours(2)

/**
 * The tunnels and long bridges of the main roads, one file for each country in [dir]. The time of a file is when its source was last
 * asked. [fetch] gives the file of a country, or throws.
 */
class RoadStructures(private val dir: Path, private val fetch: suspend RoadStructures.(country: String) -> ByteArray) {
    private class Country(val bytes: ByteArray, val structures: List<Packed>, val asked: Instant)

    /** [missing] are countries on the road without data yet. Nobody knows about tunnels there. */
    class Found(val stretches: List<Stretch>, val missing: Set<String>)

    private val log = LoggerFactory.getLogger("yabrp.structures")
    private val failed = HashMap<String, Instant>()

    @Volatile
    private var countries: Map<String, Country> = if (dir.toFile().isDirectory) dir.listDirectoryEntries("??.json.gz").mapNotNull(::stored).toMap() else emptyMap()

    /** What a plan must show when it used this. */
    val credit = "Tunnels and bridges: $OSM_CREDIT"

    /** For the data server. */
    val list get() = StructureList(countries.toSortedMap().map { (country, it) -> StructureEntry(country, it.asked.toString(), it.structures.size, it.bytes.size, sha256(it.bytes)) })

    fun bytes(country: String): ByteArray? = countries[country]?.bytes

    private fun stored(file: Path): Pair<String, Country>? {
        val country = file.name.take(2)
        return try {
            country to file.readBytes().let { Country(it, packedStructures(it, country), file.getLastModifiedTime().toInstant()) }
        } catch (e: Exception) {
            log.warn("$country: the stored tunnels cannot be used. ${reason(e, emptyMap())}")
            null
        }
    }

    /** Where the road runs in a tunnel or on a long bridge. The parameters are those of [through]. Never waits for a network. */
    suspend fun along(line: List<LatLon>, withinM: Double = 8.0, along: List<Double>? = null): Found = withContext(Dispatchers.Default) {
        val on = Borders.along(line)
        val known = countries
        // All that are here, because a bridge between two countries is in the file of one.
        Found(line.through(known.values.flatMap { it.structures }, withinM, along), on - known.keys)
    }

    /** Those of [wanted] that are not here or a month old. */
    fun due(wanted: Set<String>, now: Instant = Instant.now()) = wanted.filter { country ->
        (countries[country]?.asked ?: Instant.MIN) < now - EVERY && (failed[country] ?: Instant.MIN) < now - TRY_AGAIN
    }.toSet()

    /** Replaces the file of [country], or throws and changes nothing. */
    suspend fun load(country: String) = withContext(Dispatchers.IO) {
        val bytes = fetch(country)
        val new = Country(bytes, packedStructures(bytes, country), Instant.now())
        val old = countries[country]
        // A source that answers with a part looks fine otherwise. Delete the file to accept the change.
        check(old == null || new.structures.size * 2 >= old.structures.size) { "The source has only ${new.structures.size} tunnels and bridges for $country, it had ${old?.structures?.size}" }
        dir.createDirectories()
        // Moved into place, so that a stopped server leaves no half file.
        dir.resolve("$country.tmp").apply {
            writeBytes(bytes)
            setLastModifiedTime(FileTime.from(new.asked))
        }.moveTo(dir.resolve("$country.json.gz"), overwrite = true)
        countries = countries + (country to new)
    }

    /** Loads the countries that [wanted] names, one after the other, until it is cancelled. */
    suspend fun keepFresh(wanted: suspend () -> Set<String>) {
        while (true) {
            for (country in due(wanted())) {
                try {
                    val began = Instant.now()
                    load(country)
                    log.info("$country: ${countries.getValue(country).structures.size} tunnels and bridges, ${bytes(country)?.size} bytes, in ${Duration.between(began, Instant.now()).seconds} s")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) { // Also when a country does not fit in memory. The old file stays.
                    failed[country] = Instant.now()
                    log.warn("$country: no new tunnels and bridges. ${reason(e, emptyMap())}")
                }
            }
            delay(1.minutes)
        }
    }
}

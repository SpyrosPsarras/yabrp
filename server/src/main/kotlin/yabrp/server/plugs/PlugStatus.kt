package yabrp.server.plugs

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import yabrp.server.chargers.fileJson
import yabrp.server.chargers.sources
import yabrp.server.files.About
import yabrp.server.files.FileKind
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

enum class PlugState { FREE, BUSY, BROKEN }

/** The words of OCPI, which NOBIL uses too. Null when nobody knows. */
fun plugState(word: String?): PlugState? = when (word?.uppercase()) {
    "AVAILABLE" -> PlugState.FREE
    "CHARGING", "BLOCKED", "RESERVED" -> PlugState.BUSY
    "OUTOFORDER", "INOPERATIVE" -> PlugState.BROKEN
    else -> null
}

private val LONGEST_CHARGE = Duration.ofHours(24)
private val LONGEST_FREE = Duration.ofDays(30)

/** [since] is when the plug changed, and not when somebody looked. "Free since yesterday" is news as long as the feed is new. */
data class PlugStatus(val state: PlugState, val since: Instant) {
    /** Null when it cannot be true. Then the plug has stopped talking to its operator. */
    fun believable(now: Instant): PlugState? = when (state) {
        PlugState.BUSY -> state.takeIf { Duration.between(since, now) <= LONGEST_CHARGE }
        PlugState.FREE -> state.takeIf { Duration.between(since, now) <= LONGEST_FREE }
        PlugState.BROKEN -> state
    }
}

/**
 * What a source knew [at] a time, for a whole country. The key is the ID of a plug. With [byStation] it is the ID of a charger, because
 * the source does not say which of its plugs is meant.
 */
data class Snapshot(
    val at: Instant,
    val plugs: Map<String, List<PlugStatus>>,
    val byStation: Boolean = false,
    /** The stations that are not as new as [at]. */
    val stationTimes: Map<String, Instant> = emptyMap(),
) {
    fun stationAt(id: String) = stationTimes[id] ?: at
}

/** "DE*ABC*E1*2" and "DEABCE12" are the same plug. */
fun plugId(text: String?): String? = text?.uppercase()?.filter { it in 'A'..'Z' || it in '0'..'9' }?.takeIf { it.length in 3..60 }

private const val MAX_FILE_BYTES = 4_000_000
private const val MAX_UNPACKED_BYTES = 24_000_000
private const val FORMAT = 1
private const val CHANGES = "yabrp kept only fast plugs, and whether they are free, in use or broken."

/** All plugs of one country, as `/v1/plugs/NL.json.gz`. Each text is the ID and since when, in minutes since 1970: `NLABCE11 29448000`. */
@Serializable
private class PlugFile(
    val format: Int, val country: String, val source: String, val licence: String, val licenceUrl: String, val credit: String, val changes: String,
    val at: String, val byStation: Boolean, val free: List<String>, val busy: List<String>, val broken: List<String>,
    /** The stations whose news are older than [at], in seconds since 1970. */
    val older: Map<String, Long> = emptyMap(),
)

/** Keeps only the plugs that the charger file [has]. */
fun writePlugs(country: String, source: String, snapshot: Snapshot, has: Set<String>): ByteArray {
    val about = sources.single { it.name == source }
    fun texts(state: PlugState) = snapshot.plugs.filterKeys { it in has }.flatMap { (id, plugs) -> plugs.filter { it.state == state }.map { "$id ${it.since.epochSecond / 60}" } }.sorted()
    val file = PlugFile(
        FORMAT, country, source, about.licence, about.licenceUrl, about.credit, CHANGES, snapshot.at.toString(), snapshot.byStation,
        texts(PlugState.FREE), texts(PlugState.BUSY), texts(PlugState.BROKEN),
        snapshot.stationTimes.filter { (id, time) -> id in has && id in snapshot.plugs && time < snapshot.at }.mapValues { it.value.epochSecond }.toSortedMap(),
    )
    return ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(fileJson.encodeToString(file).toByteArray()) } }.toByteArray()
}

private fun read(gzip: ByteArray, country: String): PlugFile {
    val file = try {
        val text = GZIPInputStream(gzip.inputStream()).use { it.readNBytes(MAX_UNPACKED_BYTES + 1) }
        check(text.size <= MAX_UNPACKED_BYTES) { "The plugs of $country are too large" }
        fileJson.decodeFromString<PlugFile>(text.decodeToString())
    } catch (e: IOException) {
        throw IllegalStateException("The plugs of $country have an unexpected format", e)
    } catch (e: SerializationException) {
        throw IllegalStateException("The plugs of $country have an unexpected format", e)
    }
    check(file.format == FORMAT && file.country == country) { "The file with the plugs of $country is of another country or version" }
    return file
}

/** Reads a file from the internet. Throws when it cannot be right. */
fun readPlugs(gzip: ByteArray, country: String): Snapshot {
    val file = read(gzip, country)
    fun plugs(texts: List<String>, state: PlugState) = texts.map { text ->
        val minutes = checkNotNull(text.substringAfter(' ').toLongOrNull()) { "The file with the plugs of $country has an impossible one" }
        text.substringBefore(' ') to PlugStatus(state, Instant.ofEpochSecond(minutes * 60))
    }
    val all = plugs(file.free, PlugState.FREE) + plugs(file.busy, PlugState.BUSY) + plugs(file.broken, PlugState.BROKEN)
    return Snapshot(Instant.parse(file.at), all.groupBy({ it.first }, { it.second }), file.byStation, file.older.mapValues { Instant.ofEpochSecond(it.value) })
}

/** Which plugs are free, as a kind of country file. It is old after minutes, so it never goes to the disk. */
val PLUG_FILES = FileKind("plugs", MAX_FILE_BYTES, onDisk = false) { bytes, country ->
    read(bytes, country).run { About(source, licence, licenceUrl, credit, changes, free.size + busy.size + broken.size) }
}

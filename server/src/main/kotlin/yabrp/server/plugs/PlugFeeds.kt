package yabrp.server.plugs

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import yabrp.server.chargers.csv
import yabrp.server.chargers.fileJson
import yabrp.server.chargers.isFast
import yabrp.server.chargers.LITHUANIA_URL
import yabrp.server.chargers.ocpiLocations
import java.io.InputStream
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Knows which plugs of a country are free. */
interface PlugFeed {
    /** The names of the charger sources whose plugs it knows. */
    val sources: Set<String>

    val countries: Set<String>
}

/** A feed that gives a whole country in one answer. Nobody learns from it which charger somebody wants. */
interface PolledFeed : PlugFeed {
    /** How long an answer counts. The larger the file, the longer. */
    val every: Duration

    suspend fun read(client: HttpClient, now: Instant = Instant.now()): Snapshot
}

private class Polled(source: String, country: String, override val every: Duration, private val url: String, private val take: (HttpResponse, InputStream, Instant) -> Snapshot) : PolledFeed {
    override val sources = setOf(source)
    override val countries = setOf(country)

    override suspend fun read(client: HttpClient, now: Instant): Snapshot = withContext(Dispatchers.IO) {
        client.prepareGet(url).execute { reply ->
            check(reply.status.isSuccess()) { "${sources.single()} answered with HTTP status ${reply.status.value}" }
            reply.bodyAsChannel().toInputStream().use { take(reply, it, now) }
        }
    }
}

private fun time(text: String?): Instant? = text?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }

private fun one(state: PlugState, since: Instant) = listOf(PlugStatus(state, since))

/** 17 MB, so not more often than every ten minutes. The same file as the chargers, CC0 1.0. */
val netherlands: PolledFeed = Polled("ndw", "NL", Duration.ofMinutes(10), "https://opendata.ndw.nu/charging_point_locations_ocpi.json.gz") { reply, stream, now ->
    val made = reply.headers["Last-Modified"]?.let { runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull() }
    val plugs = HashMap<String, List<PlugStatus>>()
    for (location in ocpiLocations(java.util.zip.GZIPInputStream(stream))) for (evse in location.evses) {
        if (evse.connectors.none { it.isFast }) continue
        plugs[plugId(evse.id) ?: continue] = one(plugState(evse.status) ?: continue, time(evse.updated) ?: continue)
    }
    Snapshot(minOf(made ?: now, now), plugs)
}

@Serializable
private class FinnishStatuses(val modifiedAt: String, val statuses: List<Status>) {
    @Serializable
    class Status(val evseId: String, val lastUpdatedAt: String, val status: String)
}

/** Fintraffic, CC BY 4.0. A new file every minute. */
@OptIn(ExperimentalSerializationApi::class)
val finland: PolledFeed = Polled("fintraffic", "FI", Duration.ofMinutes(5), "https://afir.digitraffic.fi/api/charging-network/v1/locations/statuses/all") { _, stream, now ->
    val file = fileJson.decodeFromStream<FinnishStatuses>(stream)
    val plugs = HashMap<String, List<PlugStatus>>()
    for (it in file.statuses) plugs[plugId(it.evseId) ?: continue] = one(plugState(it.status) ?: continue, time(it.lastUpdatedAt) ?: continue)
    Snapshot(minOf(time(file.modifiedAt) ?: now, now), plugs)
}

/** Via Lietuva, CC BY 4.0. The same file as the chargers. */
val lithuania: PolledFeed = Polled("vialietuva", "LT", Duration.ofMinutes(5), LITHUANIA_URL) { _, stream, now ->
    val (made, locations) = yabrp.server.chargers.lithuanianFile(stream)
    val plugs = HashMap<String, List<PlugStatus>>()
    for (location in locations) for (evse in location.evses) {
        // The plugs have the time on the wall in Lithuania.
        val since = runCatching { LocalDateTime.parse(evse.updated!!).atZone(ZoneId.of("Europe/Vilnius")).toInstant() }.getOrNull() ?: continue
        plugs[plugId(evse.id) ?: continue] = one(plugState(evse.status) ?: continue, since)
    }
    Snapshot(minOf(time(made) ?: now, now), plugs)
}

/**
 * The French operators' files, put together by transport.data.gouv.fr, Licence Ouverte 2.0. A point can be in it twice, and the newest
 * row counts.
 */
val france: PolledFeed = Polled("irve", "FR", Duration.ofMinutes(5), "https://proxy.transport.data.gouv.fr/resource/consolidation-nationale-irve-dynamique") { _, stream, now ->
    val rows = csv(stream.reader().buffered(), ',').iterator()
    check(rows.hasNext()) { "The French list of plugs is empty" }
    val head = rows.next().withIndex().associate { (index, name) -> name.trimStart('\uFEFF') to index }
    fun column(name: String) = checkNotNull(head[name]) { "The French list of plugs has no column $name" }
    val (id, works, used) = listOf("id_pdc_itinerance", "etat_pdc", "occupation_pdc").map(::column)
    val time = column("horodatage")
    val newest = HashMap<String, PlugStatus?>()
    val times = HashMap<String, Instant>()
    for (row in rows) {
        if (row.size != head.size) continue
        val plug = plugId(row[id]) ?: continue
        val since = time(row[time].trim().replace(' ', 'T')) ?: continue
        if (times[plug]?.isAfter(since) == true) continue
        times[plug] = since
        val state = when {
            row[works] == "hors_service" -> PlugState.BROKEN
            row[used] == "libre" -> PlugState.FREE
            row[used] == "occupe" || row[used] == "reserve" -> PlugState.BUSY
            else -> null
        }
        newest[plug] = state?.let { PlugStatus(it, since) }
    }
    Snapshot(now, newest.mapNotNull { (plug, status) -> status?.let { plug to listOf(it) } }.toMap())
}

/** Those that need no key and allow passing the data on. docs/data-server.md says why others are missing. */
val openPlugFeeds = listOf(netherlands, finland, lithuania, france)

package yabrp.server.places

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.chargers.fileJson
import yabrp.server.osm.OSM_FORMAT
import yabrp.server.osm.OSM_LICENCE
import yabrp.server.osm.OSM_LICENCE_URL
import yabrp.server.osm.OsmFiles
import yabrp.server.osm.gunzip
import yabrp.server.osm.gzip
import java.nio.file.Path
import java.time.Duration
import java.util.Locale

private const val CHANGES = "yabrp kept only public toilets, places to eat, hotels and speed cameras, and of a building only one corner."
private const val LONGEST_NAME = 100

enum class PlaceKind { TOILETS, RESTAURANT, CAFE, FAST_FOOD, HOTEL, SPEED_CAMERA }

/** [maxSpeed] and [direction] are only of a speed camera, as they are in OpenStreetMap. Most cameras have no direction. */
data class OsmPlace(val kind: PlaceKind, val lat: Double, val lon: Double, val name: String? = null, val maxSpeed: String? = null, val direction: String? = null)

/** What a driver may look for near a charger, and the speed cameras. After a failure it waits a day, because a try can cost gigabytes. */
class Places(dir: Path, fetch: suspend OsmFiles<*>.(country: String) -> ByteArray) : OsmFiles<OsmPlace>(dir, "places", ::readPlaces, Duration.ofDays(1), fetch)

/** All places of one country, as `/v1/places/NO.json.gz`. The licence travels with the data. */
@Serializable
private class PlacesFile(
    val format: Int, val country: String, val licence: String, val licenceUrl: String, val credit: String, val changes: String,
    /** By [PlaceKind]: `60.79123 11.06789 Name`. A speed camera has its limit and direction there, `80 310`, with a - for what is not known. */
    val places: Map<String, List<String>>,
)

private fun String.word() = filterNot { it.isWhitespace() }.take(20).ifEmpty { "-" }

private fun text(place: OsmPlace): String {
    val more = if (place.kind == PlaceKind.SPEED_CAMERA) "${place.maxSpeed.orEmpty().word()} ${place.direction.orEmpty().word()}" else place.name.orEmpty().trim().replace(Regex("\\s+"), " ").take(LONGEST_NAME)
    return String.format(Locale.ROOT, "%.5f %.5f %s", place.lat, place.lon, more).trimEnd()
}

/** The same places always give the same bytes. */
fun writePlaces(country: String, places: List<OsmPlace>): ByteArray {
    val texts = places.groupBy { it.kind }.toSortedMap().map { (kind, same) -> kind.name to same.map(::text).distinct().sorted() }.toMap()
    return gzip(fileJson.encodeToString(PlacesFile(OSM_FORMAT, country, OSM_LICENCE, OSM_LICENCE_URL, OSM_CREDIT, CHANGES, texts)))
}

/** Reads a file from the internet. Throws when anything in it cannot be right. */
fun readPlaces(gzip: ByteArray, country: String): List<OsmPlace> {
    val file = try {
        fileJson.decodeFromString<PlacesFile>(gunzip(gzip, "places of $country"))
    } catch (e: SerializationException) {
        throw IllegalStateException("The places of $country have an unexpected format", e)
    }
    check(file.format == OSM_FORMAT && file.country == country) { "The file with the places of $country is of another country or version" }
    return file.places.flatMap { (name, texts) ->
        // A newer data server can have more kinds.
        val kind = PlaceKind.entries.find { it.name == name } ?: return@flatMap emptyList()
        texts.map { text ->
            val parts = text.split(' ', limit = 3)
            val lat = parts[0].toDoubleOrNull()
            val lon = parts.getOrNull(1)?.toDoubleOrNull()
            check(lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) { "The file with the places of $country has an impossible one" }
            val more = parts.getOrNull(2)
            if (kind != PlaceKind.SPEED_CAMERA) return@map OsmPlace(kind, lat, lon, more?.take(LONGEST_NAME))
            val (limit, direction) = more.orEmpty().split(' ').map { part -> part.takeIf { it != "-" && it.isNotEmpty() } }.let { it.firstOrNull() to it.getOrNull(1) }
            OsmPlace(kind, lat, lon, null, limit, direction)
        }
    }.also { check(it.isNotEmpty()) { "The file with the places of $country is empty" } }
}

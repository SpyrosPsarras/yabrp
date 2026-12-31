package yabrp.server.places

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import yabrp.server.chargers.importClient
import yabrp.server.chargers.SHARED_DATA_SERVER
import yabrp.server.chargers.setting
import yabrp.server.files.FileKeeper
import yabrp.server.files.FileStore
import yabrp.server.files.Made
import yabrp.server.files.SharedFiles
import yabrp.server.files.StoredFile
import yabrp.server.planner.headingDeg
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileSize
import kotlin.io.path.outputStream
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource

/** Geofabrik's list of its files, https://download.geofabrik.de/technical.html. */
private const val FILES = "https://download.geofabrik.de/index-v1-nogeom.json"

private const val MB = 1_000_000

/** So much stays free on the disk. */
private const val SPARE = 1_000L * MB

/** The program argument `import-places NO`. Ends the process with 1 when a country failed. */
fun main(args: Array<String>) {
    val countries = args.map { it.uppercase() }.distinct()
    if (countries.isEmpty() || countries.any { it !in Locale.getISOCountries() }) {
        System.err.println("Name the countries, for example: import-places NO SE")
        exitProcess(2)
    }
    val dataDir = Path.of(System.getenv("YABRP_DATA_DIR") ?: "/data")
    val failed = importClient().use { client ->
        val files = FileStore(dataDir.resolve("files"), listOf(PLACE_FILES))
        countries.filter { country ->
            runCatching { files.publish(PLACE_FILES, country, runBlocking { geofabrikPlaces(country, client, dataDir) { println("$country: $it") } }) }
                .onFailure { System.err.println("$country: import failed, the old places stay. ${it.message ?: it.javaClass.simpleName}") }.isFailure
        }
    }
    println("Restart yabrp now, so that the server takes them")
    if (failed.isNotEmpty()) exitProcess(1)
}

private val log = LoggerFactory.getLogger("yabrp.places")

/** A country is a download of gigabytes, so not often, and not soon again after a failure. */
private val EVERY = Duration.ofDays(30)
private val RETRY = Duration.ofDays(1)

/**
 * With `YABRP_SPEED_CAMERAS=1`, a file from before the cameras had a heading is no good, because only a few of them have a direction there.
 * Only where yabrp warns, so no other map of gigabytes comes again.
 */
private fun withoutHeadings(env: Map<String, String>): (StoredFile) -> Boolean {
    if (env.setting("YABRP_SPEED_CAMERAS") != "1") return { false }
    val good = ConcurrentHashMap<String, Boolean>()
    return { file -> file.entry.country in CAMERA_COUNTRIES && !good.computeIfAbsent(file.entry.sha256) { hasHeadings(file.bytes, file.entry.country) } }
}

/** Makes the places from the map of the country, for the data server and for a yabrp server without one. */
fun placeKeeper(client: HttpClient, files: FileStore, dataDir: Path, env: Map<String, String> = emptyMap()) = FileKeeper(files, PLACE_FILES, EVERY, RETRY, outdated = withoutHeadings(env)) { country -> Made(geofabrikPlaces(country, client, dataDir) { log.info("$country: $it") }) }

/** For a yabrp server: takes them from the data server. Null without one, and then only the command import-places loads them. */
fun sharedPlaceKeeper(env: Map<String, String>, client: HttpClient, files: FileStore): FileKeeper? {
    val url = (env.setting("YABRP_DATA_URL") ?: SHARED_DATA_SERVER).takeIf { env.setting("YABRP_CHARGER_SOURCE") in listOf(null, "shared") } ?: return null
    val shared = SharedFiles(client, url)
    val old = withoutHeadings(env)
    // The data server can have the old file too, so not again before a day is over.
    return FileKeeper(files, PLACE_FILES, EVERY, RETRY, outdated = { it.checked <= Instant.now() - RETRY && old(it) }) { shared.file(PLACE_FILES, it, files.find(PLACE_FILES.name, it)?.bytes) }
}

/**
 * For a yabrp server with `YABRP_AMENITIES=1`: from the data server, or without one from the map of the country itself. Null without the
 * setting, and then only the command import-places loads them.
 */
fun amenityKeeper(env: Map<String, String>, client: HttpClient, files: FileStore, dataDir: Path): FileKeeper? =
    if (env.setting("YABRP_AMENITIES") != "1") null else sharedPlaceKeeper(env, client, files) ?: placeKeeper(client, files, dataDir, env)

/** Loads the map of a country from Geofabrik, keeps the places that yabrp shows, and deletes the map. */
suspend fun geofabrikPlaces(country: String, client: HttpClient, dataDir: Path, say: (String) -> Unit): ByteArray {
    val url = checkNotNull(mapFile(client.get(FILES).run { check(status.isSuccess()) { "Geofabrik answered with HTTP status ${status.value}" }; bodyAsText() }, country)) { "Geofabrik has no map of $country" }
    dataDir.createDirectories()
    val map = dataDir.resolve("map-$country.osm.pbf")
    try {
        val start = TimeSource.Monotonic.markNow()
        load(client, url, map, say)
        val loaded = start.elapsedNow()
        val size = map.fileSize()
        val places = withContext(Dispatchers.IO) { places(map) }
        check(places.isNotEmpty()) { "The map has no places" }
        val counts = places.groupingBy { it.kind }.eachCount().toSortedMap().entries.joinToString { (kind, count) -> "$count ${kind.name.lowercase().replace('_', ' ')}" }
        return writePlaces(country, places).also {
            say("$counts. Loaded ${size / MB} MB in ${loaded.inWholeSeconds} s, read in ${(start.elapsedNow() - loaded).inWholeSeconds} s. ${it.size / 1000} kB stay")
        }
    } finally {
        map.deleteIfExists()
    }
}

/** The smallest file that has the whole [country] in it. */
internal fun mapFile(index: String, country: String): String? = Json.parseToJsonElement(index).jsonObject["features"]!!.jsonArray
    .map { it.jsonObject["properties"]!!.jsonObject }
    .mapNotNull { file ->
        val countries = (file["iso3166-1:alpha2"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: return@mapNotNull null
        val url = (file["urls"]?.jsonObject?.get("pbf") as? JsonPrimitive)?.content
        if (country in countries && url != null) countries.size to url else null
    }.minByOrNull { it.first }?.second

// shortcut: a broken download starts again from zero, ask for the rest with a Range header when somebody loads a very large country.
private suspend fun load(client: HttpClient, url: String, to: Path, say: (String) -> Unit) = client.prepareGet(url) { timeout { requestTimeoutMillis = 6.hours.inWholeMilliseconds } }.execute { reply ->
    check(reply.status.isSuccess()) { "Geofabrik answered with HTTP status ${reply.status.value}" }
    val size = checkNotNull(reply.contentLength()) { "Geofabrik does not say how large the map is" }
    val free = Files.getFileStore(to.parent).usableSpace
    check(size + SPARE < free) { "The map needs ${size / MB} MB for a short time, and the disk has only ${free / MB} MB free" }
    say("Loading ${size / MB} MB from $url. It is deleted after reading")
    withContext(Dispatchers.IO) { to.outputStream().use { reply.bodyAsChannel().toInputStream().copyTo(it, 1 shl 16) } }
    check(to.fileSize() == size) { "The download stopped halfway" }
}

/**
 * The places in a map file. A building has only the numbers of its corners, and the enforcement relation of a camera only those of the
 * nodes where it begins and ends, so a second pass looks them up.
 */
// shortcut: hotels that are a relation of several buildings are missing. They are few, so nobody reads them yet.
internal fun places(map: Path): List<OsmPlace> {
    val found = mutableListOf<OsmPlace>()
    val buildings = mutableListOf<Pair<Long, OsmPlace>>()
    val cameras = HashMap<Long, Int>()
    val measured = mutableListOf<Triple<Int, Long, Long>>()
    readOsm(map, tagged = { thing ->
        for (kind in kinds(thing.tags)) {
            val camera = kind == PlaceKind.SPEED_CAMERA
            val place = OsmPlace(kind, thing.lat, thing.lon, thing.tags["name"], thing.tags["maxspeed"].takeIf { camera }, thing.tags["direction"].takeIf { camera })
            if (camera && !thing.way) cameras[thing.id] = found.size
            if (thing.way) buildings += thing.firstNode to place else found += place
        }
    }, relation = { relation ->
        // https://wiki.openstreetmap.org/wiki/Relation:enforcement. The cars come from "from" and go to "to".
        if (relation.tags["type"] != "enforcement" || relation.tags["enforcement"] != "maxspeed") return@readOsm
        val device = relation.nodes.firstNotNullOfOrNull { (role, id) -> cameras[id]?.takeIf { role == "device" } } ?: return@readOsm
        val ends = listOf("from", "to").map { end -> relation.nodes.find { it.first == end }?.second }
        if (ends.all { it != null }) measured += Triple(device, ends[0]!!, ends[1]!!)
    })
    val corners = (buildings.map { it.first } + measured.flatMap { listOf(it.second, it.third) }).toLongArray().apply { sort() }
    val at = HashMap<Long, Pair<Double, Double>>()
    readOsm(map, node = { id, lat, lon -> if (corners.binarySearch(id) >= 0) at[id] = lat to lon })
    for ((camera, from, to) in measured) {
        val (a, b) = (at[from] ?: continue).let { LatLon(it.first, it.second) } to (at[to] ?: continue).let { LatLon(it.first, it.second) }
        if (distanceM(a, b) >= 5) found[camera] = found[camera].copy(heading = headingDeg(a, b).mod(360.0).roundToInt() % 360)
    }
    return found + buildings.mapNotNull { (corner, place) -> at[corner]?.let { (lat, lon) -> place.copy(lat = lat, lon = lon) } }
}

private val CLOSED = setOf("private", "no")

/** Shops where a driver buys something to eat or drink. */
private val FOOD_SHOPS = setOf("supermarket", "convenience", "kiosk", "bakery", "general", "department_store", "mall")

/** A restaurant with toilets for everybody counts as both. */
internal fun kinds(tags: Map<String, String>): List<PlaceKind> {
    if (tags["access"] in CLOSED) return emptyList()
    val kind = when (tags["amenity"]) {
        "toilets" -> PlaceKind.TOILETS
        "restaurant" -> PlaceKind.RESTAURANT
        "cafe" -> PlaceKind.CAFE
        "fast_food" -> PlaceKind.FAST_FOOD
        else -> when {
            tags["tourism"] == "hotel" || tags["tourism"] == "motel" -> PlaceKind.HOTEL
            tags["highway"] == "speed_camera" -> PlaceKind.SPEED_CAMERA
            tags["shop"] in FOOD_SHOPS -> PlaceKind.SHOP
            tags["leisure"] == "playground" -> PlaceKind.PLAYGROUND
            else -> null
        }
    }
    val toilets = PlaceKind.TOILETS.takeIf { kind != it && tags["toilets"] == "yes" && tags["toilets:access"] !in CLOSED + "customers" }
    return listOfNotNull(kind, toilets)
}

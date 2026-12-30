package yabrp.server.places

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import yabrp.server.chargers.Borders
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.chargers.setting
import yabrp.server.files.FileStore
import yabrp.server.files.StoredFile
import yabrp.server.planner.headingDeg
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Plan
import yabrp.shared.plan.SpeedCamera
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/** Where the law allows a warning of a fixed speed camera while driving. docs/speed-cameras.md has the sources. Everywhere else yabrp warns of none. */
val CAMERA_COUNTRIES = setOf("NO", "SE")

/**
 * No other country may be this near to a camera. The app warns at most 500 m before it and 40 m beside the road, and the camera is up to
 * 25 m from the road, so the car is within 600 m. The borders of [Borders] are up to 5.5 km off where another country is on land.
 */
private const val BORDER_M = 7_000.0

/** A camera on the road, or beside it. */
private const val ON_ROAD_M = 25.0

/** The cars that it measures drive within this angle of the road. */
private const val SAME_WAY_DEG = 45.0

/** The same camera again, on a road that comes back to it. */
private const val AGAIN_M = 500.0

/** Fixed speed cameras on the road of a plan, from the place files in the [store]. */
class SpeedCameras(private val store: FileStore) {
    private class Spot(val at: LatLon, val headingDeg: Double)

    /** By cell of [CELL_DEG] degrees. Only the cameras with a known heading, where the law allows a warning. */
    private val read = ConcurrentHashMap<String, Pair<StoredFile, Map<Long, List<Spot>>>>()

    private fun cells(file: StoredFile) = read.compute(file.entry.country) { country, old ->
        old?.takeIf { it.first === file } ?: (file to readPlaces(file.bytes, country).mapNotNull { place ->
            if (place.kind != PlaceKind.SPEED_CAMERA) return@mapNotNull null
            // The camera mostly looks at the cars that come.
            val heading = place.heading?.toDouble() ?: place.direction?.toDoubleOrNull()?.takeIf { it in 0.0..360.0 }?.plus(180) ?: return@mapNotNull null
            LatLon(place.lat, place.lon).takeIf(::allowed)?.let { Spot(it, heading) }
        }.groupBy { cell(it.at.lat, it.at.lon) })
    }!!.second

    /** Whether there is any camera that a plan can have. */
    suspend fun any(): Boolean = withContext(Dispatchers.Default) {
        store.all.any { it.entry.kind == PLACE_FILES.name && it.entry.country in CAMERA_COUNTRIES && cells(it).isNotEmpty() }
    }

    /** The cameras that measure the cars on this [line], in its order. */
    fun on(line: List<LatLon>): List<SpeedCamera> {
        val all = store.all.filter { it.entry.kind == PLACE_FILES.name }.map(::cells)
        if (all.isEmpty()) return emptyList()
        val found = mutableListOf<SpeedCamera>()
        val seen = HashMap<Spot, Double>()
        var passed = 0.0
        for ((a, b) in line.zipWithNext()) {
            val length = distanceM(a, b)
            if (length < 1) continue
            val heading = headingDeg(a, b)
            val dLat = ON_ROAD_M / METRES_PER_DEGREE
            val dLon = dLat / cos(a.lat / 180 * PI).coerceAtLeast(0.01)
            for (lat in cellOf(min(a.lat, b.lat) - dLat)..cellOf(max(a.lat, b.lat) + dLat)) for (lon in cellOf(min(a.lon, b.lon) - dLon)..cellOf(max(a.lon, b.lon) + dLon)) {
                for (spot in all.flatMap { it[key(lat, lon)].orEmpty() }) {
                    val near = listOf(a, b).nearest(spot.at)
                    val off = (spot.headingDeg - heading).mod(360.0).let { min(it, 360 - it) }
                    if (near.distanceM > ON_ROAD_M || off > SAME_WAY_DEG) continue
                    val at = passed + near.part * length
                    if (seen[spot]?.let { at - it < AGAIN_M } == true) continue
                    seen[spot] = at
                    found += SpeedCamera(at, spot.at.lat, spot.at.lon)
                }
            }
            passed += length
        }
        return found.sortedBy { it.lineM }
    }

    /** The plan with the cameras on its road, and the credit when there is any. */
    suspend fun addTo(plan: Plan): Plan = withContext(Dispatchers.Default) {
        val cameras = on(decodePolyline(plan.polyline))
        if (cameras.isEmpty()) plan else plan.copy(cameras = cameras, sources = if (CREDIT in plan.sources) plan.sources else plan.sources + CREDIT)
    }

    companion object {
        const val CREDIT = "Speed cameras: $OSM_CREDIT"
    }
}

/** Only with the self-hoster's `YABRP_SPEED_CAMERAS=1`. The cameras come with the places, so that needs `YABRP_AMENITIES=1` or `import-places` too. */
fun speedCameras(env: Map<String, String>, files: FileStore) = if (env.setting("YABRP_SPEED_CAMERAS") == "1") SpeedCameras(files) else null

/** The camera is in a country of [CAMERA_COUNTRIES], and no other country is near. */
private fun allowed(at: LatLon) = Borders.at(at) in CAMERA_COUNTRIES && Borders.near(at, BORDER_M).all { it in CAMERA_COUNTRIES }

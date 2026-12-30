package yabrp.server.places

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.files.FileStore
import yabrp.server.files.StoredFile
import yabrp.shared.api.FoundCharger
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Amenity
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStop
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt

/** A short walk from a charger, in a straight line. */
const val WALK_M = 400.0

internal const val CELL_DEG = 0.01
internal const val METRES_PER_DEGREE = 6_371_000 * PI / 180

private val SHOWN = mapOf(
    PlaceKind.RESTAURANT to "food", PlaceKind.CAFE to "food", PlaceKind.FAST_FOOD to "food",
    PlaceKind.TOILETS to "toilets", PlaceKind.SHOP to "shop", PlaceKind.PLAYGROUND to "playground",
)

/** Food, toilets, shops and playgrounds near chargers, from the place files in the [store]. */
class Amenities(private val store: FileStore) {
    private class Spot(val kind: String, val at: LatLon, val name: String?)

    /** By cell of [CELL_DEG] degrees. */
    private val read = ConcurrentHashMap<String, Pair<StoredFile, Map<Long, List<Spot>>>>()

    private fun cells(file: StoredFile) = read.compute(file.entry.country) { country, old ->
        old?.takeIf { it.first === file } ?: (file to readPlaces(file.bytes, country).mapNotNull { place -> SHOWN[place.kind]?.let { Spot(it, LatLon(place.lat, place.lon), place.name) } }.groupBy { cell(it.at.lat, it.at.lon) })
    }!!.second

    /** The nearest place of each kind within [WALK_M], the nearest first. */
    fun near(here: LatLon): List<Amenity> {
        val files = store.all.filter { it.entry.kind == PLACE_FILES.name }
        if (files.isEmpty()) return emptyList()
        val dLat = WALK_M / METRES_PER_DEGREE
        val dLon = dLat / cos(here.lat / 180 * PI).coerceAtLeast(0.01)
        val best = HashMap<String, Pair<Double, Spot>>()
        for (file in files) {
            val cells = cells(file)
            for (lat in cellOf(here.lat - dLat)..cellOf(here.lat + dLat)) for (lon in cellOf(here.lon - dLon)..cellOf(here.lon + dLon)) {
                for (spot in cells[key(lat, lon)].orEmpty()) {
                    val metres = distanceM(here, spot.at)
                    if (metres <= WALK_M && metres < (best[spot.kind]?.first ?: Double.MAX_VALUE)) best[spot.kind] = metres to spot
                }
            }
        }
        return best.values.sortedBy { it.first }.map { (metres, spot) -> Amenity(spot.kind, (metres / 10).roundToInt() * 10, spot.name, spot.at.lat, spot.at.lon) }
    }

    /** Every charger of the plan and of its alternatives with what is near it, and the credit when there is any. */
    suspend fun addTo(plan: Plan): Plan = withContext(Dispatchers.Default) {
        fun List<PlanStop>.near() = map { stop -> stop.charger?.let { stop.copy(charger = it.copy(near = near(LatLon(stop.lat, stop.lon)))) } ?: stop }
        val added = plan.copy(stops = plan.stops.near(), alternatives = plan.alternatives.map { it.copy(stops = it.stops.near()) })
        val any = (added.stops + added.alternatives.flatMap { it.stops }).any { it.charger?.near.orEmpty().isNotEmpty() }
        if (any && CREDIT !in added.sources) added.copy(sources = added.sources + CREDIT) else added
    }

    suspend fun addTo(found: List<FoundCharger>): List<FoundCharger> = withContext(Dispatchers.Default) {
        found.map { it.copy(charger = it.charger.copy(near = near(LatLon(it.lat, it.lon)))) }
    }

    companion object {
        const val CREDIT = "Places near chargers: $OSM_CREDIT"
    }
}

internal fun cellOf(degrees: Double) = floor(degrees / CELL_DEG).toLong()

internal fun key(lat: Long, lon: Long) = (lat shl 32) or (lon and 0xffffffffL)

internal fun cell(lat: Double, lon: Double) = key(cellOf(lat), cellOf(lon))

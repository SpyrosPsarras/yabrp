package yabrp.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import yabrp.android.drive.DriveRecord
import yabrp.shared.api.CarNumbers
import yabrp.shared.api.ChargerSearch
import yabrp.shared.api.ErrorCode
import yabrp.shared.api.FoundCharger
import yabrp.shared.api.Network
import yabrp.shared.api.OtherRoad
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.Position
import yabrp.shared.api.RoadRequest
import yabrp.shared.api.SearchResult
import yabrp.shared.api.Status
import yabrp.shared.api.VehicleSummary
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Amenity
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.FixedWeather
import yabrp.shared.plan.PlanCharger
import yabrp.shared.car.CarSettings
import yabrp.shared.car.CarValues
import yabrp.shared.car.Lesson
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.StayHint
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopAsks
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.StayCharge
import yabrp.shared.share.ShareKind
import yabrp.shared.share.ShareParser
import yabrp.shared.share.Shared
import yabrp.shared.share.SharedPlace
import java.io.IOException
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

enum class Screen { SETUP, CAR, HOME, FORM, SEARCH, PLAN, ALTERNATIVES, STOP, CHARGERS, SPOT, NAVIGATION }

/** What the state of the Google key means for the map. The SDK takes one key per app run. */
enum class MapKey { NONE, READY, RESTART }

enum class Look(val label: String) { DARK("Dark"), LIGHT("Light"), HOUR("Day and night"), DEVICE("Device") }

/** What yabrp says aloud during a drive. */
enum class Sound(val label: String) { OFF("Off"), WARNINGS("Warnings"), ON("On") }

/** The battery % that the car said, or that yabrp worked out during a trip. */
data class CarBattery(val percent: Double, val live: Boolean, val atMs: Long)

/** Without a position it is the phone's own position. */
@Serializable
data class Place(
    val label: String, val lat: Double? = null, val lon: Double? = null, val placeId: String? = null,
    /** The car charges here. */
    val charger: PlanCharger? = null,
    val wish: StopWish = StopWish(),
    /** When Google gave the position. It may stay on the phone for 29 days (design 9.1, P65). Null for one of our own or of the user. */
    val googleMs: Long? = null,
    /** The short link that it came from, to look it up again. A long one holds the position itself, so it may not stay. */
    val link: String? = null,
    /** To eat there. */
    val meal: Boolean = false,
) {
    /** The position had to go, and there is no new one yet. This is not the position of the phone. */
    val lost get() = lat == null && googleMs != null
}

/** What the user wants at a stop. Null leaves it to the planner. */
@Serializable
data class StopWish(
    /** Battery % to arrive with, at least. */
    val arrive: Int? = null,
    val chargeTo: Int? = null,
    val leaveAt: Long? = null,
    /** Minutes. */
    val stay: Int? = null,
    /** Charging a short walk away during the stay. */
    val chargeNear: ChargeNear? = null,
    /** Null is the choice for all stops in Settings. */
    val stayCharge: StayCharge? = null,
) {
    val empty get() = this == NONE

    /** Whether the car charges during the stay, where [usual] is the choice for all stops. Null when the user chose the charger himself. */
    fun staying(usual: StayCharge) = when {
        chargeNear?.chargerId != null -> null
        chargeNear != null -> StayCharge.NEVER
        else -> stayCharge ?: usual
    }

    /** "No" is an empty [chargeNear], which every server knows. The usual choice is kept as none, so a later change in Settings reaches this stop. */
    fun staying(how: StayCharge, usual: StayCharge) =
        copy(chargeNear = if (how == StayCharge.NEVER && usual != how) ChargeNear() else null, stayCharge = how.takeIf { it != usual && it != StayCharge.NEVER })

    fun asks() = StopAsks(arrive?.toDouble(), chargeTo?.toDouble(), leaveAt?.let(Instant::fromEpochMilliseconds), stay?.toDouble(), chargeNear, stayCharge)

    companion object {
        fun of(asks: StopAsks?) = if (asks == null) NONE else asks.run { StopWish(minArrivalPercent?.roundToInt(), chargeToPercent?.roundToInt(), leaveAt?.toEpochMilliseconds(), stayMinutes?.roundToInt(), chargeNear, stayCharge) }

        private val NONE = StopWish()
    }
}

/** Charging during a stay, for all stops: the [usual] choice and the [most] battery %. A server before version 12 is not [known] to take "Always", or a "Charge to" near a stop. */
data class Staying(val usual: StayCharge = StayCharge.HELPS, val most: Int = 80, val known: Boolean = true)

/** The plain road between the places of the trip, before there is a plan. */
data class Road(val asked: RoadRequest, val line: List<Pair<Double, Double>>, val metres: Double, val minutes: Double, val others: List<OtherRoad> = emptyList())

/** What the car shows while a plan is on its way (Google's rule DR-3): the plain road, then where the first charge may be. */
data class Early(val line: List<Pair<Double, Double>>, val metres: Double, val minutes: Double, /** An estimate. Null while unknown. */ val charger: FoundCharger? = null, val noCharge: Boolean = false)

/** A list of chargers: along the road of the plan, or near a place. */
data class Finder(
    val title: String,
    val line: List<Pair<Double, Double>>,
    val withinM: Double,
    /** The stop of the plan that a charger of the list replaces. */
    val replaces: Int? = null,
    /** Null while the server looks. */
    val found: List<FoundCharger>? = null,
    val minKw: Int = 50,
    /** Empty means every network. */
    val networks: Set<String> = emptySet(),
    val minPlugs: Int = 1,
    /** Only chargers with something to eat a short walk away. */
    val food: Boolean = false,
    /** The charger whose card and pin are chosen, by its ID. */
    val chosen: String? = null,
    /** From Excluded chargers: the list is for leaving chargers out, not for adding them to the trip. */
    val excluding: Boolean = false,
    /** The stop of the trip that the list is around. A charger of it comes right after that one. */
    val after: Int? = null,
) {
    /** The chargers that pass the filters. One with an unknown number of plugs counts as 1. */
    val shown get() = found?.filter { (networks.isEmpty() || it.charger.network in networks) && (it.charger.plugs ?: 1) >= minPlugs && (!food || it.charger.near.any { near -> near.kind == "food" }) }

    /** The networks to choose from, those with the most chargers here first. */
    val choices get() = found.orEmpty().mapNotNull { it.charger.network }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
}

@Serializable
data class SavedTrip(val name: String, val stops: List<Place?>)

val HERE = Place("Current position")

/** The name of a shared place without one. Nobody can search for it. */
private const val PIN = "Pin on the map"

/** The names that yabrp gives to a place that the user touched on the map. */
private val OWN_PIN = Regex("(Via )?-?\\d+\\.\\d+ -?\\d+\\.\\d+")

private const val CAR_BATTERY_MOVES = 5

/** Something on the car or behind it, that needs more energy at every speed. */
@Serializable
data class Load(val name: String, val extraPercent: Int, val maxKmh: Int? = null)

/** The first numbers are guesses for the user to change. 80 km/h is the limit with a trailer in Norway. */
val LOADS = listOf(Load("Roof box", 15), Load("Trailer", 50, 80))

/** So many cars stay at the top of the list. */
private const val MOST_USED = 4

/** Places for [text]. Null while the server looks. A tap on one lists its chargers over the map. */
data class ExcludeFind(val text: String, val places: List<SearchResult>? = null, val problem: String? = null)

/** A maximum speed for the way to [goal] only. With another destination it does not count any more. */
data class TripSpeed(val goal: Place?, val kmh: Int)

/** A month or typed weather, to try on the way to [goal] only. A new trip and a drive have the forecast. */
data class TripWeather(val goal: Place?, val fixed: FixedWeather? = null, val month: Int? = null)

/** A trip that a new one replaced, with all that belongs to it. */
data class OldTrip(
    val stops: List<Place?>, val leaveAt: Long? = null, val arrival: Pair<Place?, Long>? = null, val weather: TripWeather? = null, val speed: TripSpeed? = null,
    val plan: PlanResponse? = null, val planStart: Long = 0, val planned: Trip? = null,
)

/** What a plan was made from. */
data class Trip(val stops: List<Place?>, val battery: Int, val vehicle: VehicleSummary?, val preferences: Preferences, val leaveAt: Long?, val car: CarValues = CarValues(), val arriveBy: Long? = null)

data class AppState(
    val look: Look = Look.DARK,
    val map: MapKind = MapKind.GOOGLE,
    val screen: Screen = Screen.SETUP,
    val server: String = "",
    val connected: Boolean = false,
    /** What the app waits for. */
    val busy: String? = null,
    val waitHint: String? = null,
    val error: String? = null,
    val notice: String? = null,
    val status: Status? = null,
    val mapKey: MapKey = MapKey.NONE,
    val vehicles: List<VehicleSummary> = emptyList(),
    val vehicle: VehicleSummary? = null,
    /** The IDs of the cars that were chosen, the last one first. */
    val usedCars: List<String> = emptyList(),
    /** The consumption and battery of [vehicle], as the user set them or the drives taught them. */
    val car: CarSettings = CarSettings(),
    /** From, stops, to. Null is not chosen yet. */
    val stops: List<Place?> = listOf(HERE, null),
    val battery: Int = 80,
    /** The user moved the slider, so the car does not move it. */
    val batteryTyped: Boolean = false,
    /** The last value of the car. Null means that it never said one. */
    val carBattery: CarBattery? = null,
    /** Null means now. */
    val leaveAt: Long? = null,
    val preferences: Preferences = Preferences(),
    /** Networks that the user can prefer or avoid: those of the plans so far, and those added by name. */
    val networks: Set<String> = emptySet(),
    /** The last chosen places, the newest first. */
    val recent: List<Place> = emptyList(),
    /** The place that the search fills. */
    val searchFor: Int = 0,
    val searchText: String = "",
    /** Null before the first search. */
    val results: List<SearchResult>? = null,
    val plan: PlanResponse? = null,
    /** When the car leaves in this plan. */
    val planStart: Long = 0,
    val planned: Trip? = null,
    /** 0 is the plan itself, the others are its alternatives. */
    val shown: Int = 0,
    /** The one from before the page with all of them was opened. Back shows it again. */
    val shownBefore: Int = 0,
    /** The stop whose details are open. */
    val chosenStop: Int = 0,
    /** Where Back goes from a stop. */
    val stopFrom: Screen = Screen.PLAN,
    val finder: Finder? = null,
    /** Where Back goes from the list of chargers. */
    val finderFrom: Screen = Screen.PLAN,
    /** The place of a long press, and where Back goes from it. */
    val spot: Place? = null,
    val spotFrom: Screen = Screen.HOME,
    val searchFrom: Screen = Screen.FORM,
    /** The place that the user chooses now, in the search or on the map, begins a new trip. */
    val begins: Boolean = false,
    /** The trip before this one. The first screen has both. */
    val before: OldTrip? = null,
    val sound: Sound = Sound.ON,
    /** The user lets yabrp read and send the location (design 10.3). Null means never asked. */
    val location: Boolean? = null,
    val northUp: Boolean = false,
    /** A drive replans without asking the driver. Off by default. */
    val autoReplan: Boolean = false,
    /** A sign and a sound before a fixed speed camera. Off by default, and the server sends only those where the law allows it. */
    val speedCameras: Boolean = false,
    /** The server does not take the access code any more. */
    val codeRefused: Boolean = false,
    /** Home, Work and bookmarks by their names. */
    val places: Map<String, Place> = emptyMap(),
    val trips: List<SavedTrip> = emptyList(),
    /** The names of the excluded chargers by their IDs. */
    val excluded: Map<String, String> = emptyMap(),
    val road: Road? = null,
    /** Only while a plan for the car is on its way. */
    val early: Early? = null,
    val tripSpeed: TripSpeed? = null,
    val tripWeather: TripWeather? = null,
    /** Arrive at [Place] by then, on this trip only. It ends Leave at, and Leave at ends it. */
    val tripArrival: Pair<Place?, Long>? = null,
    /** The search for chargers to leave out, on the page Excluded chargers. */
    val excludeFind: ExcludeFind? = null,
    /** The list of chargers of that search is closed, so the page Excluded chargers opens again. */
    val backToExcluded: Boolean = false,
    /** Saved places and trips that the server refused, by savedKey, with the reason. They are on this phone only. */
    val onlyHere: Map<String, String> = emptyMap(),
    val loads: List<Load> = LOADS,
    /** The name of the load that is on now. */
    val loaded: String? = null,
    /** The drives on this phone, the newest first. */
    val drives: List<DriveRecord> = emptyList(),
    /** The networks of the server, those with the most stations first. */
    val known: List<Network> = emptyList(),
) {
    /** This trip, to keep it when another one takes its place. Null without a start and a destination. */
    val asOld get() = OldTrip(stops, leaveAt, tripArrival, tripWeather, tripSpeed, plan, planStart, planned).takeIf { stops.first() != null && stops.last() != null }

    val canPlan get() = vehicle != null && stops.none { it == null || it.lost }
    val trip get() = Trip(stops, battery, vehicle, wishes, leaveAt, carValues, arriveBy)

    /** The time to arrive by, while the destination is that of the wish. */
    val arriveBy get() = tripArrival?.takeIf { it.first == stops.lastOrNull() }?.second
    val load get() = loads.find { it.name == loaded }

    /** The numbers of the car with what it carries. The drives go on teaching those of the bare car. */
    val carValues: CarValues get() {
        val bare = car.values()
        val facts = vehicle?.facts ?: return bare
        val extra = load?.extraPercent ?: return bare
        return bare.copy(referenceWhPerKm = ((bare.referenceWhPerKm ?: facts.referenceWhPerKm) * (1 + extra / 100.0)).coerceAtMost(facts.references.endInclusive))
    }

    /** How many times the consumption of the bare car. */
    val loadFactor get() = vehicle?.facts?.let { carValues.referenceWhPerKm?.div(car.values().referenceWhPerKm ?: it.referenceWhPerKm) } ?: 1.0

    /** The maximum speed that the user took for this trip, and nothing for another one. */
    val tripKmh get() = tripSpeed?.takeIf { it.goal == stops.lastOrNull() }?.kmh

    /** The settings, and no faster than the load and this trip allow. */
    val wishes get() = (listOfNotNull(load?.maxKmh, tripKmh).minOrNull()?.toDouble()?.let { most -> preferences.copy(maxSpeedKmh = minOf(preferences.maxSpeedKmh ?: most, most)) } ?: preferences)
        .copy(weather = weatherWish?.fixed, month = weatherWish?.month)

    /** The weather to try on this trip. Null is the forecast. */
    val weatherWish get() = tripWeather?.takeIf { it.goal == stops.lastOrNull() }

    /** The trip or a setting is not the one of the plan any more. */
    val changed: Boolean get() {
        if (plan == null || !canPlan) return false
        val before = planned ?: return true
        // The car tells a little less every few minutes. That alone is no other trip.
        val sameBattery = !batteryTyped && kotlin.math.abs(before.battery - battery) < CAR_BATTERY_MOVES
        return before != if (sameBattery) trip.copy(battery = before.battery) else trip
    }
    val staying: Staying get() {
        val known = status?.takes("stayCharge") != false
        return Staying(if (known) wishes.stayCharge else StayCharge.HELPS, wishes.maxChargePercent.roundToInt(), known)
    }
    /** The alternative on the screen, or null for the plan itself. */
    val alternative get() = plan?.plan?.alternatives?.getOrNull(shown - 1)
    val shownStops: List<PlanStop> get() = alternative?.stops ?: plan?.plan?.stops.orEmpty()

    /** The place of the trip that is the stop [index] of the shown plan. Null for a charger that the planner chose. */
    fun placeOf(index: Int): Int? {
        val stop = shownStops.getOrNull(index) ?: return null
        stop.charger?.takeIf { !stop.chargesNear }?.let { charger -> return stops.indexOfFirst { it?.charger?.id == charger.id }.takeIf { it >= 0 } }
        // The trip can already have chargers that this plan does not know.
        val nth = shownStops.take(index).count { it.charger == null || it.chargesNear }
        return stops.indices.filter { stops[it]?.charger == null }.getOrNull(nth)
    }

    /** The search looks up while the user types. Not with Google, which counts every search. */
    val searchesTyping get() = status != null && status.sources != "google"

    /** What to ask for the road of the trip on the screen. Null when a place is missing, or when a road costs money. */
    val roadWish: RoadRequest? get() {
        if (status == null || status.sources == "google") return null
        val places = stops.map { Position(it?.lat ?: return null, it.lon ?: return null) }
        return RoadRequest(places, preferences.avoidTolls, preferences.avoidHighways, preferences.avoidFerries, others = places.size == 2)
    }

    /** What to ask for the road of the estimate on the screen. Null when it is no estimate, has its road, or when a road costs money. */
    val wayWish: RoadRequest? get() {
        if (status == null || status.sources == "google") return null
        val way = alternative?.takeIf { it.estimated && it.polyline == null && it.stops.size in 2..PlanRequest.MAX_USER_STOPS + 2 } ?: return null
        // A way around the ferry of the best plan needs its road around it too.
        val dry = way.stops.none { it.ferries.isNotEmpty() } && plan!!.plan.stops.any { it.ferries.isNotEmpty() }
        return RoadRequest(way.stops.map { Position(it.lat, it.lon) }, wishes.avoidTolls, wishes.avoidHighways, wishes.avoidFerries || dry)
    }

    /** Where in the trip the stop [index] would be: after the last one before it. */
    fun slot(index: Int) = ((index - 1 downTo 0).firstNotNullOfOrNull(::placeOf) ?: 0) + 1
}

/** The place in the trip for a stop that the user pulls out of the road at [from]: before the first one that lies further along [line]. */
fun gap(line: List<Pair<Double, Double>>, stops: List<Place?>, from: Pair<Double, Double>): Int {
    val points = line.map { LatLon(it.first, it.second) }
    val sums = points.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    // The nearest point is enough, because a road has one every few metres, or every few hundred on a long straight.
    fun along(at: LatLon) = points.indices.minBy { distanceM(points[it], at) }.let(sums::get)
    val grabbed = along(LatLon(from.first, from.second))
    for (i in 1 until stops.lastIndex) if (along(LatLon(stops[i]?.lat ?: continue, stops[i]?.lon ?: continue)) > grabbed) return i
    return stops.lastIndex
}

/** Remembers texts across restarts. Null removes one. */
interface Store {
    operator fun get(name: String): String?
    operator fun set(name: String, value: String?)
}

/** A good plan and when it was made. */
@Serializable
private data class SavedPlan(val atMs: Long, val response: PlanResponse, val startMs: Long = atMs, val places: List<Place?>? = null)

@Serializable
private data class SavedPlace(val atMs: Long, val place: Place)

/** The state of the app. The phone and the car screen show the same one. */
class Model(
    private val store: Store,
    private val scope: CoroutineScope,
    private val useKey: (String?) -> MapKey,
    private val locate: suspend () -> Pair<Double, Double>?,
    private val expand: (String) -> List<String>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutable = MutableStateFlow(start().copy(look = Look.entries.find { it.name == store["look"] } ?: Look.DARK, map = MapKind.entries.find { it.name == store["map"] } ?: MapKind.OSM, sound = Sound.entries.find { it.name == store["sound"] } ?: Sound.ON, location = store["location"]?.toBooleanStrictOrNull()))
    val state: StateFlow<AppState> = mutable
    private var job: Job? = null
    private var waitingShare: String? = null

    init {
        forgetOld()
    }

    /** Google's positions go after 29 days, also when nobody opens the place. Its name and a short link stay. */
    private fun forgetOld() {
        val all = read<List<SavedPlace>>("recent").orEmpty()
        if (recent().size < all.size) {
            write("recent", recent())
            set { copy(recent = recent().map { it.place }) }
        }
        // Before yabrp kept the origin, a place could be from Google. Only a pin that has its position as its name is surely not.
        val unknown = store["origins"] == null
        fun Place.kept(): Place {
            val old = if (googleMs != null) now() - googleMs > KEEP_MS else unknown && lat != null && charger == null && !OWN_PIN.matches(label)
            return if (old) copy(lat = null, lon = null, placeId = null, googleMs = googleMs ?: 0, link = link?.takeIf(ShareParser::isShort)) else this
        }
        val old = state.value
        val places = old.places.mapValues { it.value.kept() }
        val trips = old.trips.map { trip -> trip.copy(stops = trip.stops.map { it?.kept() }) }
        if (places != old.places || trips != old.trips) {
            set { copy(places = places, trips = trips) }
            write("places", places)
            write("trips", trips)
        }
        if (unknown && store["server"] != null) store["origins"] = "known"
    }

    /** Looks up the lost places again, by their link or with the search of our server, and says so. A place that is not found stays, and asks the user. */
    private suspend fun findLost() {
        forgetOld()
        val old = state.value
        val found = mutableMapOf<Place, Place>()
        for (place in (old.places.values + old.trips.flatMap { it.stops.filterNotNull() }).filter { it.lost }.distinct()) renew(place)?.let { found[place] = it }
        val lost = old.places.filterValues { it.lost && it !in found }.keys + old.trips.filter { trip -> trip.stops.any { it != null && it.lost && it !in found } }.map { it.name }
        if (found.isEmpty() && lost.isEmpty()) return
        set {
            copy(
                places = places.mapValues { found[it.value] ?: it.value }, trips = trips.map { trip -> trip.copy(stops = trip.stops.map { found[it] ?: it }) },
                notice = listOfNotNull(
                    found.values.map { it.label }.takeIf { it.isNotEmpty() }?.let { "yabrp looked up ${it.joinToString()} again, because a position from Google may stay for 29 days only. Check it on the map." },
                    lost.takeIf { it.isNotEmpty() }?.let { "yabrp had to forget the position of ${it.joinToString()}, because one from Google may stay for 29 days only, and did not find it again. Open it to search for it." },
                ).joinToString("\n"),
            )
        }
        write("places", state.value.places)
        write("trips", state.value.trips)
    }

    private suspend fun renew(place: Place): Place? {
        place.link?.let { link ->
            val at = runCatching { withContext(network) { expand(link) }.reversed().map(ShareParser::parse).firstOrNull { it.kind == ShareKind.PLACE } }.getOrNull()?.places?.singleOrNull()
            if (at?.lat != null && at.lon != null) return place.copy(lat = at.lat, lon = at.lon, googleMs = now())
        }
        if (place.label == PIN) return null
        val hit = runCatching { client().search(place.label).firstOrNull() }.getOrNull() ?: return null
        return place.copy(lat = hit.lat, lon = hit.lon, placeId = hit.placeId, googleMs = searched())
    }

    /** Our server searches with Google only when it has a key for it. */
    private fun searched() = now().takeIf { state.value.status?.sources == "google" }

    /** A place of the search, with its origin. */
    fun found(result: SearchResult) = Place(result.label, result.lat, result.lon, result.placeId, googleMs = searched())

    fun client() = store["token"].orEmpty().let { code ->
        // An answer to an old code says nothing about the new one.
        YabrpClient(store["server"].orEmpty(), code, { refused -> if (code == store["token"].orEmpty()) set { if (codeRefused == refused) this else copy(codeRefused = refused) } }) { state.value.status }
    }

    /** What the user typed once is there again. */
    val code get() = store["token"].orEmpty()

    /** The code of the server changed. Everything else stays as it is. */
    fun newCode(code: String) = work("Asking your server") {
        YabrpClient(store["server"].orEmpty(), code.trim()).status()
        store["token"] = code.trim()
        set { copy(codeRefused = false, notice = null) }
        refresh()
    }
    private fun set(change: AppState.() -> AppState) = mutable.update { it.change() }
    private inline fun <reified T> write(name: String, value: T) { store[name] = json.encodeToString(value) }
    private inline fun <reified T> read(name: String): T? = store[name]?.let { runCatching { json.decodeFromString<T>(it) }.getOrNull() }

    private fun start(): AppState {
        val server = store["server"] ?: return AppState()
        val vehicle = read<VehicleSummary>("vehicle")
        // A new trip without a plan is gone now, and the one before is this one again.
        if (store["plan"] == null) {
            store["plan"] = store[BEFORE]
            store[BEFORE] = null
        }
        val saved = read<SavedPlan>("plan")
        // The route line and shared positions come from Google, and may stay for 30 days (design P58).
        if (saved != null && now() - saved.atMs > KEEP_MS) store["plan"] = null
        val plan = saved?.response?.takeIf { store["plan"] != null }
        val state = AppState(
            screen = if (vehicle == null) Screen.CAR else Screen.HOME, server = server, connected = true, mapKey = useKey(store["key"]), vehicle = vehicle, car = savedCar(vehicle), usedCars = read<List<String>>("cars used") ?: listOfNotNull(vehicle?.id),
            preferences = read<Preferences>("preferences")?.copy(weather = null, month = null) ?: Preferences(), networks = read<Set<String>>("networks").orEmpty(), recent = recent().map { it.place },
            onlyHere = read<SavedJoin>(JOIN)?.refused.orEmpty(), places = read<Map<String, Place>>("places").orEmpty(), trips = read<List<SavedTrip>>("trips").orEmpty(), drives = read<List<DriveRecord>>("drives").orEmpty(),
            loads = read<List<Load>>("loads") ?: LOADS, loaded = store["loaded"], northUp = store["north up"] != null, autoReplan = store["auto replan"] != null, speedCameras = store["speed cameras"] != null, excluded = read<Map<String, String>>("excluded").orEmpty(),
        )
        val before = read<SavedPlan>(BEFORE)?.takeIf { now() - it.atMs <= KEEP_MS }
        if (before == null) store[BEFORE] = null
        val old = before?.takeIf { it.response.id != plan?.id }?.let { state.withPlan(it.response, it.places).run { copy(planStart = it.startMs, planned = trip) }.asOld }
        return (if (plan == null) state else state.withPlan(plan, saved.places).run { copy(planStart = saved.startMs, planned = trip) }).copy(before = old)
    }

    private fun savedCar(vehicle: VehicleSummary?) = vehicle?.let { read<CarSettings>("car ${it.id}") } ?: CarSettings()

    /** Every change of the consumption or the battery. [change] gets the settings with the time of now in them. */
    fun changeCar(change: CarSettings.() -> CarSettings) {
        val vehicle = state.value.vehicle ?: return
        val old = state.value.car
        val new = old.copy(changedMs = maxOf(now(), old.changedMs + 1)).change()
        if (new.copy(changedMs = old.changedMs) == old) return
        write("car ${vehicle.id}", new)
        set { copy(car = new) }
        syncCar()
    }

    /** After a real drive, with the numbers that its plan had. */
    fun learn(lesson: Lesson, reference: Double, batteryKwh: Double) {
        val facts = state.value.vehicle?.facts ?: return
        val factor = state.value.loadFactor
        changeCar { learn(lesson, facts, reference / factor, batteryKwh, changedMs) }
    }

    /** The phone and the web page have the same numbers, and the newest win. Without a server the phone goes on with its own. */
    private fun syncCar() {
        val vehicle = state.value.vehicle ?: return
        scope.launch {
            try {
                val facts = vehicle.facts ?: client().vehicles().find { it.id == vehicle.id }?.also { found ->
                    write("vehicle", found)
                    set { if (this.vehicle?.id == found.id) copy(vehicle = found) else this }
                }?.facts
                if (facts == null) return@launch
                val newest = client().carSettings(vehicle.id, state.value.car)
                set { if (this.vehicle?.id == vehicle.id && newest.changedMs > car.changedMs) copy(car = newest) else this }
                write("car ${vehicle.id}", state.value.car)
            } catch (_: ServerException) {
                // The next start tries again.
            }
        }
    }

    private fun recent() = read<List<SavedPlace>>("recent").orEmpty().filter { now() - it.atMs <= KEEP_MS }

    /** The form shows the trip of the plan, without the chargers that yabrp chose. */
    private fun AppState.withPlan(response: PlanResponse, saved: List<Place?>?): AppState {
        val places = saved ?: response.plan.stops.filter { it.charger == null || it.chargesNear }.map { if (it.name == HERE.label) HERE else Place(it.name, it.lat, it.lon) }
        val battery = response.plan.stops.firstOrNull()?.departurePercent?.roundToInt()
        return copy(plan = response, stops = if (places.size < 2) stops else places, battery = battery ?: this.battery)
    }

    /** One thing at a time: a new one replaces the one that runs. */
    private fun work(label: String, hint: String? = null, block: suspend () -> Unit) {
        job?.cancel()
        set { copy(busy = label, waitHint = hint, error = null, notice = null, early = null) }
        job = scope.launch {
            try {
                block()
                set { copy(busy = null) }
            } catch (e: ServerException) {
                set { copy(busy = null, error = e.message) }
            } catch (e: BadAddress) {
                set { copy(busy = null, error = e.message) }
            } catch (e: IOException) {
                set { copy(busy = null, error = "Cannot open the shared link. Check the internet connection of this phone.") }
            }
        }
    }

    /**
     * The first plan in a country can come before its chargers. Then the server says when to ask again, and yabrp waits and does that.
     * Meanwhile the screen says what the server loads.
     */
    private suspend fun planned(request: PlanRequest): PlanResponse {
        // Not a child, so that a slow answer about the loading does not hold up the plan.
        val telling = scope.launch {
            while (true) {
                delay(TELL_MS)
                val text = try { loadingText(client().status().loading) } catch (_: ServerException) { null } ?: continue
                set { if (busy == null) this else copy(waitHint = text) }
            }
        }
        try {
            var reply = client().plan(request)
            var tries = 0
            while (reply.plan.status != PlanStatus.OK && tries++ < 5) {
                delay((reply.retryAfterS ?: break).coerceIn(1, 600).seconds)
                reply = client().plan(request)
            }
            return reply
        } catch (e: ServerException) {
            if (e.code != ErrorCode.BAD_REQUEST.name) throw e
            val gone = state.value.vehicle?.name ?: throw e
            val vehicles = client().vehicles()
            if (vehicles.any { it.id == request.vehicleId }) throw e
            // An update of the server can leave out a car whose numbers were wrong.
            store["vehicle"] = null
            set { copy(screen = Screen.CAR, vehicles = vehicles, vehicle = null, car = CarSettings()) }
            throw ServerException(e.code, "The server no longer has the $gone. Choose your car.")
        } finally {
            telling.cancel()
        }
    }

    /** Asks the server how it is. A failure only shows a message. */
    fun refresh() {
        if (!state.value.connected) return
        scope.launch {
            try {
                val status = client().status()
                store["key"] = status.androidKey
                set { copy(status = status, mapKey = useKey(status.androidKey), error = null) }
                joinSaved()
                syncCar()
                findLost()
            } catch (e: ServerException) {
                set { copy(error = e.message) }
            }
        }
    }

    fun connect(address: String, code: String) = work("Connecting") {
        val urls = serverUrls(address)
        val (url, status) = try {
            urls.first().let { it to YabrpClient(it, code.trim()).status() }
        } catch (e: ServerException) {
            // A refused code means that the server is there.
            if (urls.size == 1 || e.code != "UNREACHABLE" && e.code != "NOT_YABRP") throw e
            try {
                urls.last().let { it to YabrpClient(it, code.trim()).status() }
            } catch (_: ServerException) {
                throw e
            }
        }
        val client = YabrpClient(url, code.trim())
        val vehicles = client.vehicles()
        val vehicle = read<VehicleSummary>("vehicle")?.let { old -> vehicles.find { it.id == old.id } }
        store["server"] = url
        store["origins"] = "known"
        store["token"] = code.trim()
        store["key"] = status.androidKey
        if (vehicle == null) store["vehicle"] = null
        set { copy(screen = Screen.CAR, server = url, connected = true, codeRefused = false, status = status, mapKey = useKey(status.androidKey), vehicles = vehicles, vehicle = vehicle) }
        joinSaved()
    }

    fun setLook(look: Look) {
        store["look"] = look.name
        set { copy(look = look) }
    }

    fun setMap(map: MapKind) {
        store["map"] = map.name
        set { copy(map = map) }
    }

    fun openSetup() = set { copy(screen = Screen.SETUP, error = null, notice = null) }

    fun openCars() {
        set { copy(screen = Screen.CAR) }
        loadCars()
    }

    fun loadCars() {
        if (state.value.vehicles.isEmpty()) work("Loading cars") {
            val vehicles = client().vehicles()
            set { copy(vehicles = vehicles, vehicle = vehicles.find { it.id == vehicle?.id } ?: vehicle) }
        }
    }

    fun chooseCar(vehicle: VehicleSummary) {
        store["vehicle"] = json.encodeToString(vehicle)
        val used = (listOf(vehicle.id) + state.value.usedCars).distinct().take(MOST_USED)
        store["cars used"] = json.encodeToString(used)
        // In the settings, the user stays where they are.
        set { copy(screen = if (screen == Screen.CAR) Screen.HOME else screen, vehicle = vehicle, car = savedCar(vehicle), usedCars = used, error = null) }
        syncCar()
        waitingShare?.let { waitingShare = null; share(it) }
    }

    /** Makes an own car, or changes the one with [vehicleId], and chooses it. */
    fun saveCar(vehicleId: String?, numbers: CarNumbers, done: () -> Unit) = work("Saving the car") {
        val car = if (vehicleId == null) client().addCar(numbers) else client().changeCar(vehicleId, numbers)
        val vehicles = client().vehicles()
        set { copy(vehicles = vehicles) }
        chooseCar(car)
        done()
    }

    /** Old plans keep a copy of the car on the server. */
    fun deleteCar(vehicleId: String, done: () -> Unit) = work("Deleting the car") {
        client().deleteCar(vehicleId)
        val vehicles = client().vehicles()
        store["car $vehicleId"] = null
        if (state.value.vehicle?.id == vehicleId) store["vehicle"] = null
        set { if (vehicle?.id == vehicleId) copy(vehicles = vehicles, vehicle = null, car = CarSettings()) else copy(vehicles = vehicles) }
        done()
    }

    fun openForm() = set { copy(screen = Screen.FORM, error = null, notice = null) }

    /** What this search page found, so that no text goes out twice. */
    private val answers = mutableMapOf<String, List<SearchResult>>()

    fun openSearch(index: Int, begins: Boolean = false) {
        answers.clear()
        set { copy(screen = Screen.SEARCH, searchFrom = screen, searchFor = index, begins = begins, searchText = "", results = null, error = null, notice = null) }
    }

    /** "Where to?": the place that the user chooses begins a new trip. Until then the old one stays as it is. */
    fun openNewTrip() = openSearch(state.value.stops.lastIndex, begins = true)

    /** To a saved place from here. */
    fun goTo(place: Place) {
        openNewTrip()
        pick(place)
    }

    /**
     * Every new trip begins here, with nothing of the one before: no stops, times, weather to try, speed limit or plan. That one stays on
     * the first screen. A trip that only was chosen, without stops and never planned, does not push a better one out, and neither does one
     * whose plan failed. The same places again keep their plan until the new one is there.
     */
    private fun begin(stops: List<Place?>) {
        val now = state.value
        val same = now.stops == stops
        val old = now.asOld?.takeIf { !same && (it.plan?.plan?.status == PlanStatus.OK || it.plan == null && it.stops.size > 2 || now.before == null) }
        if (old != null) store[BEFORE] = if (old.plan != null) store["plan"] else null
        // Else it would be there twice after a new start, and this one old: a new plan of a drive goes to the one before.
        if (!same) store["plan"] = null
        set {
            copy(
                screen = Screen.FORM, begins = false, before = old ?: before, stops = stops, leaveAt = null, tripArrival = null, tripWeather = null, tripSpeed = null,
                plan = plan.takeIf { same }, planned = planned.takeIf { same }, shown = 0, chosenStop = 0, error = null, notice = null,
            )
        }
    }

    /** The trip before and this one change places. */
    fun openBefore() {
        val now = state.value
        val old = now.before ?: return
        job?.cancel()
        val kept = store[BEFORE]
        store[BEFORE] = if (now.plan != null) store["plan"] else null
        if (old.plan != null && kept != null) store["plan"] = kept
        set {
            copy(
                busy = null, before = asOld, stops = old.stops, leaveAt = old.leaveAt, tripArrival = old.arrival, tripWeather = old.weather, tripSpeed = old.speed,
                plan = old.plan, planStart = old.planStart, planned = old.planned, shown = 0,
            )
        }
        goOnWithTrip()
    }

    /** Its plan, or the trip when something changed since. */
    fun goOnWithTrip() = if (state.value.run { plan != null && !changed }) openPlan() else openForm()

    /** Each change of the search field. What was found for another text goes away at once, or a tap would take it. */
    fun type(text: String) {
        val typed = text.trim()
        if (typed == state.value.searchText) return
        job?.cancel()
        set { copy(searchText = typed, results = answers[typed], busy = null, error = null, notice = null) }
    }

    fun search(text: String) {
        type(text)
        val typed = text.trim()
        if (typed.isEmpty() || state.value.run { results != null || busy == SEARCHING }) return
        work(SEARCHING) {
            val results = client().search(typed)
            answers[typed] = results
            set { copy(results = results) }
        }
    }

    /**
     * The address text of Google's search may not appear next to a map, so the stop keeps the typed text (design F11). Other results have
     * their own name, because the typed text can be only its first letters.
     */
    fun pick(result: SearchResult) {
        val name = result.label.substringBefore(',').takeIf { result.placeId == null && it.isNotBlank() } ?: state.value.searchText.replaceFirstChar { it.uppercase() }
        val place = Place(name, result.lat, result.lon, result.placeId, googleMs = searched())
        // Positions come from Google, and may stay for 30 days (design P58).
        val recent = (listOf(SavedPlace(now(), place)) + recent().filter { it.place.label != place.label }).take(6)
        write("recent", recent)
        set { copy(recent = recent.map { it.place }) }
        put(place)
    }

    /** A lost position is searched by its name, and the user chooses. */
    fun pick(place: Place) = if (place.lost) search(place.label) else put(place)

    private fun put(place: Place) {
        job?.cancel()
        set { copy(busy = null) }
        if (state.value.begins) return begin(listOf(HERE, place))
        set { copy(screen = Screen.FORM, error = null, notice = null, stops = stops.mapIndexed { i, old -> if (i == searchFor) place else old }) }
    }

    fun addStop() {
        val stops = state.value.stops
        if (stops.size >= PlanRequest.MAX_USER_STOPS + 2) return set { copy(error = "A trip can have at most ${PlanRequest.MAX_USER_STOPS} stops.") }
        set { copy(stops = stops.dropLast(1) + null + stops.last()) }
        openSearch(stops.lastIndex)
    }

    fun removeStop(index: Int) = set { if (index in 1 until stops.lastIndex) copy(stops = stops.filterIndexed { i, _ -> i != index }) else this }

    fun moveStop(from: Int, to: Int) = set { if (from in stops.indices && to in stops.indices) copy(stops = stops.toMutableList().apply { add(to, removeAt(from)) }) else this }

    fun reverse() = set { copy(stops = stops.reversed()) }

    fun setLeaveAt(time: Long?) = set { copy(leaveAt = time, tripArrival = tripArrival.takeIf { time == null }) }

    fun setArriveBy(time: Long?) = set { copy(tripArrival = time?.let { stops.lastOrNull() to it }, leaveAt = leaveAt.takeIf { time == null }) }

    fun prefer(change: Preferences.() -> Preferences) {
        set { copy(preferences = preferences.change()) }
        // Only what differs from the defaults is written, so a new default reaches everybody who never chose one.
        write("preferences", state.value.preferences)
    }

    /** [good] true prefers the network, false avoids it, null has no opinion. */
    fun setNetwork(name: String, good: Boolean?, favorite: Boolean = false) {
        fun Set<String>.without() = filterNot { it.equals(name, ignoreCase = true) }.toSet()
        prefer {
            copy(
                preferredNetworks = preferredNetworks.without() + setOfNotNull(name.takeIf { good == true && !favorite }),
                favoriteNetworks = favoriteNetworks.without() + setOfNotNull(name.takeIf { favorite }),
                avoidedNetworks = avoidedNetworks.without() + setOfNotNull(name.takeIf { good == false }),
            )
        }
        remember(listOf(name))
    }

    private fun remember(names: List<String>) {
        val all = (state.value.networks + names).distinctBy { it.lowercase() }.sortedBy { it.lowercase() }.toSet()
        if (all == state.value.networks) return
        write("networks", all)
        set { copy(networks = all) }
    }

    fun setBattery(percent: Int) = set { copy(battery = percent.coerceIn(0, 100), batteryTyped = true) }

    fun carBattery(value: CarBattery) = set { copy(carBattery = value, battery = if (batteryTyped) battery else value.percent.roundToInt()) }

    /** The estimate of a running drive, or null when it cannot be true any more: at a charge stop, or after the drive. A value read from the car stays. */
    fun carEstimate(percent: Double?) {
        if (percent != null) return carBattery(CarBattery(percent, live = false, atMs = now()))
        if (state.value.carBattery?.live == false) set { copy(carBattery = null) }
    }

    fun useCarBattery() = set { copy(batteryTyped = false, battery = carBattery?.percent?.roundToInt() ?: battery) }

    /** The position of the phone, for a list of what is near. */
    suspend fun here() = locate()

    /** A search that comes from another app. */
    fun ask(words: String) {
        if (state.value.vehicle == null) return
        openNewTrip()
        search(words)
    }

    /** Goes there from here, with one tap in the car. */
    fun planTo(place: Place, early: Boolean = false) = planTrip(listOf(HERE, place), early)

    /** [early]: for the car, which shows the road and a first charger before the plan is there. */
    fun planTrip(stops: List<Place?>, early: Boolean = false) {
        cancel()
        begin(stops)
        stops.firstOrNull { it?.lost == true }?.let { lost ->
            return set { copy(error = "yabrp had to forget the position of ${lost.label}, because one from Google may stay for 29 days only. Search for it again.") }
        }
        plan(early)
    }

    fun plan(early: Boolean = false) {
        val now = state.value
        val vehicle = now.vehicle ?: return
        if (!now.canPlan) return
        work("Planning your trip", SLOW) {
            val here = if (HERE !in now.stops) null else locate()
            if (HERE in now.stops && here == null) {
                return@work set { copy(error = "yabrp does not know where you are. Switch on location for yabrp, or search for the start.") }
            }
            val last = now.stops.lastIndex
            val stops = now.stops.filterNotNull().mapIndexed { i, it ->
                val wish = it.wish.takeIf { _ -> i in 1 until last } ?: StopWish()
                Stop(
                    it.lat ?: here!!.first, it.lon ?: here!!.second, it.label, it.placeId, chargeHere = it.charger != null && i in 1 until last,
                    wish.arrive?.toDouble(), wish.chargeTo?.toDouble(), wish.leaveAt?.let(Instant::fromEpochMilliseconds), wish.stay?.toDouble(), wish.chargeNear, wish.stayCharge,
                )
            }
            val request = PlanRequest(stops, now.battery.toDouble(), vehicle.id, departure(now), now.wishes.run { if (now.stops.last()?.charger != null) lowest() else this }, now.carValues, now.arriveBy?.let(Instant::fromEpochMilliseconds))
            coroutineScope {
                // A road costs money with Google.
                val ahead = if (early && now.status?.sources.let { it != null && it != "google" }) launch { lookAhead(request, vehicle) } else null
                show(now, planned(request))
                ahead?.cancel()
            }
        }
    }

    /** Quiet, as [loadRoad]: without it the car only has the seconds. The chargers are asked for only as far as the battery lasts. */
    private suspend fun lookAhead(request: PlanRequest, vehicle: VehicleSummary) {
        val wishes = request.preferences
        val road = try {
            client().road(RoadRequest(request.stops.map { Position(it.lat, it.lon) }, wishes.avoidTolls, wishes.avoidHighways, wishes.avoidFerries))
        } catch (_: ServerException) { return }
        val line = decodePolyline(road.polyline)
        set { copy(early = Early(line, road.distanceM, road.minutes)) }
        val reach = reachM(request.startBatteryPercent, wishes.minArrivalChargerPercent, request.car, vehicle.facts) ?: return
        if ((reachM(request.startBatteryPercent, wishes.minArrivalDestinationPercent, request.car, vehicle.facts) ?: 0.0) >= road.distanceM) return set { copy(early = early?.copy(noCharge = true)) }
        val found = try {
            client().chargers(ChargerSearch(vehicle.id, encodePolyline(spaced(line.part(0.0, reach), 200.0).map { it.latLon }), minKw = maxOf(wishes.minChargerKw, FAST_KW)))
        } catch (_: ServerException) { return }
        val allowed = found.filter { it.charger.id !in wishes.excludedChargers && it.charger.network !in wishes.avoidedNetworks }
        set { copy(early = early?.copy(charger = firstCharger(allowed, reach))) }
    }

    /** Who drives to a charger may have less left than the usual minimum. The road to it must not fail because of that. */
    private fun Preferences.lowest() = copy(minArrivalChargerPercent = minOf(minArrivalChargerPercent, LOWEST), minArrivalDestinationPercent = minOf(minArrivalDestinationPercent, LOWEST))

    /** Plans again with the chargers of an alternative fixed, so its numbers are checked like those of any plan. */
    fun useAlternative(index: Int) {
        val now = state.value
        val vehicle = now.vehicle ?: return
        val plan = now.plan?.plan ?: return
        val stops = plan.alternatives.getOrNull(index)?.stops ?: return
        val ferry = stops.any { it.ferries.isNotEmpty() }
        // Otherwise the server takes the ferry again, because it is faster.
        val dry = !ferry && plan.stops.any { it.ferries.isNotEmpty() }
        work("Checking this plan", SLOW) {
            val request = PlanRequest(
                stops.mapIndexed { i, it ->
                    val place = now.placeOf(i)?.let { at -> now.stops[at] }
                    val wish = place?.wish?.takeIf { i in 1 until stops.lastIndex } ?: StopWish()
                    // The place itself, and the charger near it that this plan used.
                    val near = it.charger?.takeIf { _ -> it.chargesNear }
                    Stop(
                        place?.lat?.takeIf { near != null } ?: it.lat, place?.lon?.takeIf { near != null } ?: it.lon, it.name, chargeHere = it.charger != null && near == null,
                        minArrivalPercent = wish.arrive?.toDouble(), chargeToPercent = wish.chargeTo?.toDouble(),
                        leaveAt = wish.leaveAt?.let(Instant::fromEpochMilliseconds), stayMinutes = wish.stay?.toDouble(),
                        chargeNear = near?.let { c -> ChargeNear(c.id, c.plug) } ?: wish.chargeNear, stayCharge = wish.stayCharge,
                    )
                },
                stops.first().departurePercent ?: now.battery.toDouble(),
                vehicle.id, departure(now), now.wishes.run { if (dry) copy(avoidFerries = true) else this }, now.carValues,
            )
            val response = planned(request)
            val problem = problem(response.plan)
            when {
                problem != null -> set { copy(error = "This way does not work now. ${problem.second}") }
                // The server cannot be told to take a ferry, only to avoid it.
                ferry && response.plan.stops.none { it.ferries.isNotEmpty() } -> set { copy(error = "The server plans the road without the ferry, because it is faster. This plan stays as it is.") }
                else -> show(now, response)
            }
        }
    }

    /** A new plan for the trip that runs, which had the plan [id]. The screen stays, and so does another trip that is on it. */
    fun replace(response: PlanResponse, id: String? = state.value.plan?.id) {
        val now = state.value
        if (now.plan?.id == id) {
            write("plan", SavedPlan(now(), response, now(), now.stops))
            set { copy(plan = response, planStart = now(), shown = 0) }
        } else if (id != null && now.before?.plan?.id == id) {
            write(BEFORE, SavedPlan(now(), response, now(), now.before.stops))
            set { copy(before = before?.copy(plan = response, planStart = now())) }
        }
    }

    /** A time that has passed means now. */
    private fun departure(state: AppState) = state.leaveAt?.takeIf { it > now() }?.let(Instant::fromEpochMilliseconds)

    private fun show(asked: AppState, answer: PlanResponse) {
        // The places between start and destination without a charger are the stops of the plan, in their order.
        val mine = asked.stops.drop(1).dropLast(1).filterNotNull().filter { it.charger == null }
        val response = answer.withMeals(keys(mine.map { it.label }).filterIndexed { i, _ -> mine[i].meal }.toSet())
        val start = response.plan.leaveAt?.toEpochMilliseconds() ?: departure(asked)?.toEpochMilliseconds() ?: now()
        if (response.plan.status == PlanStatus.OK) write("plan", SavedPlan(now(), response, start, asked.stops))
        remember((listOf(response.plan.stops) + response.plan.alternatives.map { it.stops }).flatten().mapNotNull { it.charger?.network })
        set { copy(screen = Screen.PLAN, plan = response, planStart = start, planned = asked.trip, shown = 0) }
    }

    fun openPlan() = set { if (plan == null) this else copy(screen = Screen.PLAN, error = null, notice = null) }

    fun showPlan(index: Int) = set { copy(shown = index.coerceIn(0, plan?.plan?.alternatives?.size ?: 0)) }

    /** [of] is the plan of the running drive, when the stop is one of it. */
    fun openStop(index: Int, of: PlanResponse? = null) = set { copy(screen = Screen.STOP, chosenStop = index.coerceIn(0, ((of?.plan?.stops ?: shownStops).size - 1).coerceAtLeast(0)), stopFrom = if (screen == Screen.STOP) stopFrom else screen) }

    fun openAlternatives() = set { copy(screen = Screen.ALTERNATIVES, shownBefore = shown, error = null) }

    /** The driver takes the way that is shown. Another one than the best is worked out in full first. */
    fun useShown() = state.value.shown.let { if (it == 0) openPlan() else useAlternative(it - 1) }

    // ---- One stop

    /** Changes what the user wants at the stop [index] of the shown plan. A charger that the planner chose becomes a stop of the trip, as long as there is a wish for it. */
    fun wish(index: Int, change: StopWish.() -> StopWish) = set {
        val stop = shownStops.getOrNull(index) ?: return@set this
        val at = placeOf(index)
        val place = at?.let { stops[it] } ?: Place(stop.name, stop.lat, stop.lon, charger = stop.charger)
        val new = place.copy(wish = place.wish.change())
        when {
            at == null -> copy(stops = stops.toMutableList().apply { add(slot(index), new) })
            new.wish.empty && stop.kind == StopKind.CHARGER -> copy(stops = stops.filterIndexed { i, _ -> i != at })
            else -> copy(stops = stops.mapIndexed { i, old -> if (i == at) new else old })
        }
    }

    /** One tap on "100% here saves a stop", for this stop only, and the trip is planned with it. */
    fun takeHint(index: Int, hint: StayHint) {
        // Without a stay the charge is the stay, and the server says how long.
        wish(index) { if (hint.stayMinutes == null) copy(chargeTo = hint.chargeToPercent.roundToInt()) else staying(StayCharge.ALWAYS, state.value.staying.usual) }
        plan()
    }

    /** A stop of its own at the place to eat beside the charger of stop [index], for [minutes]. The car charges at that charger meanwhile. */
    fun eatNear(index: Int, food: Amenity, minutes: Int) = set {
        val charger = shownStops.getOrNull(index)?.charger ?: return@set this
        val place = Place(food.name ?: "Food", food.lat ?: return@set this, food.lon, wish = StopWish(stay = minutes, chargeNear = ChargeNear(charger.id, charger.plug)), meal = true)
        val at = placeOf(index)
        copy(stops = stops.toMutableList().apply { if (at != null) set(at, place) else add(slot(index), place) })
    }

    /** The same for the place [at] of the trip, before there is a plan. */
    fun wishAt(at: Int, change: StopWish.() -> StopWish) = set { copy(stops = stops.mapIndexed { i, place -> if (i == at) place?.copy(wish = place.wish.change()) else place }) }

    /** No plan uses this charger any more. */
    fun exclude(charger: PlanCharger) {
        set { copy(excluded = excluded + (charger.id to listOfNotNull(charger.network, charger.name).distinct().joinToString(", ")), stops = stops.filterNot { it?.charger?.id == charger.id }) }
        write("excluded", state.value.excluded)
        prefer { copy(excludedChargers = excludedChargers + charger.id) }
    }

    fun allow(id: String) {
        set { copy(excluded = excluded - id) }
        write("excluded", state.value.excluded)
        prefer { copy(excludedChargers = excludedChargers - id) }
    }

    /** One tap leaves it out, the next one takes it back. */
    fun toggleExclude(charger: PlanCharger) = if (charger.id in state.value.excluded) allow(charger.id) else exclude(charger)

    /** The places for [text], as the search of a trip finds them. */
    fun findToExclude(text: String) {
        if (text.isBlank()) return
        set { copy(excludeFind = ExcludeFind(text)) }
        scope.launch {
            // Only the answer for the last search counts, also when it failed.
            val found = try { client().search(text.trim()) } catch (e: ServerException) { return@launch set { copy(excludeFind = excludeFind?.takeIf { it.text == text }?.copy(problem = e.message) ?: excludeFind) } }
            set { copy(excludeFind = excludeFind?.takeIf { it.text == text }?.copy(places = found) ?: excludeFind) }
        }
    }

    fun closeExcludeFind() = set { copy(excludeFind = null) }

    // ---- Chargers in a list

    fun openAlong(of: PlanResponse? = null) = find(Finder("Chargers along the road", of?.let { decodePolyline(it.plan.polyline) } ?: road(), ALONG_M))

    fun openNear(place: Place, excluding: Boolean = false, after: Int? = null) {
        find(Finder(if (excluding) "Chargers near ${place.label.substringBefore(',')}" else "Chargers nearby", listOf((place.lat ?: return) to (place.lon ?: return)), NEAR_M, minKw = 0, excluding = excluding, after = after))
    }

    /** A tap on a card or on its pin. */
    fun chooseFound(id: String?) = set { copy(finder = finder?.copy(chosen = id)) }

    fun backedToExcluded() = set { copy(backToExcluded = false) }

    fun openReplace(index: Int) {
        val stop = state.value.shownStops.getOrNull(index) ?: return
        find(Finder("Another charger", listOf(stop.lat to stop.lon), REPLACE_M, replaces = index))
    }

    private fun road() = state.value.run { decodePolyline(alternative?.polyline ?: plan?.plan?.polyline.orEmpty()) }

    private fun find(finder: Finder) {
        // Near a place of the first screen, a charger is where the new trip goes.
        set { copy(screen = Screen.CHARGERS, finder = finder, finderFrom = if (screen == Screen.CHARGERS) finderFrom else screen, begins = begins && screen == Screen.SPOT, error = null) }
        look()
    }

    fun findAtLeast(kw: Int) {
        set { copy(finder = finder?.copy(minKw = kw)) }
        look()
    }

    private fun look() {
        val finder = state.value.finder ?: return
        val vehicle = state.value.vehicle ?: return
        set { copy(finder = finder.copy(found = null)) }
        val now = finder.replaces?.let { state.value.shownStops.getOrNull(it)?.charger?.id }
        work("Looking for chargers") {
            val found = client().chargers(ChargerSearch(vehicle.id, encodePolyline(spaced(finder.line, 200.0).map { LatLon(it.first, it.second) }), finder.withinM, finder.minKw.toDouble(), unknownPower = finder.excluding)).filter { it.charger.id != now }
            set { if (this.finder?.title == finder.title) copy(finder = this.finder.copy(found = if (finder.line.size == 1) found.sortedBy { it.besideM } else found)) else this }
        }
    }

    /** Takes a charger of the list into the trip: in the place of another one, or where the road passes it. */
    fun take(found: FoundCharger) {
        val place = Place(found.charger.name, found.lat, found.lon, charger = found.charger)
        if (state.value.begins) begin(listOf(HERE, place)) else set { taking(found, place) }
    }

    private fun AppState.taking(found: FoundCharger, place: Place): AppState {
        val replaces = finder?.replaces
        val at = replaces?.let(::placeOf)
        val slot = replaces?.let(::slot) ?: along(this, found)
        return copy(
            screen = if (plan == null) Screen.FORM else Screen.PLAN, error = null, shown = if (plan == null) shown else 0,
            stops = stops.filterNot { it?.charger?.id == found.charger.id }.toMutableList().apply { if (at != null) set(at.coerceAtMost(lastIndex), place) else add(slot.coerceIn(1, lastIndex.coerceAtLeast(1)), place) },
        )
    }

    /** The place in the trip for something beside the road: before the first stop that comes later. */
    private fun along(state: AppState, found: FoundCharger): Int {
        var passed = 0.0
        val later = state.shownStops.indexOfFirst { passed += it.distanceM; passed > found.alongM }
        state.finder?.after?.let { return it + 1 }
        return if (later < 1 || state.finder?.line?.size == 1) state.stops.lastIndex else state.slot(later)
    }

    // ---- The road before the plan

    /** Quiet: without it the trip page only has no line. */
    suspend fun loadRoad(wish: RoadRequest) {
        if (state.value.road?.asked == wish) return
        val reply = try { client().road(wish) } catch (_: ServerException) { return }
        set { if (roadWish == wish) copy(road = Road(wish, decodePolyline(reply.polyline), reply.distanceM, reply.minutes, reply.others)) else this }
    }

    /** The estimates whose road was asked for, with the plan. Each is asked for once, also when no answer came. */
    private val waysAsked = mutableSetOf<Pair<String, Int>>()

    /**
     * Quiet: the road of the estimate on the screen. It goes on when the user looks at the next one, so that coming back needs no second
     * call. Time and battery stay estimates.
     */
    fun loadWay(wish: RoadRequest) {
        val (id, shown) = state.value.run { (plan?.id ?: return) to shown }
        val way = state.value.alternative ?: return
        if (state.value.wayWish != wish || !waysAsked.add(id to shown)) return
        scope.launch {
            val reply = try { client().road(wish) } catch (_: ServerException) { return@launch }
            // This call cannot name a long ferry, so the road can be the one around the sea.
            if (way.stops.any { it.ferries.isNotEmpty() } && reply.distanceM / way.totals.distanceM !in 0.9..1.1) return@launch
            set {
                val now = plan?.takeIf { it.id == id } ?: return@set this
                copy(plan = now.copy(plan = now.plan.copy(alternatives = now.plan.alternatives.mapIndexed { i, it -> if (i == shown - 1) it.copy(polyline = reply.polyline) else it })))
            }
        }
    }

    /** The user pulled the road of [line] from one place to another, so the trip gets a stop there, between the right two others. */
    fun dragRoad(line: List<Pair<Double, Double>>, from: Pair<Double, Double>, to: Pair<Double, Double>) {
        val at = gap(line, state.value.stops, from)
        over(to) { place -> add(at, place) }
    }

    /** Another good road: the trip gets a stop on it. */
    fun takeRoad(other: OtherRoad) = over(other.via.lat to other.via.lon) { place -> add(1, place) }

    private fun over(to: Pair<Double, Double>, put: MutableList<Place?>.(Place) -> Unit) {
        val place = Place("Via %.3f %.3f".format(java.util.Locale.ROOT, to.first, to.second), to.first, to.second)
        set { copy(screen = Screen.FORM, error = null, notice = null, stops = stops.toMutableList().apply { put(place) }) }
        scope.launch {
            val name = runCatching { client().at(Position(to.first, to.second)) }.getOrNull()?.label ?: return@launch
            set { copy(stops = stops.map { if (it == place) place.copy(label = "Via $name") else it }) }
        }
    }

    // ---- A place on the map

    fun openSpot(lat: Double, lon: Double) {
        val place = Place("%.4f %.4f".format(java.util.Locale.ROOT, lat, lon), lat, lon)
        set { copy(screen = Screen.SPOT, spot = place, spotFrom = if (screen == Screen.SPOT) spotFrom else screen, begins = screen == Screen.HOME || begins && (screen == Screen.SPOT || screen == Screen.CHARGERS), error = null) }
        scope.launch {
            // Without a name the position stays.
            val name = runCatching { client().at(Position(lat, lon)) }.getOrNull()?.label ?: return@launch
            set { if (spot == place) copy(spot = place.copy(label = name)) else this }
        }
    }

    /** A result of the search. */
    fun openSpot(result: SearchResult) = set {
        copy(screen = Screen.SPOT, spot = found(result), spotFrom = Screen.SEARCH, error = null)
    }

    /** Goes there. With a trip on the screen it becomes a stop of it. */
    fun useSpot(asStop: Boolean) {
        val place = state.value.spot ?: return
        if (state.value.begins) begin(listOf(HERE, place))
        else if (!asStop) set { copy(screen = Screen.FORM, stops = stops.dropLast(1) + place) }
        else set { copy(screen = if (plan == null) Screen.FORM else Screen.PLAN, shown = 0, stops = stops.toMutableList().apply { add(slotFor(this@set, place), place) }) }
    }

    private fun slotFor(state: AppState, place: Place): Int {
        val line = road()
        if (line.size < 2) return state.stops.lastIndex
        val points = line.map { LatLon(it.first, it.second) }
        val spot = points.nearest(LatLon(place.lat!!, place.lon!!))
        val along = points.take(spot.index + 1).zipWithNext(::distanceM).sum()
        var passed = 0.0
        val later = state.shownStops.indexOfFirst { passed += it.distanceM; passed > along }
        return if (later < 1) state.stops.lastIndex else state.slot(later)
    }

    // ---- Saved places and trips

    fun savePlace(name: String, place: Place) {
        set { copy(places = places + (name to place.copy(wish = StopWish()))) }
        write("places", state.value.places)
        changedSaved("places", name)
    }

    fun forgetPlace(name: String) {
        set { copy(places = places - name) }
        write("places", state.value.places)
        changedSaved("places", name)
    }

    fun saveTrip() {
        val now = state.value
        val name = "${cut(now.stops.first()?.label?.substringBefore(',').orEmpty(), 28)} to ${cut(now.stops.last()?.label?.substringBefore(',').orEmpty(), 28)}"
        set { copy(trips = listOf(SavedTrip(name, stops)) + trips.filter { it.name != name }) }
        write("trips", state.value.trips)
        changedSaved("trips", name)
    }

    /** It waits for the next join with the server, which is now when the server can. */
    private fun changedSaved(kind: String, name: String) {
        val join = read<SavedJoin>(JOIN) ?: SavedJoin()
        val key = savedKey(kind, name)
        write(JOIN, join.copy(waiting = join.waiting + key, raw = join.raw - key, refused = join.refused - key))
        set { copy(onlyHere = onlyHere - key) }
        touched += key
        joinSaved()
    }

    private var joining = false

    /** Saved entries that changed during a join. They wait for the next one. */
    private val touched = mutableSetOf<String>()

    /**
     * Brings the saved places and trips together with the server's, by the rules of SavedRules: only when one side changed, which the head
     * of the status tells. An older server keeps none, and a call that fails leaves everything on the phone for the next time.
     */
    fun joinSaved() {
        val head = state.value.status?.savedHead ?: return
        if (joining) return
        val old = read<SavedJoin>(JOIN) ?: SavedJoin()
        if (old.head == head && old.waiting.isEmpty()) return
        joining = true
        scope.launch {
            var ask = emptySet<String>()
            // The second round sends what the server asks for, at most once.
            for (round in 1..2) {
                touched.clear()
                val join = read<SavedJoin>(JOIN) ?: SavedJoin()
                val sync = outgoing(state.value, join, ask)
                val reply = try {
                    client().syncSaved(sync)
                } catch (_: ServerException) {
                    break
                }
                val (merged, next) = taking(state.value, read<SavedJoin>(JOIN) ?: join, reply, sync, touched.toSet())
                set { copy(places = merged.places, trips = merged.trips, onlyHere = next.refused, status = status?.copy(savedHead = reply.head)) }
                write("places", state.value.places)
                write("trips", state.value.trips)
                write(JOIN, next)
                ask = reply.ask.map { savedKey(it.kind, it.name) }.toSet()
                if (ask.isEmpty()) break
            }
            joining = false
            forgetOld()
            if (touched.isNotEmpty()) joinSaved()
        }
    }

    /** Plans this trip again with a maximum speed, or without one. The settings stay. */
    fun tripSpeed(kmh: Int?) {
        set { copy(tripSpeed = kmh?.let { TripSpeed(stops.lastOrNull(), it) }) }
        plan()
    }

    /** Weather to try on this trip. Both null is the forecast. */
    fun tripWeather(fixed: FixedWeather?, month: Int?) = set { copy(tripWeather = if (fixed == null && month == null) null else TripWeather(stops.lastOrNull(), fixed, month)) }

    /** The plan on the screen is for trying. A drive needs it with the forecast. */
    fun planWithForecast() {
        tripWeather(null, null)
        plan()
    }

    /** Null is the bare car. */
    fun load(name: String?) {
        set { copy(loaded = name) }
        store["loaded"] = name
    }

    fun changeLoad(load: Load) {
        set { copy(loads = if (loads.any { it.name == load.name }) loads.map { if (it.name == load.name) load else it } else loads + load) }
        write("loads", state.value.loads)
    }

    fun forgetLoad(name: String) {
        set { copy(loads = loads.filter { it.name != name }) }
        write("loads", state.value.loads)
        if (state.value.loaded == name) load(null)
    }

    fun keepDrive(record: DriveRecord) = drives(listOf(record) + state.value.drives)

    fun forgetDrive(record: DriveRecord) = drives(state.value.drives - record)

    private fun drives(all: List<DriveRecord>) {
        set { copy(drives = all.take(MOST_DRIVES)) }
        write("drives", state.value.drives)
    }

    fun forgetTrip(name: String) {
        set { copy(trips = trips.filter { it.name != name }) }
        write("trips", state.value.trips)
        changedSaved("trips", name)
    }

    /** Lost positions are looked up when the server answers. Until then the trip has a gap, and Plan asks for the place. */
    fun openTrip(trip: SavedTrip) {
        // A plan on its way would land on this trip.
        cancel()
        begin(trip.stops)
    }

    fun loadNetworks() {
        if (state.value.known.isEmpty()) scope.launch { runCatching { client().networks() }.onSuccess { set { copy(known = it) } } }
    }

    fun setAutoReplan(on: Boolean) {
        store["auto replan"] = "yes".takeIf { on }
        set { copy(autoReplan = on) }
    }

    fun setSpeedCameras(on: Boolean) {
        store["speed cameras"] = "yes".takeIf { on }
        set { copy(speedCameras = on) }
    }

    fun setNorthUp(on: Boolean) {
        store["north up"] = "yes".takeIf { on }
        set { copy(northUp = on) }
    }

    fun filter(change: Finder.() -> Finder) = set { copy(finder = finder?.change()) }

    fun setSound(sound: Sound) {
        store["sound"] = sound.name
        set { copy(sound = sound) }
    }

    /** No ends a running drive, see Driving. */
    fun setLocation(allowed: Boolean) {
        store["location"] = allowed.toString()
        set { copy(location = allowed) }
    }

    fun openNavigation() = set { copy(screen = Screen.NAVIGATION) }

    fun cancel() {
        job?.cancel()
        set { copy(busy = null) }
    }

    /** False when there is nothing to go back to, so the app closes. */
    fun back(): Boolean {
        cancel()
        val now = state.value
        val to = when (now.screen) {
            Screen.HOME -> return false
            Screen.SETUP -> if (now.connected) if (now.vehicle == null) Screen.CAR else Screen.HOME else return false
            Screen.CAR -> if (now.vehicle == null) Screen.SETUP else Screen.HOME
            Screen.FORM -> Screen.HOME
            // From the home screen the search is the first step, so there is no trip to go back to.
            Screen.SEARCH -> if (now.begins) now.searchFrom.takeUnless { it == Screen.SEARCH } ?: Screen.HOME else if (now.searchFrom == Screen.NAVIGATION) Screen.NAVIGATION else if (now.stops.last() == null && now.stops.size == 2) Screen.HOME else Screen.FORM
            Screen.PLAN -> Screen.FORM
            Screen.STOP -> now.stopFrom
            Screen.CHARGERS -> now.finderFrom
            Screen.SPOT -> now.spotFrom
            Screen.ALTERNATIVES -> Screen.PLAN
            // The driver can have begun another trip meanwhile.
            Screen.NAVIGATION -> if (now.plan == null) Screen.FORM else Screen.PLAN
        }
        // A stop that was added but never chosen goes away again.
        val stops = now.stops.filterIndexed { i, place -> place != null || i == 0 || i == now.stops.lastIndex }
        set { copy(screen = to, stops = stops, shown = if (now.screen == Screen.ALTERNATIVES) shownBefore else shown, error = null, notice = null, backToExcluded = now.screen == Screen.CHARGERS && now.finder?.excluding == true) }
        return true
    }

    /** A text from the share menu, normally with a Google Maps link in it. */
    fun share(text: String) {
        if (!state.value.connected || state.value.vehicle == null) {
            waitingShare = text
            return
        }
        if (hasTrip(text)) {
            val trip = readTrip(text) ?: return set { copy(screen = Screen.FORM, error = "This link has no whole trip in it. Ask for a new one.") }
            cancel()
            begin(trip.stops.mapIndexed { i, stop -> stop.place(inside = i in 1 until trip.stops.lastIndex, now()) })
            return set { copy(notice = "A trip from a link. Check the battery, then tap Plan.", battery = trip.battery ?: battery, batteryTyped = trip.battery != null || batteryTyped, leaveAt = trip.leaveAt) }
        }
        val words = text.lines().filter { it.isNotBlank() && "https://" !in it }.joinToString(", ") { it.trim() }
        val url = ShareParser.findUrl(text)
        if (url == null) {
            openNewTrip()
            return set { copy(searchText = words, notice = "The shared text has no Google Maps link. Search for the place instead.") }
        }
        set { copy(screen = Screen.FORM) }
        work("Reading the shared link") {
            val link = withContext(network) { expand(url) }.reversed().map(ShareParser::parse).firstOrNull { it.kind != ShareKind.UNKNOWN }
            when (link?.kind) {
                ShareKind.PLACE, ShareKind.DIRECTIONS -> fill(link, words, url)
                ShareKind.LIST -> set { copy(error = "This link is a list of places. Share one place or directions instead.") }
                else -> if (words.isEmpty()) set { copy(error = "yabrp cannot read this link. Share a place or directions from Google Maps.") }
                    else fill(Shared(ShareKind.PLACE, listOf(SharedPlace(words, null, null))), words, url)
            }
        }
    }

    private suspend fun fill(link: Shared, words: String, url: String) {
        val searched = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val places = link.places.mapNotNull { place ->
            val name = place.name?.ifBlank { null } ?: words.substringBefore(", ").takeIf { it.isNotEmpty() && link.places.size == 1 }
            if (place.lat != null && place.lon != null) return@mapNotNull Place(name ?: PIN, place.lat, place.lon, googleMs = now(), link = url.takeIf { _ -> link.kind == ShareKind.PLACE && ShareParser.isShort(url) })
            val found = name?.let { client().search(it).firstOrNull() }
            if (found == null) null.also { missing += name ?: "a place without a name" }
            else Place(name, found.lat, found.lon, found.placeId, googleMs = searched()).also { searched += name }
        }
        val whole = link.kind == ShareKind.DIRECTIONS && !link.fromHere && places.size > 1
        val notice = listOfNotNull(
            if (missing.isEmpty()) null else "Read ${places.size} of ${link.places.size} places. Not found: ${missing.joinToString()}. Add the rest yourself.",
            if (searched.isEmpty()) null else "The link has no position for ${searched.joinToString()}. yabrp searched by name, so check it.",
        ).joinToString("\n").ifEmpty { null }
        val stops = if (whole) places else listOf(HERE) + places.ifEmpty { listOf(null) }
        begin(stops.take(PlanRequest.MAX_USER_STOPS + 2))
        set { copy(notice = notice) }
    }

    private companion object {
        const val TELL_MS = 3_000L
        const val SEARCHING = "Searching"
        const val SLOW = "A new long trip can take a minute or two."
        const val FAST_KW = 50.0
        const val KEEP_MS = 29 * 86_400_000L
        const val JOIN = "saved join"
        const val BEFORE = "plan before"
        const val ALONG_M = 3_000.0
        const val MOST_DRIVES = 150
        const val LOWEST = 3.0
        const val NEAR_M = 10_000.0
        const val REPLACE_M = 30_000.0
    }
}

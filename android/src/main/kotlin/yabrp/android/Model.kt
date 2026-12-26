package yabrp.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.SearchResult
import yabrp.shared.api.Status
import yabrp.shared.api.VehicleSummary
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import yabrp.shared.share.ShareKind
import yabrp.shared.share.ShareParser
import yabrp.shared.share.Shared
import yabrp.shared.share.SharedPlace
import java.io.IOException
import kotlin.math.roundToInt

enum class Screen { SETUP, CAR, FORM, SEARCH, PLAN, NAVIGATION }

/** What the state of the Google key means for the map. The SDK takes one key per app run. */
enum class MapKey { NONE, READY, RESTART }

enum class Look(val label: String) { DARK("Dark"), LIGHT("Light"), DEVICE("Follow the device") }

/** The battery % that the car said, or that yabrp worked out during a trip. */
data class CarBattery(val percent: Double, val live: Boolean, val atMs: Long)

/** Without a position it is the phone's own position. */
@Serializable
data class Place(val label: String, val lat: Double? = null, val lon: Double? = null, val placeId: String? = null)

val HERE = Place("Current position")

data class AppState(
    val look: Look = Look.DARK,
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
    /** From, stops, to. Null is not chosen yet. */
    val stops: List<Place?> = listOf(HERE, null),
    val battery: Int = 80,
    /** The user moved the slider, so the car does not move it. */
    val batteryTyped: Boolean = false,
    /** The last value of the car. Null means that it never said one. */
    val carBattery: CarBattery? = null,
    /** The place that the search fills. */
    val searchFor: Int = 0,
    val searchText: String = "",
    /** Null before the first search. */
    val results: List<SearchResult>? = null,
    val plan: PlanResponse? = null,
) {
    val canPlan get() = vehicle != null && null !in stops
}

/** Remembers texts across restarts. Null removes one. */
interface Store {
    operator fun get(name: String): String?
    operator fun set(name: String, value: String?)
}

/** A good plan and when it was made. */
@Serializable
private data class SavedPlan(val atMs: Long, val response: PlanResponse)

/** The state of the app. The phone and the car screen show the same one. */
class Model(
    private val store: Store,
    private val scope: CoroutineScope,
    private val useKey: (String?) -> MapKey,
    private val locate: suspend () -> Pair<Double, Double>?,
    private val expand: (String) -> List<String>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutable = MutableStateFlow(start().copy(look = Look.entries.find { it.name == store["look"] } ?: Look.DARK))
    val state: StateFlow<AppState> = mutable
    private var job: Job? = null
    private var waitingShare: String? = null

    fun client() = YabrpClient(store["server"].orEmpty(), store["token"].orEmpty())
    private fun set(change: AppState.() -> AppState) = mutable.update { it.change() }
    private inline fun <reified T> read(name: String): T? = store[name]?.let { runCatching { json.decodeFromString<T>(it) }.getOrNull() }

    private fun start(): AppState {
        val server = store["server"] ?: return AppState()
        val vehicle = read<VehicleSummary>("vehicle")
        val saved = read<SavedPlan>("plan")
        // The route line and shared positions come from Google, and may stay for 30 days (design P58).
        if (saved != null && now() - saved.atMs > KEEP_MS) store["plan"] = null
        val plan = saved?.response?.takeIf { store["plan"] != null }
        val state = AppState(screen = if (vehicle == null) Screen.CAR else Screen.FORM, server = server, connected = true, mapKey = useKey(store["key"]), vehicle = vehicle)
        return if (plan == null) state else state.withPlan(plan)
    }

    /** The form shows the trip of the plan, without the chargers that yabrp chose. */
    private fun AppState.withPlan(response: PlanResponse): AppState {
        val places = response.plan.stops.filter { it.charger == null }.map { if (it.name == HERE.label) HERE else Place(it.name, it.lat, it.lon) }
        val battery = response.plan.stops.firstOrNull()?.departurePercent?.roundToInt()
        return copy(plan = response, stops = if (places.size < 2) stops else places, battery = battery ?: this.battery)
    }

    /** One thing at a time: a new one replaces the one that runs. */
    private fun work(label: String, hint: String? = null, block: suspend () -> Unit) {
        job?.cancel()
        set { copy(busy = label, waitHint = hint, error = null, notice = null) }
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

    /** Asks the server how it is. A failure only shows a message. */
    fun refresh() {
        if (!state.value.connected) return
        scope.launch {
            try {
                val status = client().status()
                store["key"] = status.androidKey
                set { copy(status = status, mapKey = useKey(status.androidKey), error = null) }
            } catch (e: ServerException) {
                set { copy(error = e.message) }
            }
        }
    }

    fun connect(address: String, token: String) = work("Connecting") {
        val url = serverUrl(address)
        val client = YabrpClient(url, token.trim())
        val status = client.status()
        val vehicles = client.vehicles()
        val vehicle = read<VehicleSummary>("vehicle")?.takeIf { it in vehicles }
        store["server"] = url
        store["token"] = token.trim()
        store["key"] = status.androidKey
        if (vehicle == null) store["vehicle"] = null
        set { copy(screen = Screen.CAR, server = url, connected = true, status = status, mapKey = useKey(status.androidKey), vehicles = vehicles, vehicle = vehicle) }
    }

    fun setLook(look: Look) {
        store["look"] = look.name
        set { copy(look = look) }
    }

    fun openSetup() = set { copy(screen = Screen.SETUP, error = null, notice = null) }

    fun openCars() {
        set { copy(screen = Screen.CAR) }
        if (state.value.vehicles.isEmpty()) work("Loading cars") {
            val vehicles = client().vehicles()
            set { copy(vehicles = vehicles) }
        }
    }

    fun chooseCar(vehicle: VehicleSummary) {
        store["vehicle"] = json.encodeToString(vehicle)
        set { copy(screen = Screen.FORM, vehicle = vehicle, error = null) }
        waitingShare?.let { waitingShare = null; share(it) }
    }

    fun openSearch(index: Int) = set { copy(screen = Screen.SEARCH, searchFor = index, searchText = "", results = null, error = null, notice = null) }

    fun search(text: String) {
        val typed = text.trim()
        if (typed.isEmpty()) return
        set { copy(searchText = typed, results = null) }
        work("Searching") {
            val results = client().search(typed)
            set { copy(results = results) }
        }
    }

    /** The address text of Google's search may not appear next to a map, so the stop keeps the typed text (design F11). */
    fun pick(result: SearchResult) = put(Place(state.value.searchText.replaceFirstChar { it.uppercase() }, result.lat, result.lon, result.placeId))

    fun useHere() = put(HERE)

    private fun put(place: Place) {
        job?.cancel()
        set { copy(screen = Screen.FORM, busy = null, error = null, notice = null, stops = stops.mapIndexed { i, old -> if (i == searchFor) place else old }) }
    }

    fun addStop() {
        val stops = state.value.stops
        if (stops.size >= PlanRequest.MAX_USER_STOPS + 2) return set { copy(error = "A trip can have at most ${PlanRequest.MAX_USER_STOPS} stops.") }
        set { copy(stops = stops.dropLast(1) + null + stops.last()) }
        openSearch(stops.lastIndex)
    }

    fun removeStop(index: Int) = set { if (index in 1 until stops.lastIndex) copy(stops = stops.filterIndexed { i, _ -> i != index }) else this }

    fun setBattery(percent: Int) = set { copy(battery = percent.coerceIn(0, 100), batteryTyped = true) }

    fun carBattery(value: CarBattery) = set { copy(carBattery = value, battery = if (batteryTyped) battery else value.percent.roundToInt()) }

    fun useCarBattery() = set { copy(batteryTyped = false, battery = carBattery?.percent?.roundToInt() ?: battery) }

    fun plan() {
        val now = state.value
        val vehicle = now.vehicle ?: return
        if (!now.canPlan) return
        work("Planning your trip", SLOW) {
            val here = if (HERE !in now.stops) null else locate()
            if (HERE in now.stops && here == null) {
                return@work set { copy(error = "yabrp does not know where you are. Switch on location for yabrp, or search for the start.") }
            }
            val stops = now.stops.filterNotNull().map { Stop(it.lat ?: here!!.first, it.lon ?: here!!.second, it.label, it.placeId) }
            show(client().plan(PlanRequest(stops, now.battery.toDouble(), vehicle.id)))
        }
    }

    /** Plans again with the chargers of an alternative fixed, so its numbers are checked like those of any plan. */
    fun useAlternative(index: Int) {
        val now = state.value
        val vehicle = now.vehicle ?: return
        val stops = now.plan?.plan?.alternatives?.getOrNull(index)?.stops ?: return
        work("Checking this plan", SLOW) {
            val request = PlanRequest(
                stops.map { Stop(it.lat, it.lon, it.name, chargeHere = it.charger != null) },
                stops.first().departurePercent ?: now.battery.toDouble(),
                vehicle.id,
            )
            val response = client().plan(request)
            val problem = problem(response.plan)
            if (problem == null) show(response) else set { copy(error = "This way to charge does not work now. ${problem.second}") }
        }
    }

    /** A new plan for the trip that runs. The screen stays. */
    fun replace(response: PlanResponse) {
        store["plan"] = json.encodeToString(SavedPlan(now(), response))
        set { copy(plan = response) }
    }

    private fun show(response: PlanResponse) {
        if (response.plan.status == PlanStatus.OK) store["plan"] = json.encodeToString(SavedPlan(now(), response))
        set { copy(screen = Screen.PLAN, plan = response) }
    }

    fun openPlan() = set { if (plan == null) this else copy(screen = Screen.PLAN, error = null, notice = null) }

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
            Screen.FORM -> return false
            Screen.SETUP -> if (now.connected) Screen.FORM else return false
            Screen.CAR -> if (now.vehicle == null) Screen.SETUP else Screen.FORM
            Screen.SEARCH, Screen.PLAN -> Screen.FORM
            Screen.NAVIGATION -> Screen.PLAN
        }
        // A stop that was added but never chosen goes away again.
        val stops = now.stops.filterIndexed { i, place -> place != null || i == 0 || i == now.stops.lastIndex }
        set { copy(screen = to, stops = stops, error = null, notice = null) }
        return true
    }

    /** A text from the share menu, normally with a Google Maps link in it. */
    fun share(text: String) {
        if (!state.value.connected || state.value.vehicle == null) {
            waitingShare = text
            return
        }
        val words = text.lines().filter { it.isNotBlank() && "https://" !in it }.joinToString(", ") { it.trim() }
        val url = ShareParser.findUrl(text)
        if (url == null) {
            openSearch(state.value.stops.lastIndex)
            return set { copy(searchText = words, notice = "The shared text has no Google Maps link. Search for the place instead.") }
        }
        set { copy(screen = Screen.FORM) }
        work("Reading the shared link") {
            val link = withContext(Dispatchers.IO) { expand(url) }.reversed().map(ShareParser::parse).firstOrNull { it.kind != ShareKind.UNKNOWN }
            when (link?.kind) {
                ShareKind.PLACE, ShareKind.DIRECTIONS -> fill(link, words)
                ShareKind.LIST -> set { copy(error = "This link is a list of places. Share one place or directions instead.") }
                else -> if (words.isEmpty()) set { copy(error = "yabrp cannot read this link. Share a place or directions from Google Maps.") }
                    else fill(Shared(ShareKind.PLACE, listOf(SharedPlace(words, null, null))), words)
            }
        }
    }

    private suspend fun fill(link: Shared, words: String) {
        val searched = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val places = link.places.mapNotNull { place ->
            val name = place.name?.ifBlank { null } ?: words.substringBefore(", ").takeIf { it.isNotEmpty() && link.places.size == 1 }
            if (place.lat != null && place.lon != null) return@mapNotNull Place(name ?: "Pin on the map", place.lat, place.lon)
            val found = name?.let { client().search(it).firstOrNull() }
            if (found == null) null.also { missing += name ?: "a place without a name" }
            else Place(name, found.lat, found.lon, found.placeId).also { searched += name }
        }
        val whole = link.kind == ShareKind.DIRECTIONS && !link.fromHere && places.size > 1
        val from = if (link.kind == ShareKind.PLACE) state.value.stops.first() else HERE
        val notice = listOfNotNull(
            if (missing.isEmpty()) null else "Read ${places.size} of ${link.places.size} places. Not found: ${missing.joinToString()}. Add the rest yourself.",
            if (searched.isEmpty()) null else "The link has no position for ${searched.joinToString()}. yabrp searched by name, so check it.",
        ).joinToString("\n").ifEmpty { null }
        val stops = if (whole) places else listOf(from) + places.ifEmpty { listOf(null) }
        set { copy(stops = stops.take(PlanRequest.MAX_USER_STOPS + 2), notice = notice) }
    }

    private companion object {
        const val SLOW = "A new long trip can take a minute or two."
        const val KEEP_MS = 29 * 86_400_000L
    }
}

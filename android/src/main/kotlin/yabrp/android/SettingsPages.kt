package yabrp.android

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Month
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import yabrp.android.drive.DongleSettings
import yabrp.android.drive.BatteryTestPage
import yabrp.android.drive.DongleTest
import yabrp.android.drive.LOCATION_CONSENT
import yabrp.android.drive.askLocation
import yabrp.android.drive.driving
import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.FixedWeather

/** Pages above the map. OPTIONS and PLACE come from the bottom, the others fill the screen. */
enum class Page(val title: String) {
    OPTIONS("Plan options"), PLACE("Place"), SETTINGS("Settings"), VEHICLE("Vehicle"), CARS("Choose car"), CHARGING("Charging"), NETWORKS("Charging networks"), ROUTING("Routing"), LOOK("Appearance"), EXCLUDED("Excluded chargers"), SAVED("Saved"), DRIVES("Your drives"), DRIVE("Drive"), ABOUT("About and data"), DONGLE_TEST("Dongle test"), BATTERY_TEST("Battery test"), OWN_CAR("Own car"),
}

/** The open pages, so that Back goes to the page before. */
class PageStack(start: List<String> = emptyList()) {
    val names = mutableStateListOf<String>().apply { addAll(start) }

    val open get() = names.isNotEmpty()
    val top get() = names.lastOrNull()?.let { Page.valueOf(it.substringBefore(' ')) }

    /** The place of the trip that [Page.PLACE] is about. */
    val place get() = names.lastOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0

    /** The step of [Page.CARS], see [CarList]. */
    val step get() = names.lastOrNull()?.split(' ', limit = 3)?.getOrNull(2).orEmpty()
    fun open(page: Page, place: Int = 0, step: String = "") { names += "${page.name} $place $step".trimEnd(' ') }
    fun back() { names.removeAt(names.lastIndex) }
    fun close() = names.clear()
}

/** A low page leaves the top of the screen free. */
private val Page.low get() = this == Page.OPTIONS || this == Page.PLACE

/** The open page covers all of a screen of [widthDp]. */
fun PageStack.hidesAll(widthDp: Int) = top.let { it != null && !it.low } && widthDp <= PAGE_DP

private const val PAGE_DP = 480

val PAGES = listSaver<PageStack, String>({ it.names.toList() }, { PageStack(it) })

@Composable
fun Pages(pages: PageStack, state: AppState, model: Model) {
    val page = pages.top ?: return
    var search by rememberSaveable { mutableStateOf("") }
    // Where each step of the cars stands, because people go in and out of the makes.
    val spots = remember { mutableMapOf<String, ScrollState>() }
    if (page != Page.CARS) spots.clear()
    // Back leaves the search first, and then goes one step up.
    val back = { if (search.isNotEmpty() && page == Page.CARS) search = "" else pages.back() }
    BackHandler { back() }
    val low = page.low
    val last = state.stops.lastIndex
    val title = if (page == Page.CARS && pages.step.isNotEmpty()) stepTitle(pages.step) else if (page != Page.PLACE) page.title else when (pages.place) { 0 -> "Start"; last -> "Destination"; else -> "Stop ${pages.place}" }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).pointerInput(Unit) { detectTapGestures { pages.close() } }) {
        val shape = if (low) RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp) else RoundedCornerShape(0.dp)
        val strip = page == Page.CARS && keyboardLeavesStrip()
        SearchFrame(
            strip, fills = !low,
            modifier = Modifier.align(if (low) Alignment.BottomCenter else Alignment.TopEnd).widthIn(max = if (strip) Dp.Infinity else PAGE_DP.dp).fillMaxWidth().then(if (low) Modifier else Modifier.fillMaxHeight())
                .clip(shape).background(LocalColours.current.panel).pointerInput(Unit) { detectTapGestures { } }.then(if (low) Modifier.navigationBarsPadding() else Modifier.safeDrawingPadding()).imePadding(),
            title = { Box(Modifier.padding(16.dp, 16.dp, 16.dp, 8.dp)) {
                TopRow(title, if (pages.names.size > 1) ({ RoundButton(R.drawable.ic_back, "Back", tap = back) }) else null, { RoundButton(R.drawable.ic_close, "Close") { pages.close() } })
            } },
            search = { if (page == Page.CARS && state.vehicles.isNotEmpty()) Box(Modifier.padding(16.dp, if (strip) 4.dp else 0.dp, 16.dp, 8.dp)) { CarSearch(search) { search = it } } },
            // Each page starts at its top.
            list = { key(pages.names.size, page, search.isEmpty()) {
                val scroll = if (page == Page.CARS && search.isEmpty()) spots.getOrPut(pages.step) { ScrollState(0) } else rememberScrollState()
                Column(Modifier.then(if (low) Modifier else Modifier.fillMaxHeight()).verticalScroll(scroll).padding(16.dp, 4.dp, 16.dp, 16.dp), Arrangement.spacedBy(12.dp)) {
                    if (page == Page.CARS) CarList(state, model, pages.step, search, { search = ""; spots -= it; pages.open(Page.CARS, step = it) }, { search = ""; pages.open(Page.OWN_CAR, it.ordinal) }) { search = ""; while (pages.top == Page.CARS) pages.back() }
                    else Content(page, pages, state, model)
                }
            } },
        )
    }
}

@Composable
private fun ColumnScope.Content(page: Page, pages: PageStack, state: AppState, model: Model) {
    val wishes = state.preferences
    when (page) {
        Page.SETTINGS -> {
            ListBox(listOf(
                { Item(R.drawable.ic_car, "Vehicle") { model.loadCars(); pages.open(Page.VEHICLE) } },
                { Item(R.drawable.ic_zap, "Charging") { pages.open(Page.CHARGING) } },
                { Item(R.drawable.ic_route, "Routing") { pages.open(Page.ROUTING) } },
            ))
            ListBox(listOf(
                { Item(R.drawable.ic_monitor, "Appearance", value = state.look.label) { pages.open(Page.LOOK) } },
                { Item(R.drawable.ic_bookmark, "Saved places and trips", value = (state.places.size + state.trips.size).let { if (it == 0) "None" else "$it" }) { pages.open(Page.SAVED) } },
                { Item(R.drawable.ic_history, "Your drives", value = if (state.drives.isEmpty()) "None" else "${state.drives.size}") { pages.open(Page.DRIVES) } },
            ))
            Heading("Sound during a drive")
            Segments("Sound", Sound.entries.map { it to it.label }, state.sound, model::setSound)
            Heading("Your location", LOCATION_CONSENT)
            Segments("Your location", listOf(true to "Allow", false to "No"), state.location == true, askLocation(model))
            if (LocalContext.current.driving.canDemo) ListBox(listOf({ Item(R.drawable.ic_plug_zap, "Dongle test") { pages.open(Page.DONGLE_TEST) } }, { Item(R.drawable.ic_zap, "Battery test") { pages.open(Page.BATTERY_TEST) } }))
            ListBox(listOf(
                { Item(R.drawable.ic_server, "Server", value = state.server.substringAfter("://")) { pages.close(); model.openSetup() } },
                { Item(R.drawable.ic_info, "About and data") { pages.open(Page.ABOUT) } },
            ))
        }

        Page.VEHICLE -> {
            state.error?.let { Message(it, bad = true) }
            ListBox(listOf({ Item(R.drawable.ic_car, state.vehicle?.name ?: "Choose car", value = if (state.vehicle?.own == true) "Own" else "") { pages.open(Page.CARS) } }))
            DongleSettings()
            Loads(state, model)
            CarNumbers(state, model)
            Heading("How you drive")
            CardBox {
                SlideRow("Speed, 100% = the speed limit", wishes.speedPercent.roundToInt(), 70..130) { model.prefer { copy(speedPercent = it.toDouble()) } }
                SlideRow("Maximum speed", wishes.maxSpeedKmh?.roundToInt() ?: NO_LIMIT, 60..NO_LIMIT, step = 5, text = { if (it == NO_LIMIT) "No limit" else "$it km/h" }) {
                    model.prefer { copy(maxSpeedKmh = if (it == NO_LIMIT) null else it.toDouble()) }
                }
            }
        }

        // It has a search above it, see [Pages].
        Page.CARS -> Unit

        Page.CHARGING -> {
            Heading("Chargers")
            ListBox(listOf(
                { Item(null, "Charging networks", value = networks(state)) { pages.open(Page.NETWORKS) } },
                { Item(null, "Excluded chargers", value = if (state.excluded.isEmpty()) "None" else "${state.excluded.size}") { pages.open(Page.EXCLUDED) } },
            ))
            CardBox {
                SlideRow("Plugs at a station", wishes.minPlugs, 1..12, text = { if (it == 1) "Any number" else "$it or more" }) { model.prefer { copy(minPlugs = it) } }
                SlideRow("Minimum charger power", wishes.minChargerKw.roundToInt(), 0..300, step = 10, text = { if (it == 0) "Any" else "$it kW" }) { model.prefer { copy(minChargerKw = it.toDouble()) } }
                SlideRow("Charge to at most", wishes.maxChargePercent.roundToInt(), 50..100) { model.prefer { copy(maxChargePercent = it.toDouble()) } }
                SlideRow("Extra time per stop", wishes.stopOverheadMinutes.roundToInt(), 0..30, text = { "$it min" }) { model.prefer { copy(stopOverheadMinutes = it.toDouble()) } }
            }
            // A server of 9.1 always avoids them a little, and refuses the choice.
            if (state.status?.takes("avoidSinglePlug") != false) {
                Heading("Stations with one plug", "One plug can be taken or broken, so yabrp counts 3 to 6 minutes more when it chooses. That is a guess, and not in the times of the plan.")
                Segments("Stations with one plug", listOf(true to "Avoid", false to "Allow"), wishes.avoidSinglePlug) { model.prefer { copy(avoidSinglePlug = it) } }
            }
            Heading("Lowest battery on arrival")
            CardBox {
                SlideRow("At a charger", wishes.minArrivalChargerPercent.roundToInt(), 0..50) { model.prefer { copy(minArrivalChargerPercent = it.toDouble()) } }
                ArriveWith(state, model, "At the destination")
            }
        }

        Page.NETWORKS -> {
            LaunchedEffect(Unit) { model.loadNetworks() }
            val names = (wishes.favoriteNetworks + wishes.preferredNetworks + wishes.avoidedNetworks + state.networks).distinctBy { it.lowercase() }
            Note("Favorite, Prefer, Avoid", "Favorite is worth a short detour. Prefer wins when two are close. Avoid counts twice the charging time.")
            if (names.isEmpty()) Note("None yet", "Networks from your plans appear here. You can also add one by name.")
            names.forEach { name -> CardBox { Text(name, Modifier.padding(bottom = 10.dp), LocalColours.current.text, style = Type.strong); NetworkChoice(name, state, model) } }
            Heading("Add a network")
            var name by rememberSaveable { mutableStateOf("") }
            val add = { if (name.isNotBlank()) { model.setNetwork(name.trim(), true); name = "" } }
            OutlinedTextField(
                name, { name = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name of a network") }, supportingText = { Text("Write it as the charger data does, for example Mer.") },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done), keyboardActions = KeyboardActions { add() },
            )
            WideButton("Add as preferred", icon = R.drawable.ic_add, tap = add)
            val matches = state.known.filter { known -> known.name.contains(name.trim(), ignoreCase = true) && names.none { it.equals(known.name, ignoreCase = true) } }.take(25)
            if (matches.isNotEmpty()) {
                Heading("Networks on your server")
                ListBox(matches.map { known -> { Item(null, known.name, value = "${known.stations} stations", end = R.drawable.ic_add) { model.setNetwork(known.name, true) } } })
            }
        }

        Page.ROUTING -> {
            Heading("Charge stops", "Optimal is the shortest total time. Fewer and Fewest accept a longer trip to stop less often.")
            Stops(state, model)
            Heading("Ferries")
            Ferries(state, model)
            if (state.canAvoid) { Heading("Avoid on route"); Avoid(state, model) }
            Heading("Weather on this trip", WEATHER)
            Weather(state, model)
            Heading("Replan while driving", "When the next stop gets too low, yabrp asks before it plans again. By itself it takes the new plan and says so. After a charge that yabrp did not see, it still asks.")
            Segments("Replan while driving", listOf(false to "Ask me", true to "By itself"), state.autoReplan, model::setAutoReplan)
            // A switch would promise what never comes. Before the server has answered nobody knows.
            val none = state.status?.speedCameras == false
            Heading("Speed cameras", if (none) CAMERAS_OFF + SPEED_CAMERAS else SPEED_CAMERAS)
            if (none) Note("Off on your server") else Segments("Speed cameras", listOf(false to "Off", true to "On"), state.speedCameras, model::setSpeedCameras)
        }

        Page.EXCLUDED -> {
            DisposableEffect(Unit) { onDispose(model::closeExcludeFind) }
            if (state.excluded.isEmpty()) Note("No plan leaves out a charger yet.", EXCLUDED)
            else ListBox(state.excluded.map { (id, name) -> { Item(R.drawable.ic_ban, name, end = R.drawable.ic_close) { model.allow(id) } } })
            Heading("Add charger")
            var text by rememberSaveable { mutableStateOf("") }
            val find = { model.findToExclude(text) }
            OutlinedTextField(
                text, { text = it.take(200) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Place or charger") }, placeholder = { Text("Gardermoen, Mer Hamar") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions { find() },
            )
            WideButton("Search", icon = R.drawable.ic_search, enabled = text.isNotBlank(), tap = find)
            ExcludeResults(state, model)
        }

        Page.SAVED -> {
            if (state.places.isEmpty() && state.trips.isEmpty()) {
                Note("None yet", "Press long on the map to save a place, or tap Save under a plan.")
                PlanATrip(state, model, pages)
            }
            // The server refused these, for example at 200 entries: the page does not have them.
            if (state.onlyHere.isNotEmpty()) Note("${state.onlyHere.size} only on this phone", state.onlyHere.entries.joinToString("\n") { (key, why) -> "${key.substringAfter('/')}: $why" })
            if (state.trips.isNotEmpty()) {
                Heading("Trips")
                ListBox(state.trips.map { trip -> { Item(R.drawable.ic_route, trip.name, second = ONLY_HERE.takeIf { _ -> savedKey("trips", trip.name) in state.onlyHere }, end = R.drawable.ic_trash_2, more = "Forget ${trip.name}" to { model.forgetTrip(trip.name) }) { pages.close(); model.openTrip(trip) } } })
            }
            if (state.places.isNotEmpty()) {
                Heading("Places")
                ListBox(state.places.map { (name, place) ->
                    { Item(R.drawable.ic_bookmark, name, second = ONLY_HERE.takeIf { _ -> savedKey("places", name) in state.onlyHere } ?: place.label.takeIf { it != name }, end = R.drawable.ic_trash_2, more = "Forget $name" to { model.forgetPlace(name) }) { pages.close(); model.openSearch(state.stops.lastIndex); model.pick(place) } }
                })
            }
        }

        Page.DRIVES -> {
            Drives(state) { pages.open(Page.DRIVE, it) }
            if (state.drives.isEmpty()) PlanATrip(state, model, pages)
        }

        Page.DRIVE -> state.drives.getOrNull(pages.place)?.let { record -> OneDrive(record) { pages.back(); model.forgetDrive(record) } }

        Page.DONGLE_TEST -> DongleTest()

        Page.BATTERY_TEST -> BatteryTestPage()

        Page.OWN_CAR -> OwnCar(state, model, OwnCarStart.entries[pages.place], { pages.back(); pages.open(Page.OWN_CAR, OwnCarStart.EMPTY.ordinal) }) {
            // Back to the page of the car, which shows the new one.
            while (pages.top == Page.OWN_CAR || pages.top == Page.CARS) pages.back()
        }

        Page.LOOK -> {
            Heading("Look", "Day and night is dark from sunset to sunrise. Device follows the setting of your phone.")
            Segments("Appearance", Look.entries.map { it to it.label }, state.look, model::setLook)
            Heading("Map", "OpenStreetMap needs no key and has our night look. Google key is the official map. Google website is a test.")
            Segments("Map", MapKind.entries.map { it to it.label }, state.map, model::setMap)
        }

        Page.ABOUT -> {
            CardBox {
                Text("yabrp plans trips for electric cars on your own server.", Modifier.padding(bottom = 6.dp), color = LocalColours.current.text, style = Type.text)
                Note(state.status?.let { "Server ${it.version}. Sources: ${it.sources}. ${it.chargers} usable charging stations." } ?: "The server has not answered yet.")
                state.plan?.let { Note("Last plan: ${it.id}") }
            }
            state.status?.let { status -> warnings(status).forEach { Message(it) } }
            mapNote(state.mapKey)?.let { Message(it) }
            Note("Your trip, places and settings stay on this phone and on your server. Icons: Lucide, ISC License.")
        }

        Page.OPTIONS -> {
            Heading("Charge stops")
            Stops(state, model)
            ArriveWith(state, model, "Arrive at destination with")
            Heading("Ferries")
            Ferries(state, model)
            if (state.canAvoid) { Heading("Avoid on route"); Avoid(state, model) }
            Heading("Chargers")
            ListBox(listOf(
                { Item(null, "Charging networks", value = networks(state)) { pages.open(Page.NETWORKS) } },
                { Item(null, "Power, limits and time per stop") { pages.open(Page.CHARGING) } },
                { Item(null, "Speed", value = percent(wishes.speedPercent)) { model.loadCars(); pages.open(Page.VEHICLE) } },
            ))
        }

        Page.PLACE -> PlaceMenu(pages, state, model)
    }
}

private const val NO_LIMIT = 160

/** docs/speed-cameras.md has the law of each country. */
const val SPEED_CAMERAS = "A sign and a short sound 500 m before a fixed speed camera. Only in Norway and Sweden: in Germany, France and Switzerland it is forbidden, and other countries are not checked. The cameras come from OpenStreetMap."

private const val CAMERAS_OFF = "To switch them on, your server needs YABRP_SPEED_CAMERAS=1 and YABRP_AMENITIES=1, a restart, and time to load the map.\n\n"

/** The test sources refuse to avoid tolls and motorways. */
private val AppState.canAvoid get() = status?.sources == "google"

private fun networks(state: AppState) = (state.preferences.favoriteNetworks.size + state.preferences.preferredNetworks.size + state.preferences.avoidedNetworks.size).let { if (it == 0) "None" else "$it" }

@Composable
private fun Stops(state: AppState, model: Model) =
    Segments("Charge stops", listOf(ChargeStops.OPTIMAL to "Optimal", ChargeStops.FEWER to "Fewer", ChargeStops.FEWEST to "Fewest"), state.preferences.chargeStops) { model.prefer { copy(chargeStops = it) } }

@Composable
private fun ArriveWith(state: AppState, model: Model, label: String) =
    SlideRow(label, state.preferences.minArrivalDestinationPercent.roundToInt(), 0..80) { model.prefer { copy(minArrivalDestinationPercent = it.toDouble()) } }

@Composable
private fun Ferries(state: AppState, model: Model) =
    Segments("Ferries", listOf(false to "When faster", true to "Avoid ferries"), state.preferences.avoidFerries) { model.prefer { copy(avoidFerries = it) } }

@Composable
private fun Avoid(state: AppState, model: Model) = Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    val wishes = state.preferences
    Chip("Tolls", wishes.avoidTolls) { model.prefer { copy(avoidTolls = !avoidTolls) } }
    Chip("Motorways", wishes.avoidHighways) { model.prefer { copy(avoidHighways = !avoidHighways) } }
}

@Composable
fun NetworkChoice(name: String, state: AppState, model: Model) {
    fun Set<String>.has() = any { it.equals(name, ignoreCase = true) }
    val now = when { state.preferences.favoriteNetworks.has() -> 2; state.preferences.preferredNetworks.has() -> 1; state.preferences.avoidedNetworks.has() -> -1; else -> 0 }
    Segments(name, listOf(2 to "Favorite", 1 to "Prefer", 0 to "None", -1 to "Avoid"), now) { model.setNetwork(name, if (it == 0) null else it > 0, favorite = it == 2) }
}

private const val ONLY_HERE = "Only on this phone"

/** The way out of an empty page: a trip, which brings drives and things to save. */
@Composable
private fun PlanATrip(state: AppState, model: Model, pages: PageStack) = WideButton("Plan a trip", main = true, icon = R.drawable.ic_search) { pages.close(); model.openSearch(state.stops.lastIndex) }

private const val EXCLUDED = "No plan uses an excluded charger, also not in a replan. Search a place or the name of a charger, or tap Never use this charger on a charger of a plan or of a list. A second tap takes it back."

/** The places of the search, then the chargers at the chosen one, the nearest first. One tap leaves a charger out, the next one takes it back. */
@Composable
private fun ExcludeResults(state: AppState, model: Model) {
    val find = state.excludeFind ?: return
    find.problem?.let { Message(it, bad = true) }
    val place = find.place
    if (place == null) {
        val places = find.places
        when {
            places == null -> if (find.problem == null) Note("Searching")
            places.isEmpty() -> Note("No place found for \"${find.text}\"")
            else -> ListBox(places.map { found -> { Item(R.drawable.ic_map_pin, found.label.substringBefore(','), second = found.label.substringAfter(", ", "").ifEmpty { null }) { model.chargersAt(found) } } })
        }
        return
    }
    Heading("Chargers near ${place.label.substringBefore(',')}")
    val chargers = find.chargers
    when {
        chargers == null -> if (find.problem == null) Note("Looking for chargers")
        chargers.isEmpty() -> Note("None within ${kilometres(10_000.0)}")
        else -> ListBox(chargers.take(40).map { found ->
            {
                val out = found.charger.id in state.excluded
                // A number keeps its unit on its line.
                val power = if (found.charger.powerKnown) "${found.charger.powerKw.roundToInt()}\u00A0kW" else "?\u00A0kW"
                Item(
                    if (out) R.drawable.ic_ban else R.drawable.ic_zap, found.charger.name, value = if (out) "Excluded" else "",
                    second = listOfNotNull(found.charger.network?.takeIf { it != found.charger.name }, power, "${(found.besideM / 10).roundToInt() * 10}\u00A0m").joinToString(" · "), end = null,
                ) { model.toggleExclude(found.charger) }
            }
        })
    }
}

private const val WEATHER = "Month is the usual temperature of that month along the road, from 30 years of weather, without wind and on dry roads. Own is weather to try out. Both are only for planning this trip: a drive and a new trip use the forecast."

/** The forecast, the usual weather of a month, or weather to try out, for this trip. A drive and a new trip use the forecast. */
@Composable
private fun Weather(state: AppState, model: Model) {
    val wish = state.weatherWish
    val fixed = wish?.fixed
    val month = wish?.month
    // A server of 9.1 knows no month.
    val choices = listOfNotNull(0 to "Forecast", (1 to "Month").takeIf { state.status?.takes("month") != false }, 2 to "Own")
    Segments("Weather", choices, if (fixed != null) 2 else if (month != null) 1 else 0) {
        model.tripWeather(FixedWeather(0.0).takeIf { _ -> it == 2 }, LocalDate.now().monthValue.takeIf { _ -> it == 1 })
    }
    if (month != null) {
        // All in sight, one tap each. Large letters need more rows.
        (1..12).chunked(if (LocalDensity.current.fontScale > 1.3f) 4 else 6).forEach { row ->
            Segments("Month", row.map { it to Month.of(it).getDisplayName(TextStyle.SHORT, Locale.ENGLISH) }, month) { model.tripWeather(null, it) }
        }
    }
    if (fixed == null) return
    CardBox {
        SlideRow("Temperature", fixed.temperatureC.roundToInt(), -30..40, text = { "$it °C" }) { model.tripWeather(fixed.copy(temperatureC = it.toDouble()), null) }
        SlideRow("Wind", fixed.headWindMs.roundToInt(), -20..20, text = { if (it == 0) "None" else if (it > 0) "$it m/s against you" else "${-it} m/s behind you" }) { model.tripWeather(fixed.copy(headWindMs = it.toDouble()), null) }
    }
    Segments("Road", listOf(false to "Dry", true to "Rain"), fixed.rain) { model.tripWeather(fixed.copy(rain = it), null) }
}

/** A busy phone can tell only where a fast swipe came down and where it left. Compose takes that for a tap. */
internal fun Modifier.clearTaps() = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, PointerEventPass.Initial)
        do {
            val changes = awaitPointerEvent(PointerEventPass.Initial).changes
            changes.forEach { if (it.id == down.id && it.changedToUp() && (it.position - down.position).getDistance() > viewConfiguration.touchSlop) it.consume() }
        } while (changes.any { it.pressed })
    }
}

@Composable
private fun ColumnScope.PlaceMenu(pages: PageStack, state: AppState, model: Model) {
    val c = LocalColours.current
    val i = pages.place
    val last = state.stops.lastIndex
    val place = state.stops.getOrNull(i)
    Text(place?.label ?: "No place yet", color = c.text, style = Type.large)
    if (i == 0) {
        CardBox {
            SlideRow("Battery when you leave", state.battery, 0..100, icon = R.drawable.ic_battery_medium, change = model::setBattery)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(80, 90, 100).forEach { Chip("$it%", state.battery == it) { model.setBattery(it) } } }
        }
        Heading("Departure")
        val context = LocalContext.current
        val choose = { chooseTime(context, c.dark, state.leaveAt, model::setLeaveAt) }
        // With Arrive by neither: the plan says when to leave.
        Segments("Departure", listOf(0 to "Leave now", 1 to "Leave at"), if (state.leaveAt != null) 1 else if (state.arriveBy == null) 0 else -1) { if (it == 1) choose() else model.setLeaveAt(null) }
        state.leaveAt?.let { WideButton(dayAndTime(it), icon = R.drawable.ic_history, tap = choose) }
        state.arriveBy?.let { Note("Arrive by ${dayAndTime(it)}", "Set at the destination. The plan says when to leave. Leave at ends it.") }
    }
    if (i in 1 until last && place != null) StopWishes(place.wish, place.charger != null, null) { change -> model.wishAt(i, change) }
    if (i == last) CardBox { ArriveWith(state, model, "Arrive at destination with") }
    // A server before version 11 does not know it.
    if (i == last && state.status?.takes("arriveBy") != false) {
        Heading("Arrival", ARRIVAL)
        val context = LocalContext.current
        val choose = { chooseTime(context, c.dark, state.arriveBy, model::setArriveBy) }
        Segments("Arrival", listOf(false to "Any time", true to "Arrive by"), state.arriveBy != null) { if (it) choose() else model.setArriveBy(null) }
        state.arriveBy?.let { WideButton(dayAndTime(it), icon = R.drawable.ic_flag, tap = choose) }
        state.leaveAt?.let { Note("Leave at ${dayAndTime(it)}", "Set at the start. Arrive by ends it.") }
    }
    ListBox(listOfNotNull(
        { Item(R.drawable.ic_search, "Change this place") { pages.close(); model.openSearch(i) } },
        if (i > 0) ({ Item(R.drawable.ic_arrow_up, "Move earlier") { model.moveStop(i, i - 1); pages.close() } }) else null,
        if (i < last) ({ Item(R.drawable.ic_arrow_down, "Move later") { model.moveStop(i, i + 1); pages.close() } }) else null,
        if (last > 1) ({ Item(R.drawable.ic_trash_2, "Remove") { model.removeStop(i); pages.close() } }) else null,
    ))
}

private const val ARRIVAL = "yabrp plans backwards and says when to leave: with charging, stays, ferries and the weather of those hours. " +
    "It arrives at the time or a few minutes before. Too late already: it leaves now and says by how much. During the drive it says once when you arrive more than 10 minutes later. " +
    "This trip only. Leave at on the start ends it."

private fun dayAndTime(ms: Long): String = DateTimeFormatter.ofPattern("EEEE d MMMM, HH:mm", Locale.ENGLISH).format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

/** The date and then the time, with Android's own dialogs. */
fun chooseTime(context: Context, dark: Boolean, now: Long?, chosen: (Long) -> Unit) {
    val zone = ZoneId.systemDefault()
    val start = LocalDateTime.ofInstant(Instant.ofEpochMilli(now ?: (System.currentTimeMillis() + 3_600_000)), zone)
    val style = if (dark) R.style.TimeDialogDark else R.style.TimeDialogLight
    DatePickerDialog(context, style, { _, year, month, day ->
        TimePickerDialog(context, style, { _, hour, minute -> chosen(LocalDateTime.of(year, month + 1, day, hour, minute).atZone(zone).toInstant().toEpochMilli()) }, start.hour, start.minute, true).show()
    }, start.year, start.monthValue - 1, start.dayOfMonth).apply { datePicker.minDate = System.currentTimeMillis() - 1000 }.show()
}

// ---- The first run. There is no trip yet, so there is no map either.

@Composable
private fun FirstPage(title: String, back: (() -> Unit)?, above: (@Composable () -> Unit)? = null, step: Any = Unit, content: @Composable ColumnScope.() -> Unit) = SearchFrame(
    above != null && keyboardLeavesStrip(), modifier = Modifier.fillMaxSize().safeDrawingPadding(), most = 560.dp,
    title = { Box(Modifier.padding(16.dp, 16.dp, 16.dp, 8.dp)) { TopRow(title, back?.let { { RoundButton(R.drawable.ic_back, "Back", tap = it) } }, null) } },
    search = { Box(Modifier.padding(16.dp, 4.dp)) { above?.invoke() } },
    // Each [step] starts at its top.
    list = { key(step) { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 16.dp), Arrangement.spacedBy(12.dp), content = content) } },
)

@Composable
fun SetupScreen(state: AppState, model: Model) {
    var server by rememberSaveable { mutableStateOf(state.server) }
    var code by rememberSaveable { mutableStateOf(model.code) }
    val focus = LocalFocusManager.current
    val connect = {
        focus.clearFocus()
        model.connect(server, code)
    }
    FirstPage(if (state.connected) "Server" else "Welcome to yabrp", if (state.connected) ({ model.back() }) else null) {
        Note("Your yabrp server, once", "yabrp plans trips on your own yabrp server. Type its address and its access code. You need them only once.")
        state.error?.let { Message(it, bad = true) }
        state.notice?.let { Message(it) }
        OutlinedTextField(
            server, { server = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Server address") },
            placeholder = { Text("192.168.1.10:8080") }, supportingText = { Text("Away from home: https://") },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        )
        CodeField(code, { code = it }) { connect() }
        if (state.busy != null) WideButton("${state.busy}. Cancel", icon = R.drawable.ic_close, tap = model::cancel)
        else WideButton("Connect", main = true, enabled = server.isNotBlank(), tap = connect)
    }
}

/** It is no secret from its owner, who reads it from another screen, so it shows what one types. */
@Composable
private fun CodeField(code: String, change: (String) -> Unit, done: () -> Unit) = OutlinedTextField(
    code, change, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Access code") }, placeholder = { Text("abcd-efgh-jkmn") }, trailingIcon = { Info(FIND_CODE) },
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done), keyboardActions = KeyboardActions { done() },
)

/** On every page as long as the server refuses the code. The trip and the plan stay. */
@Composable
fun NewCode(state: AppState, model: Model) {
    if (!state.codeRefused) return
    var code by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    var tried by rememberSaveable { mutableStateOf(false) }
    val send = { focus.clearFocus(); tried = true; model.newCode(code) }
    CardBox {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Your server has a new access code", color = LocalColours.current.text, style = Type.strong)
            CodeField(code, { code = it }, send)
            if (tried) state.error?.let { Message(it, bad = true) }
            WideButton(if (state.busy != null) "${state.busy}" else "Use this code", main = true, enabled = code.isNotBlank() && state.busy == null, tap = send)
        }
    }
}

@Composable
fun FirstCarScreen(state: AppState, model: Model) {
    var step by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    var own by rememberSaveable { mutableStateOf<OwnCarStart?>(null) }
    val inside = own != null || search.isNotEmpty() || step.isNotEmpty()
    val back = { if (own != null) own = null else if (search.isNotEmpty()) search = "" else step = step.substringBeforeLast('\n', "") }
    BackHandler(inside) { back() }
    val start = own
    FirstPage(if (own != null) Page.OWN_CAR.title else stepTitle(step).ifEmpty { "Choose your car" }, { if (inside) back() else model.back() }, above = if (own == null && state.vehicles.isNotEmpty()) ({ CarSearch(search) { search = it } }) else null, step = listOf(step, search.isEmpty(), own)) {
        if (start != null) OwnCar(state, model, start, { own = OwnCarStart.EMPTY }) { own = null }
        else {
            if (!inside) state.status?.let { status -> warnings(status).forEach { Message(it) } }
            CarList(state, model, step, search, { search = ""; step = it }, { search = ""; own = it }) { }
        }
    }
}

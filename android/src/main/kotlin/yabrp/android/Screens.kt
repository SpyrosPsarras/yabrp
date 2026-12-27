package yabrp.android

import android.Manifest
import android.graphics.Color.TRANSPARENT as Transparent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import yabrp.android.drive.DemoButton
import yabrp.android.drive.DriveButtons
import yabrp.android.drive.DriveFacts
import yabrp.android.drive.DrivePanel
import yabrp.android.drive.DriveState
import yabrp.android.drive.StartBattery
import yabrp.android.drive.TurnCard
import yabrp.android.drive.driveTitle
import yabrp.android.drive.driving
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop

@Composable
fun YabrpApp(model: Model) {
    val state by model.state.collectAsState()
    val drive by Guidance.state.collectAsState()
    val live by LocalContext.current.driving.live.state.collectAsState()
    val dark = when (state.look) { Look.DARK -> true; Look.LIGHT -> false; Look.DEVICE -> isSystemInDarkTheme() }
    val activity = LocalActivity.current as ComponentActivity
    // The icons of the status bar must stand out from the app, not from the device setting.
    LaunchedEffect(dark) { SystemBarStyle.auto(Transparent, Transparent) { dark }.let { activity.enableEdgeToEdge(it, it) } }
    YabrpTheme(dark) {
        val pages = rememberSaveable(saver = PAGES) { PageStack() }
        BackHandler(state.screen != Screen.HOME && (state.connected || state.screen != Screen.SETUP)) { model.back() }
        // A drive can start or end in the car too.
        LaunchedEffect(live.running) {
            if (live.running) model.openNavigation() else if (state.screen == Screen.NAVIGATION) model.back()
        }
        Box(Modifier.fillMaxSize().background(LocalColours.current.panel)) {
            when (state.screen) {
                Screen.SETUP -> SetupScreen(state, model)
                Screen.CAR -> FirstCarScreen(state, model)
                // What lies under an open page is not there for TalkBack.
                else -> MapScreen(state, drive, live, model, pages, if (pages.open) Modifier.clearAndSetSemantics { } else Modifier)
            }
            if (state.screen != Screen.SETUP && state.screen != Screen.CAR) Pages(pages, state, model)
        }
    }
}

/** Every screen with the map. The map stays the same one, and only the sheet changes. */
@Composable
private fun MapScreen(state: AppState, drive: Drive, live: DriveState, model: Model, pages: PageStack, modifier: Modifier) {
    val page = when (state.screen) {
        Screen.FORM -> tripPage(state, model, pages)
        Screen.SEARCH -> searchPage(state, model)
        Screen.PLAN -> planPage(state, drive, live, model, pages)
        Screen.STOP -> stopPage(state, model)
        Screen.NAVIGATION -> drivePage(state, drive, live, model)
        else -> homePage(state, model, pages)
    }
    var again by remember { mutableIntStateOf(0) }
    val planned = state.screen == Screen.PLAN || state.screen == Screen.STOP || state.screen == Screen.NAVIGATION
    val scene = remember(planned, state.screen == Screen.STOP, state.plan, state.shown, state.chosenStop, state.stops, state.screen == Screen.HOME, state.map) {
        when {
            planned -> scene(state.plan?.plan, state.alternative, state.chosenStop.takeIf { state.screen == Screen.STOP }, numbers = state.map != MapKind.GOOGLE)
            state.screen == Screen.HOME -> Scene()
            else -> Scene(places(state.stops))
        }
    }
    MapWithSheet(page, modifier, buttons = {
        if (state.screen != Screen.NAVIGATION) MapButton(R.drawable.ic_menu, "Settings") { pages.open(Page.SETTINGS) }
        if (scene.pins.isNotEmpty() && (state.mapKey == MapKey.READY || state.map != MapKind.GOOGLE) && state.screen != Screen.NAVIGATION) MapButton(R.drawable.ic_maximize, "Show the whole trip") { again++ }
    }) { covered ->
        if (state.screen == Screen.NAVIGATION && drive.running) NavigationMap(state.plan?.plan, Modifier.fillMaxSize().padding(bottom = with(LocalDensity.current) { covered.bottom.toDp() }))
        else TripMap(scene, state.mapKey, covered, again, Modifier.fillMaxSize(), live.position?.let { it.lat to it.lon }?.takeIf { planned }, if (planned) model::openStop else null, state.map, follow = state.screen == Screen.NAVIGATION && live.running)
        val turn by LocalContext.current.driving.turn.collectAsState()
        if (state.screen == Screen.NAVIGATION) turn?.let { TurnCard(it, Modifier.padding(top = with(LocalDensity.current) { covered.top.toDp() } + 8.dp)) }
    }
}

private fun places(stops: List<Place?>) = stops.mapIndexedNotNull { i, place ->
    if (place?.lat == null || place.lon == null) null
    else Pin(place.lat, place.lon, placeIcon(i, stops.lastIndex), place.label.substringBefore(',').take(24), place.label)
}

private fun placeIcon(i: Int, last: Int) = when (i) { 0 -> R.drawable.ic_navigate; last -> R.drawable.ic_flag; else -> R.drawable.ic_map_pin }

@Composable
private fun OptionsButton(pages: PageStack) = RoundButton(R.drawable.ic_sliders_horizontal, "Plan options") { pages.open(Page.OPTIONS) }

@Composable
private fun Messages(state: AppState) {
    state.error?.let { Message(it, bad = true) }
    state.notice?.let { Message(it) }
}

@Composable
private fun ServerWarnings(state: AppState) = state.status?.let { status -> warnings(status).forEach { Message(it) } }

/** The car with its battery, on the first screen and under the trip. */
@Composable
private fun CarCard(state: AppState, model: Model, pages: PageStack) = CardBox {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Sign(R.drawable.ic_car)
        Text(state.vehicle?.name ?: "No car yet", Modifier.weight(1f), LocalColours.current.text, style = Type.strong)
        RoundButton(R.drawable.ic_settings, "Vehicle settings") { model.loadCars(); pages.open(Page.VEHICLE) }
    }
    SlideRow("Battery now", state.battery, 0..100, icon = R.drawable.ic_battery_medium, change = model::setBattery)
    StartBattery(state, model)
}

// ---- Home

private fun homePage(state: AppState, model: Model, pages: PageStack) = SheetPage(
    "home",
    head = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val c = LocalColours.current
            Row(
                Modifier.weight(1f).heightIn(48.dp).clip(RoundedCornerShape(24.dp)).background(c.card).clickable(role = Role.Button) { model.openSearch(state.stops.lastIndex) }.padding(horizontal = 14.dp),
                Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
            ) {
                Box(Modifier.size(28.dp).background(c.accent, RoundedCornerShape(9.dp)), Alignment.Center) { Sign(R.drawable.ic_mark, c.onAccent, 28.dp) }
                Text("Where to?", color = c.muted, style = Type.text)
            }
            OptionsButton(pages)
        }
    },
    summary = {
        Messages(state)
        if (state.error != null && state.status == null) WideButton("Check the server again", tap = model::refresh)
        CarCard(state, model, pages)
    },
    body = {
        val (from, to) = state.stops.first() to state.stops.last()
        if (from != null && to != null) {
            WideButton("${from.short} to ${to.short}", icon = R.drawable.ic_history) { if (state.plan != null && !state.changed) model.openPlan() else model.openForm() }
        }
        ServerWarnings(state)
    },
)

private val Place.short get() = label.substringBefore(',')

// ---- Search

private fun searchPage(state: AppState, model: Model): SheetPage {
    val question = when (state.searchFor) { 0 -> "Where do you start?"; state.stops.lastIndex -> "Where to?"; else -> "Stop on the way" }
    return SheetPage(
        "search ${state.searchFor}", full = true,
        head = {
            val c = LocalColours.current
            var text by rememberSaveable { mutableStateOf(state.searchText) }
            val focus = remember { FocusRequester() }
            val keyboard = LocalFocusManager.current
            LaunchedEffect(Unit) { if (state.results == null) focus.requestFocus() }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(48.dp).background(c.card, RoundedCornerShape(24.dp)).padding(horizontal = 14.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Sign(R.drawable.ic_search, c.muted)
                    BasicTextField(
                        text, { text = it }, Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = question }, singleLine = true,
                        textStyle = Type.text.copy(color = c.text), cursorBrush = SolidColor(c.accent), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        // One search for each tap, because Google counts every search.
                        keyboardActions = KeyboardActions { keyboard.clearFocus(); model.search(text) },
                        decorationBox = { field -> Box { if (text.isEmpty()) Text(question, color = c.muted, style = Type.text); field() } },
                    )
                    if (text.isNotBlank()) Text("Search", Modifier.clip(CircleShape).clickable(role = Role.Button) { keyboard.clearFocus(); model.search(text) }.padding(8.dp, 12.dp), c.accent, style = Type.strong)
                }
                RoundButton(R.drawable.ic_close, "Close the search") { model.back() }
            }
        },
        summary = {
            Messages(state)
            val results = state.results
            when {
                state.busy != null -> Waiting(state, model)
                results == null -> {
                    ListBox((listOf(HERE) + state.recent).map { place ->
                        { Item(if (place == HERE) R.drawable.ic_my_location else R.drawable.ic_history, place.label, end = null) { model.pick(place) } }
                    })
                    Note("You can also find the place in Google Maps, tap Share there and choose yabrp.")
                }
                results.isEmpty() -> Message("Nothing found for \"${state.searchText}\". Check the spelling, or add the city or country.")
                else -> ListBox(results.map { result ->
                    { Item(R.drawable.ic_map_pin, result.label.substringBefore(','), second = result.label.substringAfter(", ", "").ifEmpty { null }, end = null) { model.pick(result) } }
                })
            }
        },
    )
}

@Composable
private fun Waiting(state: AppState, model: Model) {
    val c = LocalColours.current
    var passed by remember(state.busy) { mutableIntStateOf(0) }
    LaunchedEffect(state.busy) { while (true) { delay(1000); passed++ } }
    Row {
        Text(state.busy.orEmpty(), Modifier.weight(1f), c.text, style = Type.strong)
        if (passed > 1) Text("$passed s", Modifier.clearAndSetSemantics { }, c.muted, style = Type.text)
    }
    LinearProgressIndicator(Modifier.fillMaxWidth(), c.accent, c.control)
    state.waitHint?.let { Note(it) }
    WideButton("Cancel", icon = R.drawable.ic_close, tap = model::cancel)
}

// ---- Your trip

private fun tripPage(state: AppState, model: Model, pages: PageStack) = SheetPage(
    "trip",
    head = { TopRow("Your trip", { RoundButton(R.drawable.ic_back, "Back") { model.back() } }, { OptionsButton(pages) }) },
    summary = {
        Messages(state)
        TripList(state, model, pages)
        Between {
            PlainButton(R.drawable.ic_add, "Add stop", model::addStop)
            PlainButton(R.drawable.ic_arrow_up_down, "Reverse", model::reverse)
        }
    },
    body = {
        CarCard(state, model, pages)
        ServerWarnings(state)
    },
    foot = { if (state.busy != null) Waiting(state, model) else PlanButton(state, model, "Plan") },
)

@Composable
private fun PlanButton(state: AppState, model: Model, text: String) {
    val app = LocalContext.current.applicationContext as App
    // The model says what is wrong when the user refuses.
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { model.plan() }
    WideButton(text, main = true) {
        val missing = state.stops.indexOf(null)
        when {
            missing >= 0 -> model.openSearch(missing)
            HERE in state.stops && !app.mayLocate -> ask.launch(App.LOCATION)
            else -> model.plan()
        }
    }
}

@Composable
private fun TripList(state: AppState, model: Model, pages: PageStack) {
    val c = LocalColours.current
    val last = state.stops.lastIndex
    val high = with(LocalDensity.current) { 49.dp.toPx() }
    var from by remember { mutableIntStateOf(-1) }
    var moved by remember { mutableFloatStateOf(0f) }
    val to = if (from < 0) -1 else (from + (moved / high).roundToInt()).coerceIn(0, last)
    val target by rememberUpdatedState(to)
    Column(Modifier.fillMaxWidth().clip(CARD).background(c.line), Arrangement.spacedBy(1.dp)) {
        state.stops.forEachIndexed { i, place ->
            val shift = when { i == from -> moved; from < 0 -> 0f; i in (from + 1)..to -> -high; i in to until from -> high; else -> 0f }
            Row(
                Modifier.zIndex(if (i == from) 1f else 0f).offset { IntOffset(0, shift.roundToInt()) }.background(if (i == from) c.control else c.card).fillMaxWidth().heightIn(48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The menu does the same for TalkBack.
                Box(
                    Modifier.size(44.dp, 48.dp).pointerInput(i, last) {
                        detectVerticalDragGestures(
                            onDragStart = { from = i; moved = 0f },
                            onDragEnd = { if (from >= 0) model.moveStop(from, target); from = -1 },
                            onDragCancel = { from = -1 },
                        ) { change, by -> change.consume(); moved += by }
                    },
                    Alignment.Center,
                ) { Sign(R.drawable.ic_grip_horizontal, c.muted) }
                Row(Modifier.weight(1f).heightIn(48.dp).clickable(role = Role.Button) { model.openSearch(i) }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Sign(placeIcon(i, last), c.muted)
                    Text(place?.label ?: if (i == 0) "Choose a start" else "Choose a place", color = if (place == null) c.muted else c.text, style = Type.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val name = when (i) { 0 -> "the start"; last -> "the destination"; else -> "stop $i" }
                RoundButton(R.drawable.ic_ellipsis_vertical, "More for $name", color = androidx.compose.ui.graphics.Color.Transparent, dot = i == 0 && state.leaveAt != null) { pages.open(Page.PLACE, i) }
            }
        }
    }
}

// ---- Plan

private fun planPage(state: AppState, drive: Drive, live: DriveState, model: Model, pages: PageStack): SheetPage {
    val plan = state.plan?.plan
    val back = @Composable { RoundButton(R.drawable.ic_back, "Back to the trip") { model.back() } }
    if (plan == null || plan.stops.isEmpty()) {
        val (title, reason) = plan?.let(::problem) ?: ("No plan yet" to "")
        return SheetPage(
            "no plan", head = { TopRow(state.stops.last()?.short ?: "Plan", back, { OptionsButton(pages) }) },
            summary = { Messages(state); Message(reason, bad = true, title = title) },
            foot = { if (state.busy != null) Waiting(state, model) else if (state.changed) PlanButton(state, model, "Plan again") else WideButton("Change the trip") { model.back() } },
        )
    }
    val here = live.running
    return SheetPage(
        "plan ${state.plan.id}", first = Stand.LOW,
        head = { TopRow(plan.stops.last().name.substringBefore(','), back, { OptionsButton(pages) }) },
        summary = {
            if (here) DriveFacts(live)
            Messages(state)
            drive.message?.takeIf { !drive.running }?.let { Message(it, bad = true) { WideButton("OK", tap = Guidance::clearMessage) } }
            live.message?.takeIf { !here }?.let { Message(it, bad = true) }
            problem(plan)?.let { (title, reason) -> Message(reason, bad = true, title = title) }
            Summary(state, model)
        },
        body = {
            val other = state.alternative
            (if (other == null || other.estimated) plan.note else other.note)?.let { Message("$it.") }
            if (other == null && plan.estimated) Message("An estimate. The road to the chargers was not checked.")
            if (other?.estimated == true) Message("An estimate. The dotted line is the road of the best plan.")
            val totals = other?.totals ?: plan.totals
            val times = totals?.let { schedule(state.shownStops, it, state.planStart) }
            StopList(state.shownStops, times, state.planStart, model::openStop)
            Heading("Battery along the way")
            BatteryChart(state)
            if (times != null) { Heading("All numbers"); Numbers(state.shownStops, times, state.planStart) }
            Credits(state.plan.plan.sources)
        },
        foot = {
            when {
                state.busy != null -> Waiting(state, model)
                state.changed -> PlanButton(state, model, "Plan again")
                problem(plan) != null -> WideButton("Change the trip") { model.back() }
                // Start drive here would drive the best plan, not the one on the screen.
                state.alternative != null && !here -> WideButton(if (state.alternative?.estimated == true) "Check and use this plan" else "Use this plan", main = true) { model.useAlternative(state.shown - 1) }
                else -> NavigateButton(state, here, model)
            }
        },
    )
}

/** The total of each plan. A swipe or the buttons go to the next one. */
@Composable
private fun Summary(state: AppState, model: Model) {
    val c = LocalColours.current
    val plan = state.plan!!.plan
    val all = listOf(plan.totals ?: return) + plan.alternatives.map { it.totals }
    val pager = rememberPagerState(state.shown) { all.size }
    LaunchedEffect(state.shown) { if (pager.currentPage != state.shown) pager.animateScrollToPage(state.shown) }
    LaunchedEffect(pager) { snapshotFlow { pager.settledPage }.collect { if (it != model.state.value.shown) model.showPlan(it) } }
    HorizontalPager(pager, pageSpacing = 12.dp) { i ->
        val other = plan.alternatives.getOrNull(i - 1)
        val stops = other?.stops ?: plan.stops
        val ferries = stops.flatMap { it.ferries }
        CardBox {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text((if (other?.estimated == true) "~" else "") + duration(all[i].totalMinutes), color = c.text, style = Type.large)
                Box(Modifier.weight(1f), Alignment.CenterEnd) {
                    Badge(if (other != null) other.name ?: "Estimate" else if (plan.status == PlanStatus.OK) "Best plan" else "Does not work", bad = i == 0 && plan.status != PlanStatus.OK)
                }
            }
            FlowRow(Modifier.padding(top = 8.dp), Arrangement.spacedBy(14.dp), Arrangement.spacedBy(4.dp)) {
                Fact(R.drawable.ic_car, duration(all[i].driveMinutes - ferries.sumOf { it.minutes }), "Driving")
                if (ferries.isNotEmpty()) Fact(R.drawable.ic_ship, duration(ferries.sumOf { it.minutes }), "Ferry")
                val charges = stops.count { it.charger != null }
                if (charges > 0) Fact(R.drawable.ic_battery_charging, duration(all[i].chargeMinutes), "Charging")
                Fact(R.drawable.ic_route, kilometres(all[i].distanceM - ferries.sumOf { it.distanceM }), "Distance")
                Fact(R.drawable.ic_plug_zap, if (charges == 0) "No charge stop" else "$charges charge ${if (charges == 1) "stop" else "stops"}", null)
            }
        }
    }
    if (all.size > 1) Between {
        RoundButton(R.drawable.ic_chevron_left, "Previous plan") { model.showPlan((state.shown + all.lastIndex) % all.size) }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            all.indices.forEach { Box(Modifier.size(if (it == state.shown) 18.dp else 6.dp, 6.dp).background(if (it == state.shown) c.accent else c.control, CircleShape)) }
        }
        RoundButton(R.drawable.ic_chevron_right, "Next plan") { model.showPlan((state.shown + 1) % all.size) }
    }
}

@Composable
private fun StopList(stops: List<PlanStop>, times: List<Pair<Long, Long>>?, start: Long, open: (Int) -> Unit) = Column {
    val c = LocalColours.current
    stops.forEachIndexed { i, stop ->
        if (i > 0) Way(stop, times?.get(i - 1)?.second, start)
        val time = times?.get(i)?.let { clock(if (i == 0) it.second else it.first, start) }.orEmpty()
        CardBox(color = if (stop.validStep) c.card else c.badSoft, tap = { open(i) }) {
            val charger = stop.charger
            if (charger == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Sign(stopIcon(stops, i))
                    Text(stop.name.substringBefore(',').ifBlank { "Unnamed place" }, Modifier.weight(1f), c.text, style = Type.strong)
                    Text(time, color = c.muted, style = Type.text)
                }
                Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Sign(R.drawable.ic_battery_medium)
                    Text(level(stop.arrivalPercent ?: stop.departurePercent), color = c.text, style = Type.strong)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Sign(R.drawable.ic_zap, c.charge)
                    Text("${charger.powerKw.roundToInt()} kW", Modifier.weight(1f), c.charge, style = Type.strong)
                    Text(time, color = c.muted, style = Type.text)
                }
                Text(charger.network ?: stop.name.ifBlank { "Charger" }, Modifier.padding(top = 6.dp), c.text, style = Type.strong)
                if (charger.network != null && charger.network != stop.name) Text(stop.name, color = c.muted, style = Type.small)
                Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Sign(R.drawable.ic_battery_charging)
                    Text("${level(stop.arrivalPercent)} to ${level(stop.departurePercent)}", color = c.text, style = Type.strong)
                    Text(duration(stop.chargeMinutes), color = c.muted, style = Type.text)
                }
            }
        }
    }
}

/** The drive to a stop, with each ferry as a step of its own. */
@Composable
private fun Way(stop: PlanStop, left: Long?, start: Long) {
    val c = LocalColours.current
    val leg = @Composable { minutes: Double, metres: Double ->
        Text(
            "${duration(minutes)} · ${kilometres(metres)}${if (stop.validStep) "" else " · the battery does not reach"}",
            Modifier.padding(14.dp, 8.dp), if (stop.validStep) c.muted else c.bad, style = Type.small,
        )
    }
    var minutes = 0.0
    var metres = 0.0
    stop.ferries.forEach { ferry ->
        leg(ferry.afterMinutes - minutes, ferry.afterM - metres)
        CardBox {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Sign(R.drawable.ic_ship)
                Text(ferry.name ?: "Ferry", Modifier.weight(1f), c.text, style = Type.strong)
                left?.let { Text(clock(it + (ferry.afterMinutes * 60_000).toLong(), start), color = c.muted, style = Type.text) }
            }
            Text((if (ferry.boardingMinutes > 0) "${duration(ferry.boardingMinutes)} for boarding, " else "") + "${duration(ferry.crossingMinutes)} at sea", Modifier.padding(top = 6.dp), c.muted, style = Type.small)
            Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Sign(R.drawable.ic_battery_medium)
                Text(level(ferry.batteryPercent), color = c.text, style = Type.strong)
                Text("stays the same on board", color = c.muted, style = Type.text)
            }
            Text("The timetable is not known. Check the departure.", Modifier.padding(top = 6.dp), c.text, style = Type.small)
        }
        minutes = ferry.afterMinutes + ferry.minutes
        metres = ferry.afterM + ferry.distanceM
    }
    leg(stop.driveMinutes - minutes, stop.distanceM - metres)
}

private fun level(percent: Double?) = when { percent == null -> "?"; percent < 0 -> "Empty"; else -> percent(percent) }

/** Every number of the plan. It scrolls to the side. */
@Composable
private fun Numbers(stops: List<PlanStop>, times: List<Pair<Long, Long>>, start: Long) {
    val c = LocalColours.current
    val columns = listOfNotNull(
        "Stop" to stops.map { it.name.substringBefore(',') },
        "Arrive" to stops.map { it.arrivalPercent?.let(::level).orEmpty() },
        "Leave" to stops.mapIndexed { i, it -> if (i == stops.lastIndex) "" else level(it.departurePercent) },
        "Charging" to stops.map { if (it.charger == null) "" else duration(it.chargeMinutes) },
        "Next leg" to stops.indices.map { stops.getOrNull(it + 1)?.roadM?.let(::kilometres).orEmpty() },
        "Driving" to stops.indices.map { stops.getOrNull(it + 1)?.roadMinutes?.let(::duration).orEmpty() },
        if (stops.all { it.ferries.isEmpty() }) null
        else "Ferry" to stops.indices.map { i -> stops.getOrNull(i + 1)?.ferries?.takeIf { it.isNotEmpty() }?.let { all -> duration(all.sumOf { it.minutes }) }.orEmpty() },
        "Arrival" to times.mapIndexed { i, it -> if (i == 0) "" else clock(it.first, start) },
        "Departure" to times.mapIndexed { i, it -> if (i == times.lastIndex) "" else clock(it.second, start) },
    )
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        columns.forEachIndexed { n, (title, values) ->
            Column(if (n == 0) Modifier.width(150.dp) else Modifier, horizontalAlignment = if (n == 0) Alignment.Start else Alignment.End) {
                (listOf(title) + values).forEachIndexed { i, text ->
                    Text(text, Modifier.padding(end = 18.dp, top = 9.dp, bottom = 9.dp), if (i == 0) c.muted else c.text, style = Type.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun Credits(sources: List<String>) = Column(Modifier.padding(top = 4.dp), Arrangement.spacedBy(4.dp)) { sources.forEach { Text(it, color = LocalColours.current.muted, style = Type.tiny) } }

@Composable
private fun NavigateButton(state: AppState, here: Boolean, model: Model) {
    val response = state.plan ?: return
    val activity = LocalActivity.current!!
    val app = activity.applicationContext as App
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { app.driving.begin(response, activity) }
    val blocked = navigateBlocked(state.mapKey, response.plan)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WideButton(if (here) "Back to the drive" else if (blocked == null) "Navigate" else "Start drive", Modifier.weight(1.4f), main = true, icon = R.drawable.ic_navigate) {
            val wanted = App.LOCATION + if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
            if (here) model.openNavigation() else ask.launch(wanted)
        }
        if (!here) DemoButton(response, Modifier.weight(1f))
    }
    if (!here && blocked != null && response.plan.turns.isEmpty()) Note("Without turns. They need a Google key.")
}

// ---- One stop

private fun stopPage(state: AppState, model: Model): SheetPage {
    val stops = state.shownStops
    val stop = stops.getOrNull(state.chosenStop) ?: return planPage(state, Drive(), DriveState(), model, PageStack())
    val charger = stop.charger
    val totals = state.alternative?.totals ?: state.plan?.plan?.totals
    val time = totals?.let { schedule(stops, it, state.planStart)[state.chosenStop] }
    return SheetPage(
        "stop ${state.chosenStop}",
        head = { TopRow(charger?.network ?: stop.name.substringBefore(','), null, { RoundButton(R.drawable.ic_close, "Close this stop") { model.back() } }) },
        summary = {
            val c = LocalColours.current
            Text(stop.name, color = c.text, style = Type.large)
            charger?.let {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Sign(R.drawable.ic_zap, c.charge)
                    Text("${it.powerKw.roundToInt()} kW", color = c.charge, style = Type.strong)
                    Text(plugName(it.plug), Modifier.padding(start = 6.dp), c.muted, style = Type.text)
                }
            }
            if (!stop.validStep) Message("The battery does not reach this stop with enough left.", bad = true)
            val facts = listOfNotNull(
                stop.arrivalPercent?.let { "Arrive" to listOfNotNull(level(it), time?.first?.let { t -> clock(t, state.planStart) }).joinToString(", ") },
                stop.departurePercent?.takeIf { state.chosenStop < stops.lastIndex }?.let { "Leave" to listOfNotNull(level(it), time?.second?.let { t -> clock(t, state.planStart) }).joinToString(", ") },
                charger?.let { "Charging" to duration(stop.chargeMinutes) },
                "From the start" to kilometres(stops.take(state.chosenStop + 1).sumOf { it.distanceM }),
            )
            facts.chunked(2).forEach { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { (name, value) -> CardBox(Modifier.weight(1f)) { Text(name, color = c.muted, style = Type.small); Text(value, color = c.text, style = Type.large) } }
                    if (pair.size == 1) Box(Modifier.weight(1f))
                }
            }
        },
        body = {
            charger?.network?.let { network ->
                Heading("$network in your plans")
                NetworkChoice(network, state, model)
            }
            charger?.let { Credits(listOf(it.attribution)) }
        },
        foot = if (state.busy == null && !state.changed) null else { { if (state.busy != null) Waiting(state, model) else PlanButton(state, model, "Plan again") } },
    )
}

// ---- Driving

/** Google's guidance above, yabrp's battery below. Big buttons only, because the car moves (design 5.7). */
private fun drivePage(state: AppState, drive: Drive, live: DriveState, model: Model) = SheetPage(
    "drive", first = Stand.LOW,
    head = { Text(drive.message ?: driveTitle(live), color = LocalColours.current.text, style = Type.title) },
    summary = { DrivePanel(live) },
    body = { StopList(state.plan?.plan?.stops.orEmpty(), null, state.planStart) { model.back() } },
    foot = { DriveButtons(live, drive.arrived) { model.back() } },
)

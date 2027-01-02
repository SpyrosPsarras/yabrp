package yabrp.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getAllSemanticsNodes
import android.os.SystemClock
import androidx.compose.runtime.DisposableEffect
import android.view.WindowManager
import android.graphics.Color.TRANSPARENT as Transparent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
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
import androidx.compose.runtime.key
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.delay
import yabrp.android.drive.BatteryCover
import yabrp.android.drive.BatteryPill
import yabrp.android.drive.CameraSign
import yabrp.android.drive.DemoButton
import yabrp.android.drive.DriveFacts
import yabrp.android.drive.DriveState
import yabrp.android.drive.DriveStrip
import yabrp.android.drive.KeptQuestion
import yabrp.android.drive.LocationQuestion
import yabrp.android.drive.driveGoal
import yabrp.android.drive.follows
import yabrp.android.drive.isOver
import yabrp.android.drive.others
import yabrp.android.drive.NextTurn
import yabrp.android.drive.OTHER_ROADS
import yabrp.android.drive.OfflinePill
import yabrp.android.drive.WentOnPill
import yabrp.android.drive.SpeedPill
import yabrp.android.drive.StartBattery
import yabrp.android.drive.GoalCard
import yabrp.android.drive.GuessCard
import yabrp.android.drive.goal
import yabrp.android.drive.missed
import yabrp.android.drive.TurnCard
import yabrp.android.drive.asStop
import yabrp.android.drive.askThenDrive
import yabrp.android.drive.askThenPlan
import yabrp.android.drive.atCharger
import yabrp.android.drive.atPort
import yabrp.android.drive.drivePage
import yabrp.android.drive.driveScene
import yabrp.android.drive.driving
import yabrp.android.drive.sceneKey
import yabrp.shared.api.SearchResult
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.StayCharge
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.asking
import kotlin.math.roundToInt

@Composable
fun YabrpApp(model: Model) {
    val app = LocalContext.current.driving
    val locked by app.locked.collectAsState()
    val asked by model.state.collectAsState()
    // The one place that chooses the screen. While the car moves it is the drive, whatever else asked to be shown.
    val state = if (locked) asked.copy(screen = Screen.NAVIGATION) else asked
    val drive by Guidance.state.collectAsState()
    val raw by LocalContext.current.driving.live.state.collectAsState()
    val context = LocalContext.current
    val root = LocalView.current as? RootForTest
    val finger = remember(root) {
        Finger({ context.walkLog { it } }) { at ->
            root?.semanticsOwner?.getAllSemanticsNodes(mergingEnabled = false).orEmpty().any { SemanticsActions.OnClick in it.config && at in it.boundsInRoot }
        }
    }
    val live = raw.afterFinger(finger)
    val dark = when (state.look) { Look.DARK -> true; Look.LIGHT -> false; Look.DEVICE -> isSystemInDarkTheme(); Look.HOUR -> nightNow(state) }
    val activity = LocalActivity.current as ComponentActivity
    val pages = rememberSaveable(saver = PAGES) { PageStack() }
    // The chargers of a place were for Excluded chargers, so that page comes back.
    LaunchedEffect(state.backToExcluded) {
        if (!state.backToExcluded) return@LaunchedEffect
        listOf(Page.SETTINGS, Page.CHARGING, Page.EXCLUDED).forEach(pages::open)
        model.backedToExcluded()
    }
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(locked, asked.screen, pages.open) {
        // Only a tap needs an answer. A page that was open when the car began to move just goes.
        val tapped = held
        held = locked
        if (!locked || asked.screen == Screen.NAVIGATION && !pages.open) return@LaunchedEffect
        // Also when the car stands again, nothing may jump up that somebody opened while it moved.
        pages.close()
        model.openNavigation()
        if (tapped) app.turnedAway.value = true
    }
    val screenOn by app.screenOn.collectAsState()
    // Android looks at it only while yabrp is in front.
    LaunchedEffect(screenOn) { if (screenOn) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    // A drive runs on when the user looks at something else, so every other page says so.
    val strip = live.running && !locked && (state.screen != Screen.NAVIGATION || pages.open)
    // The icons of the status bar must stand out from the app, not from the device setting. The strip is light in the dark look, and the other way round.
    LaunchedEffect(dark, strip) { activity.enableEdgeToEdge(SystemBarStyle.auto(Transparent, Transparent) { dark != strip }, SystemBarStyle.auto(Transparent, Transparent) { dark }) }
    YabrpTheme(dark) {
        BackHandler(state.screen != Screen.HOME && (state.connected || state.screen != Screen.SETUP)) { if (locked) app.turnedAway.value = true else model.back() }
        // A drive can start or end in the car too.
        LaunchedEffect(live.running) {
            if (live.running) model.openNavigation() else if (state.screen == Screen.NAVIGATION) model.back()
        }
        // The question about the battery comes first, whatever is open.
        LaunchedEffect(live.running && live.notice != null && live.low != null) { if (live.running && live.notice != null && live.low != null) { pages.close(); model.openNavigation() } }
        CompositionLocalProvider(LocalFinger provides finger) { Column(Modifier.fillMaxSize().background(LocalColours.current.panel).then(finger.watch)) {
            if (strip) DriveStrip(live) { pages.close(); model.openNavigation() }
            Box(Modifier.weight(1f).then(if (strip) Modifier.consumeWindowInsets(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)) else Modifier)) {
                when (state.screen) {
                    Screen.SETUP -> SetupScreen(state, model)
                    Screen.CAR -> FirstCarScreen(state, model)
                    // What lies under an open page is not there for TalkBack.
                    else -> MapScreen(if (state.screen == Screen.STOP && state.stopFrom == Screen.NAVIGATION && live.running) state.copy(plan = live.plan, shown = 0) else state, drive, live, model, pages, strip, if (pages.open) Modifier.clearAndSetSemantics { } else Modifier)
                }
                if (!locked && state.screen != Screen.SETUP && state.screen != Screen.CAR) Pages(pages, state, model)
            }
        } }
        if (asksLocation(state, live.running || drive.running)) LocationQuestion(model)
        app.keptTo.collectAsState().value?.let { KeptQuestion(it, app::goOnWithKept) }
        if (app.canDemo) BatteryCover(app.batteryTest)
    }
}

/** Once, also after an update from a version that did not ask. Never over a running drive. */
fun asksLocation(state: AppState, driving: Boolean) = state.connected && state.location == null && !driving

/** Every screen with the map. The map stays the same one, and only the sheet changes. */
@Composable
private fun MapScreen(state: AppState, drive: Drive, live: DriveState, model: Model, pages: PageStack, strip: Boolean, modifier: Modifier) {
    val app = LocalContext.current.applicationContext as App
    val page = when (state.screen) {
        Screen.FORM -> tripPage(state, model, pages)
        Screen.SEARCH -> searchPage(state, model) { place ->
            // A search from another app begins a trip of its own, also over the page of the drive.
            if (!live.running || state.searchFrom != Screen.NAVIGATION || state.begins) return@searchPage false
            app.driving.live.goTo(Stop(place.lat ?: return@searchPage false, place.lon ?: return@searchPage false, place.label))
            model.openNavigation()
            true
        }
        Screen.ALTERNATIVES -> alternativesPage(state, model)
        Screen.CHARGERS -> chargersPage(state, model) { found ->
            if (live.running && state.finderFrom == Screen.NAVIGATION) { app.driving.live.goTo(Stop(found.lat, found.lon, found.charger.name, chargeHere = true)); model.openNavigation() } else model.take(found)
        }
        Screen.SPOT -> spotPage(state, model)
        Screen.PLAN -> planPage(state, drive, live, model, pages)
        Screen.STOP -> stopPage(state, live, model)
        Screen.NAVIGATION -> drivePage(live, drive, state.sound, model)
        else -> homePage(state, model, pages)
    }
    var again by remember { mutableIntStateOf(0) }
    // Google's own map does not tell when the user moves it.
    var moved by remember(state.screen, state.plan?.id, state.map) { mutableStateOf(state.map == MapKind.GOOGLE) }
    val planned = state.screen == Screen.PLAN || state.screen == Screen.ALTERNATIVES || state.screen == Screen.STOP
    val drives = state.screen == Screen.NAVIGATION && live.running
    val wish = state.roadWish.takeIf { state.screen == Screen.FORM && state.busy == null }
    // A moment, because the user can still be moving stops.
    LaunchedEffect(wish) { if (wish != null) { delay(600); model.loadRoad(wish) } }
    // The same for an estimate, for one that the user stays with. Not while the app is away.
    val way = state.wayWish.takeIf { (state.screen == Screen.ALTERNATIVES || state.screen == Screen.PLAN) && state.busy == null && !live.running }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(way, state.shown, state.plan?.id) { if (way != null) { delay(600); lifecycle.withResumed { model.loadWay(way) } } }
    val road = state.road?.takeIf { it.asked == state.roadWish }
    val roads by app.driving.roads.collectAsState()
    val turn by app.driving.turn.collectAsState()
    var overview by rememberSaveable { mutableStateOf(false) }
    val turning = turn?.takeIf { it.metres < 1_500 }?.turn?.lineM
    val camera = app.driving.camera.collectAsState().value?.camera
    val scene = remember(state.screen, state.plan, state.shown, state.chosenStop, state.stops, state.map, state.finder, state.spot, state.road, state.excluded, if (drives) listOf(live.sceneKey(), roads, turning, overview, camera) else null) {
        when {
            drives -> driveScene(live, roads = roads, next = turn, whole = overview, camera = camera)
            state.screen == Screen.CHARGERS -> Scene(finderPins(state, listsDriving(state, live)), state.finder?.line?.takeIf { it.size > 1 }.orEmpty())
            state.screen == Screen.SPOT -> Scene(listOfNotNull(state.spot?.let { Pin(it.lat!!, it.lon!!, R.drawable.ic_map_pin, "", it.label, chosen = true) }))
            planned -> scene(state.plan?.plan, state.alternative, state.chosenStop.takeIf { state.screen == Screen.STOP }, others = state.screen != Screen.STOP, compares = state.screen == Screen.ALTERNATIVES)
            state.screen == Screen.HOME -> Scene()
            // The road of the places as they are now, pale, because it is not a plan yet.
            else -> Scene(places(state.stops) + road?.others.orEmpty().mapIndexed { i, other -> roadPin(other, road!!.minutes, i) }, others = listOfNotNull(road?.line) + road?.others.orEmpty().map { decodePolyline(it.polyline) })
        }
    }
    // The map keeps the car and the charger out from under the card at the top.
    var cardPx by remember { mutableIntStateOf(0) }
    val follow = drives && !overview && !live.asks && !live.atCharger
    val next = turn.takeUnless { drive.running || live.asks || live.atCharger || live.atPort || it?.isOver(live) == true }
    MapWithSheet(page, modifier, strip, drives, card = { DriveCard(live, next, compact = true) }, buttons = {
        if (state.screen != Screen.NAVIGATION) MapButton(R.drawable.ic_menu, "Settings") { pages.open(Page.SETTINGS) }
        if (moved && scene.pins.isNotEmpty() && (state.mapKey == MapKey.READY || state.map != MapKind.GOOGLE) && state.screen != Screen.NAVIGATION) MapButton(R.drawable.ic_maximize, "Show the whole trip") { again++; moved = state.map == MapKind.GOOGLE }
    }) { covered, column ->
        if (state.screen == Screen.NAVIGATION && drive.running) NavigationMap((live.plan ?: state.plan)?.plan, Modifier.fillMaxSize().padding(bottom = with(LocalDensity.current) { covered.bottom.toDp() }))
        else TripMap(scene, state.mapKey, if (drives && column == null) android.graphics.Rect(covered.left, covered.top + cardPx, covered.right, covered.bottom) else covered, again, Modifier.fillMaxSize(), live.position?.let { it.lat to it.lon }?.takeIf { drives || planned && live.follows(state) }, if (planned) { i -> scene.planAt(i)?.let(model::showPlan) ?: if (i in scene.pins.indices) model.openStop(i) else Unit } else if (state.screen == Screen.CHARGERS) { i -> scene.pins.getOrNull(i)?.list?.let { state.finder?.shown?.getOrNull(it) }?.let { model.chooseFound(it.charger.id) } } else if (drives) { i -> scene.pins.getOrNull(i)?.other?.let { live.others().getOrNull(it)?.let { way -> app.driving.live.via(way.asStop()) } ?: roads.getOrNull(it - OTHER_ROADS)?.let { road -> app.driving.live.via(road.asStop(), near = true) } } } else if (state.screen == Screen.FORM && road != null) { i -> scene.pins.getOrNull(i)?.other?.let(road.others::getOrNull)?.let(model::takeRoad) } else null, driveMap(state, drives), follow, long = { lat, lon -> if (!drives) model.openSpot(lat, lon) }, move = { moved = true }, drag = when {
            drives || live.follows(state) -> null
            state.screen == Screen.FORM && road != null -> { from, to -> model.dragRoad(road.line, from, to) }
            state.screen == Screen.PLAN && state.alternative == null && scene.road.size > 1 -> { from, to -> model.dragRoad(scene.road, from, to) }
            else -> null
        }, northUp = state.northUp, pace = if (drives) (live.speedKmh ?: 0.0) to turn?.takeIf { it.turn != null }?.metres else null, fixes = app.driving.place.takeIf { drives }, hidden = pages.hidesAll(LocalConfiguration.current.screenWidthDp))
        if (drives) OnTheMap(live, next, covered, column, overview, state.sound, model, { cardPx = it }) { overview = it }
    }
}

/** Google's map draws no car of ours, so a drive with our own turns has the other one. */
fun driveMap(state: AppState, drives: Boolean) = if (drives && state.map == MapKind.GOOGLE && state.mapKey == MapKey.READY && !googleGuides(state.mapKey)) MapKind.OSM else state.map

/**
 * During a drive: the turn at the top, the battery and the speed below it, and the buttons above the sheet. On a wide screen the turn is in
 * the [column] at the left, see [MapWithSheet], and the battery and the speed are at the top of the map. [high] gets the pixels that the turn takes from the top.
 */
@Composable
private fun OnTheMap(live: DriveState, turn: NextTurn?, covered: android.graphics.Rect, column: DriveColumn?, overview: Boolean, sound: Sound, model: Model, high: (Int) -> Unit, show: (Boolean) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val density = LocalDensity.current
    fun side(pixels: Int) = with(density) { pixels.toDp() }
    val google = Guidance.state.collectAsState().value.running
    val wide = maxWidth - side(covered.left + covered.right)
    val top = Modifier.padding(start = side(covered.left) + 8.dp, top = side(covered.top) + 8.dp, end = side(covered.right) + 8.dp)
    @Composable
    fun Signs() {
        WentOnPill()
        // The drive goes on, so it is a sign and not a warning.
        if (LocalContext.current.driving.offline.collectAsState().value) OfflinePill() else if (slowNetwork.collectAsState(false).value) OfflinePill("Slow network")
    }
    AboveButtons(top.padding(bottom = side(covered.bottom) + 12.dp), above = {
        Column(Modifier.width(minOf(wide - 16.dp, if (column == null) 480.dp else wide)), Arrangement.spacedBy(8.dp)) {
            // Only the card counts for the camera. The pills are small and at the sides, where the road is not.
            if (column == null) DriveCard(live, turn, compact = false, Modifier.onSizeChanged { high(it.height + with(density) { 8.dp.roundToPx() }) })
            // Google draws its own card at the top.
            if (!google) Between { BatteryPill(live); SpeedPill(live) }
            LocalContext.current.driving.camera.collectAsState().value?.let { CameraSign(it, Modifier.align(Alignment.End)) }
        }
    }, signs = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Signs() } }) {
        if (google) BatteryPill(live)
        if (!live.asks) {
            ShareDrive(live)
            if (!google && !live.atCharger) {
                // One button, three views in turn: with the car, north at the top, the whole way.
                val north = model.state.collectAsState().value.northUp
                MapButton(if (overview) R.drawable.ic_navigate else if (north) R.drawable.ic_route else R.drawable.ic_compass, if (overview) "Follow the car" else if (north) "Show the way that is left" else "Keep north at the top") {
                    when { overview -> { model.setNorthUp(false); show(false) }; north -> show(true); else -> model.setNorthUp(true) }
                }
            }
            val icon = when (sound) { Sound.ON -> R.drawable.ic_volume_2; Sound.WARNINGS -> R.drawable.ic_volume_1; Sound.OFF -> R.drawable.ic_volume_x }
            MapButton(icon, "Sound: ${sound.label}") { model.setSound(Sound.entries[(sound.ordinal + 2) % 3]) }
        }
    }
}

/** The turn, the charger, or who leads instead. [compact] in the column at the left of a wide screen. */
@Composable
private fun DriveCard(live: DriveState, turn: NextTurn?, compact: Boolean, modifier: Modifier = Modifier) =
    Column(modifier) {
        val context = LocalContext.current
        val google = Guidance.state.collectAsState().value.running
        val driving = context.driving
        val handed by driving.handed.collectAsState()
        val leads = driving.yielded.collectAsState().value && !live.asks && !live.atCharger && !live.arrived
        // The turns lead to the charger. The arrow to the charger itself comes when none is left, or when the car has passed it.
        val goal = live.goal().takeUnless { google || live.asks }?.takeIf { turn?.turn == null || turn.turn.type == "arrive" }
        if (goal != null) GoalCard(goal, live.missed, compact)
        else if (turn != null) TurnCard(turn, live, Modifier, compact)
        else if (leads) {
            val stale = handed?.let(live::leavesMaps) == true
            DisposableEffect(stale) {
                context.walkLog { "card ${SystemClock.uptimeMillis()} ${if (stale) "New stops, Send" else "Open"}" }
                onDispose { context.walkLog { "card ${SystemClock.uptimeMillis()} gone" } }
            }
            OtherLeads(handed != null, stale, { context.leadWithMaps("card") }, context::showMaps, driving::takeTurns)
        }
        else if (live.guess && !google && !live.asks && !live.atCharger && !live.atPort && !live.arrived) GuessCard()
    }

/**
 * [above] at the top, the [signs] below it, and the [buttons] from the bottom at the right, as many as have room below [above]. The first
 * ones give way. All in one pass, because a button that moves one frame after the card lies on the speed for that frame.
 */
@Composable
private fun AboveButtons(modifier: Modifier, above: @Composable () -> Unit, signs: @Composable () -> Unit, buttons: @Composable () -> Unit) =
    Layout(listOf(above, signs, buttons), modifier.fillMaxSize()) { (first, second, third), space ->
        val loose = space.copy(minWidth = 0, minHeight = 0)
        val gap = 8.dp.roundToPx()
        val top = first.map { it.measure(loose) }
        val below = second.map { it.measure(loose) }
        val round = third.map { it.measure(loose) }
        val used = top.maxOf { it.height }
        layout(space.maxWidth, space.maxHeight) {
            top.forEach { it.placeRelative(0, 0) }
            below.forEach { it.placeRelative(0, used + gap) }
            var y = space.maxHeight
            for (button in round.asReversed()) {
                y -= button.height
                if (y < used + gap) break
                button.placeRelative(space.maxWidth - button.width - 4.dp.roundToPx(), y)
                y -= gap
            }
        }
    }

/** The chargers of a list. More than these hide each other. */
/** A list of chargers that the drive opened. Its map stays as it was: no pins to tap while the car moves. */
private fun listsDriving(state: AppState, live: DriveState) = live.running && state.finderFrom == Screen.NAVIGATION

/**
 * Every charger of the list is a pin with its kW, red when it is excluded and in the accent colour when its card is chosen. A tap chooses
 * its card. The map shows the strongest of those close together, and the others as dots.
 */
internal fun finderPins(state: AppState, driving: Boolean): List<Pin> {
    val finder = state.finder ?: return emptyList()
    // Not in the colour of the chosen charger. Without a chosen one the map shows all of them.
    val middle = finder.line.singleOrNull()?.let { (lat, lon) -> listOf(Pin(lat, lon, R.drawable.ic_map_pin, "", "Here", chosen = driving)) }.orEmpty()
    if (!driving) return middle + finder.shown.orEmpty().take(MOST_ROWS).mapIndexed { i, it ->
        Pin(
            it.lat, it.lon, R.drawable.ic_zap, if (it.charger.powerKnown) "${it.charger.powerKw.roundToInt()}" else "?", it.charger.name, charge = true,
            failed = it.charger.id in state.excluded, chosen = it.charger.id == finder.chosen, list = i, rank = it.charger.powerKw.roundToInt(),
        )
    }
    // Along a road the strongest one of each stretch, or all pins would stand in the cities.
    return middle + finder.shown.orEmpty().let { all -> if (finder.line.size == 1) all.take(25) else all.groupBy { (it.alongM * 12 / all.maxOf { last -> last.alongM + 1 }).toInt() }.values.map { some -> some.maxBy { it.charger.powerKw } } }
        .map { Pin(it.lat, it.lon, R.drawable.ic_zap, "${it.charger.powerKw.roundToInt()}", it.charger.name, charge = true) }
}

/** Dark from sunset to sunrise at the start of the trip, or in the middle of Norway. */
private fun nightNow(state: AppState): Boolean {
    val place = state.stops.firstNotNullOfOrNull { it?.lat?.let { lat -> lat to it.lon!! } } ?: (60.0 to 10.0)
    return sunHeight(place.first, place.second, System.currentTimeMillis()) < 0
}

private fun places(stops: List<Place?>) = stops.mapIndexedNotNull { i, place ->
    if (place?.lat == null || place.lon == null) null
    else Pin(place.lat, place.lon, placeIcon(i, stops.lastIndex, place), place.label.substringBefore(',').take(24), place.label)
}

private fun placeIcon(i: Int, last: Int, place: Place?) = when (i) { 0 -> R.drawable.ic_navigate; last -> R.drawable.ic_flag; else -> if (place?.meal == true) R.drawable.ic_utensils else R.drawable.ic_map_pin }

@Composable
private fun OptionsButton(pages: PageStack) = RoundButton(R.drawable.ic_sliders_horizontal, "Plan options") { pages.open(Page.OPTIONS) }

@Composable
internal fun Messages(state: AppState, model: Model) {
    NewCode(state, model)
    // The card above says it already.
    state.error?.takeUnless { state.codeRefused }?.let { Message(it, bad = true) }
    state.notice?.let { Message(it) }
}

@Composable
private fun ServerWarnings(state: AppState) = state.status?.let { status -> warnings(status).forEach { Message(it) } }

/** The car with its battery, on the first screen and under the trip. */
@Composable
private fun CarCard(state: AppState, model: Model, pages: PageStack) = CardBox {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Sign(R.drawable.ic_car)
        Text(listOfNotNull(state.vehicle?.name ?: "No car yet", state.load?.name?.lowercase()).joinToString(", "), Modifier.weight(1f), LocalColours.current.text, style = Type.strong)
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
                Modifier.weight(1f).heightIn(48.dp).clip(RoundedCornerShape(24.dp)).background(c.card).clickable(role = Role.Button, onClick = model::openNewTrip).padding(horizontal = 14.dp),
                Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
            ) {
                Box(Modifier.size(28.dp).background(c.accent, RoundedCornerShape(9.dp)), Alignment.Center) { Sign(R.drawable.ic_mark, c.onAccent, 28.dp) }
                Text("Where to?", color = c.muted, style = Type.text)
            }
            OptionsButton(pages)
        }
    },
    summary = {
        Messages(state, model)
        if (state.error != null && state.status == null) WideButton("Check the server again", tap = model::refresh)
        if (state.places.isNotEmpty() || state.trips.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            if (state.trips.isNotEmpty()) SignChip(R.drawable.ic_route, "Saved trips") { pages.open(Page.SAVED) }
            state.places.forEach { (name, place) ->
                SignChip(when (name) { "Home" -> R.drawable.ic_house; "Work" -> R.drawable.ic_briefcase; else -> R.drawable.ic_bookmark }, name) { model.goTo(place) }
            }
        }
        CarCard(state, model, pages)
    },
    body = {
        // The newest first. A tap on the one before makes it the newest.
        val trips = listOfNotNull(state.asOld?.let { it.stops to model::goOnWithTrip }, state.before?.let { it.stops to model::openBefore })
        if (trips.isNotEmpty()) ListBox(trips.map { (stops, open) -> { Item(R.drawable.ic_history, "${stops.first()!!.short} to ${stops.last()!!.short}", second = between(stops), tap = open) } })
        ServerWarnings(state)
    },
)

/** The straight distance, from the car or from the start of the trip. */
private fun away(state: AppState, result: SearchResult): String? {
    val from = state.stops.first()?.takeIf { state.searchFor > 0 }?.let { LatLon(it.lat ?: return null, it.lon ?: return null) } ?: return null
    return kilometres(distanceM(from, LatLon(result.lat, result.lon)))
}

private val Place.short get() = label.substringBefore(',')

/** "via Hamar" or "3 stops", so that nobody opens a trip with stops that he forgot. Null without one. */
private fun between(stops: List<Place?>) = stops.drop(1).dropLast(1).filterNotNull().let { if (it.size > 1) "${it.size} stops" else it.firstOrNull()?.run { "via $short" } }

// ---- Search

private fun searchPage(state: AppState, model: Model, instead: (Place) -> Boolean): SheetPage {
    val question = when (state.searchFor) { 0 -> "Where do you start?"; state.stops.lastIndex -> "Where to?"; else -> "Stop on the way" }
    return SheetPage(
        "search ${state.searchFor}", full = true,
        head = {
            val c = LocalColours.current
            var text by rememberSaveable { mutableStateOf(state.searchText) }
            val focus = remember { FocusRequester() }
            val done = closesKeyboard()
            LaunchedEffect(Unit) { if (state.results == null) focus.requestFocus() }
            // A free search server gets one call when the typing stops, not one for each letter, and none while nobody sees yabrp.
            val life = LocalLifecycleOwner.current.lifecycle
            LaunchedEffect(text, state.searchesTyping) {
                if (!state.searchesTyping || text.trim().length < LEAST_LETTERS) return@LaunchedEffect
                delay(TYPING_MS)
                life.withResumed { if (model.state.value.searchText == text.trim()) model.search(text) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(48.dp).background(c.card, RoundedCornerShape(24.dp)).padding(horizontal = 14.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Sign(R.drawable.ic_search, c.muted)
                    BasicTextField(
                        text, { text = it; model.type(it) }, Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = question }, singleLine = true,
                        textStyle = Type.text.copy(color = c.text), cursorBrush = SolidColor(c.accent), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions { done(); model.search(text) },
                        decorationBox = { field -> Box { if (text.isEmpty()) Text(question, color = c.muted, style = Type.text); field() } },
                    )
                    // In the strip above the keyboard its own search key does it.
                    if (text.isNotBlank() && !LocalStrip.current) Text("Search", Modifier.clip(CircleShape).clickable(role = Role.Button) { done(); model.search(text) }.padding(8.dp, 12.dp), c.accent, style = Type.strong)
                }
                RoundButton(R.drawable.ic_close, "Close the search") { model.back() }
            }
        },
        summary = {
            // Only a letter changes the rows. The places of the user stay as they are until then, and what comes later goes below them, so
            // that a tap never lands on another row than the one that the user saw. The keys end a touch on a row that goes away.
            val own = remember(state.searchText) { ownPlaces(state, state.searchText) }
            if (own.isNotEmpty()) ListBox(own.map { mine ->
                { key(mine.place.label) { Item(mine.icon, mine.name, value = mine.sort.takeIf { state.searchText != "" }.orEmpty(), end = null) { if (!instead(mine.place)) model.pick(mine.place) } } }
            })
            val results = state.results
            val found = results?.filter { result -> own.none { same(result, it) } }
            when {
                state.busy != null -> {
                    Text(state.busy, color = LocalColours.current.muted, style = Type.text)
                    LinearProgressIndicator(Modifier.fillMaxWidth(), LocalColours.current.accent, LocalColours.current.control)
                }
                found == null -> if (state.searchText == "") Note("Google Maps: Share, yabrp", "You can also find the place in Google Maps, tap Share there and choose yabrp.")
                results.isEmpty() -> Message("Nothing found for \"${state.searchText}\".\nCheck the spelling, or add the city or country.")
                found.isNotEmpty() -> ListBox(found.map { result ->
                    { key(result.label, result.lat, result.lon) { Item(R.drawable.ic_map_pin, result.label.substringBefore(','), second = details(result, away(state, result)), end = R.drawable.ic_info, more = "More about ${result.label.substringBefore(',')}" to { model.openSpot(result) }) { if (!instead(Place(result.label.substringBefore(','), result.lat, result.lon))) model.pick(result) } } }
                })
            }
            Messages(state, model)
        },
    )
}

@Composable
internal fun Waiting(state: AppState, model: Model) {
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
        Messages(state, model)
        TripList(state, model, pages)
        Between {
            PlainButton(R.drawable.ic_add, "Add stop", model::addStop)
            PlainButton(R.drawable.ic_arrow_up_down, "Reverse", model::reverse)
        }
    },
    body = {
        state.road?.takeIf { it.asked == state.roadWish }?.let { road ->
            Note("${duration(road.minutes)} · ${kilometres(road.metres)}", "Without charging." + if (state.map == MapKind.OSM) " Hold the road on the map and pull it to go another way." else "")
        }
        CarCard(state, model, pages)
        ServerWarnings(state)
    },
    foot = { if (state.busy != null) Waiting(state, model) else PlanButton(state, model, "Plan") },
)

@Composable
private fun PlanButton(state: AppState, model: Model, text: String) {
    val app = LocalContext.current.applicationContext as App
    // The model says what is wrong when the user refuses.
    val ask = askThenPlan(model::plan)
    WideButton(text, main = true) {
        val missing = state.stops.indexOfFirst { it == null || it.lost }
        when {
            missing >= 0 -> { model.openSearch(missing); state.stops[missing]?.let { model.search(it.label) } }
            HERE in state.stops && !app.mayLocate -> ask()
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
                    Sign(if (place?.charger != null) R.drawable.ic_zap else placeIcon(i, last, place), if (place?.charger != null) c.charge else c.muted)
                    Text(place?.label ?: if (i == 0) "Choose a start" else "Choose a place", color = if (place == null) c.muted else c.text, style = Type.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val name = when (i) { 0 -> "the start"; last -> "the destination"; else -> "stop $i" }
                RoundButton(R.drawable.ic_ellipsis_vertical, "More for $name", color = androidx.compose.ui.graphics.Color.Transparent, dot = i == 0 && state.leaveAt != null || i == last && state.arriveBy != null || place?.wish?.empty == false) { pages.open(Page.PLACE, i) }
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
            summary = { Messages(state, model); Message(reason, bad = true, title = title) },
            foot = { if (state.busy != null) Waiting(state, model) else if (state.changed) PlanButton(state, model, "Plan again") else WideButton("Change the trip") { model.back() } },
        )
    }
    val here = live.follows(state)
    return SheetPage(
        "plan ${state.plan.id}", first = Stand.LOW,
        head = {
            TopRow(plan.stops.last().name.substringBefore(','), back, {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // During a drive only what is left of it. Before the first position that is the plan.
                    (if (here && live.status != null) askShareDrive(live) else askShare(state))?.let { RoundButton(R.drawable.ic_share_2, "Share", tap = it) }
                    OptionsButton(pages)
                }
            })
        },
        summary = {
            if (here) DriveFacts(live)
            Messages(state, model)
            drive.message?.takeIf { !drive.running }?.let { Message(it, bad = true) { WideButton("OK", tap = Guidance::clearMessage) } }
            live.message?.takeIf { !live.running }?.let { Message(it, bad = true) }
            problem(plan)?.let { (title, reason) -> Message(reason, bad = true, title = title) }
            Summary(state, model)
            if (!here && !state.changed) SpeedTips(state, plan, model)
        },
        body = {
            if (!here) PlanActions(state, model)
            val other = state.alternative
            (if (other == null || other.estimated) plan.note else other.note)?.let { Message("$it.") }
            if (other == null && plan.estimated) Message("~ Estimate\nThe road to the chargers was not checked.")
            if (other?.estimated == true) Message("~ Estimate\n${if (other.polyline == null) "The dotted line is the road of the best plan." else "yabrp checks time and battery when you use it."}")
            val totals = other?.totals ?: plan.totals
            val times = totals?.let { schedule(state.shownStops, it, state.planStart) }
            StopList(state.shownStops, times, state.planStart, { i -> state.placeOf(i)?.let { state.stops[it]?.wish?.empty == false } == true }, state, model)
            Heading("Battery along the way")
            BatteryChart(state)
            if (times != null) { Heading("All numbers"); Numbers(state.shownStops, times, state.planStart) }
            Credits(state.plan.plan.sources)
        },
        foot = {
            when {
                state.busy != null -> Waiting(state, model)
                state.changed -> PlanButton(state, model, "Plan again")
                here -> WideButton("Back to the drive", main = true, icon = R.drawable.ic_navigate, tap = model::openNavigation)
                problem(plan) != null -> WideButton("Change the trip") { model.back() }
                // A month or typed weather is for trying. The road has the weather of today.
                plan.weatherToTry && state.alternative == null -> WideButton(WITH_FORECAST, main = true, icon = R.drawable.ic_cloud_sun, tap = model::planWithForecast)
                // Start drive here would drive the best plan, not the one on the screen.
                state.alternative != null -> WideButton(if (state.alternative?.estimated == true) "Check and use this plan" else "Use this plan", main = true) { model.useAlternative(state.shown - 1) }
                else -> NavigateButton(state, live, model)
            }
        },
    )
}

/** Slower and still sooner there, because the car charges less. One tap takes it for this trip. */
@Composable
private fun SpeedTips(state: AppState, plan: yabrp.shared.plan.Plan, model: Model) {
    val tip = plan.slower
    if (tip != null && state.alternative == null) ListBox(listOf({
        Item(R.drawable.ic_turtle, "Max ${tip.maxSpeedKmh} km/h, ${duration(tip.savedMinutes)} faster", second = "${duration(tip.totalMinutes)} · ${if (tip.chargeStops == 1) "1 charge stop" else "${tip.chargeStops} charge stops"}") { model.tripSpeed(tip.maxSpeedKmh) }
    }))
    state.tripKmh?.let { kmh -> ListBox(listOf({ Item(R.drawable.ic_turtle, "This trip with at most $kmh km/h", second = "Tap to take the limit away", end = R.drawable.ic_close) { model.tripSpeed(null) } })) }
}

/** The total of each plan. A swipe or the buttons go to the next one. */
@Composable
private fun Summary(state: AppState, model: Model) {
    val c = LocalColours.current
    val plan = state.plan!!.plan
    val all = listOf(plan.totals ?: return) + plan.alternatives.map { it.totals }
    // When to leave, at the very top: the answer to Arrive by.
    leaveText(plan, all[state.shown.coerceIn(all.indices)].totalMinutes, System.currentTimeMillis(), own = state.shown == 0)?.let { (text, late) ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Sign(R.drawable.ic_navigate, if (late) c.bad else c.accent, 24.dp, "When to leave")
            Text(text, color = if (late) c.bad else c.text, style = Type.large)
        }
    }
    val pager = rememberPagerState(state.shown) { all.size }
    LaunchedEffect(state.shown) { if (pager.currentPage != state.shown) pager.animateScrollToPage(state.shown) }
    LaunchedEffect(pager) { snapshotFlow { pager.settledPage }.collect { if (it != model.state.value.shown) model.showPlan(it) } }
    HorizontalPager(pager, pageSpacing = 12.dp) { i ->
        val other = plan.alternatives.getOrNull(i - 1)
        val stops = other?.stops ?: plan.stops
        CardBox {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text((if (other?.estimated == true) "~" else "") + duration(all[i].totalMinutes), color = c.text, style = Type.large)
                Box(Modifier.weight(1f), Alignment.CenterEnd) {
                    Badge(if (other != null) tag(plan, other) ?: "Estimate" else if (plan.status == PlanStatus.OK) "Best plan" else "Does not work", bad = i == 0 && plan.status != PlanStatus.OK)
                }
            }
            TotalFacts(stops, all[i])
            // Brighter than the numbers above, because they are not those of a drive today.
            triedWeather(state)?.let {
                Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) { Sign(R.drawable.ic_cloud_sun, c.accent, 22.dp, "Weather"); Text(it, color = c.text, style = Type.strong) }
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
private fun StopList(stops: List<PlanStop>, times: List<Pair<Long, Long>>?, start: Long, edited: (Int) -> Boolean, state: AppState, model: Model) = Column {
    val c = LocalColours.current
    val open = { i: Int -> model.openStop(i) }
    stops.forEachIndexed { i, stop ->
        if (i > 0) Way(stop, times?.get(i - 1)?.second, start)
        val time = times?.get(i)?.let { clock(if (i == 0) it.second else it.first, start) }.orEmpty()
        CardBox(color = if (stop.validStep) c.card else c.badSoft, tap = { open(i) }) {
            val charger = stop.charger
            if (charger == null || stop.chargesNear) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Sign(stopIcon(stops, i))
                    Text(stop.name.substringBefore(',').ifBlank { "Unnamed place" }, Modifier.weight(1f), c.text, style = Type.strong)
                    if (edited(i)) Dot()
                    Text(time, color = c.muted, style = Type.text)
                }
                // With large text the stay goes below the battery, whole.
                FlowRow(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp), Arrangement.spacedBy(4.dp)) {
                    if (charger == null) Row(Modifier.align(Alignment.CenterVertically), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                        Sign(R.drawable.ic_battery_medium)
                        Text(level(stop.arrivalPercent ?: stop.departurePercent), color = c.text, style = Type.strong)
                    }
                    val stay = stop.stayMinutes ?: stop.waitMinutes
                    if (stay >= 1) Row(Modifier.align(Alignment.CenterVertically), Arrangement.spacedBy(if (charger == null) 6.dp else 10.dp), Alignment.CenterVertically) {
                        Sign(R.drawable.ic_clock, c.muted, if (charger == null) 18.dp else 24.dp)
                        Text("stay ${duration(stay)}", color = c.muted, style = Type.text)
                    }
                    val place = state.placeOf(i)
                    val how = (place?.let { state.stops[it]?.wish } ?: StopWish()).staying(state.staying.usual)
                    if (charger == null && i in 1 until stops.lastIndex && how != StayCharge.NEVER) {
                        if (stop.chargersNear.isNotEmpty()) NearHint(stop.chargersNear.size, stay >= 1) { open(i) }
                        else if (stay >= LEAST_STAY || how == StayCharge.ALWAYS) SignChip(R.drawable.ic_zap, "No charger near") { model.openNear(Place(stop.name, stop.lat, stop.lon), after = place) }
                    }
                }
                // Light on the card, because a charge in the middle of a stay is easy to miss.
                if (charger != null) FlowRow(Modifier.padding(top = 8.dp).fillMaxWidth().background(c.control, RoundedCornerShape(12.dp)).padding(10.dp, 8.dp), Arrangement.spacedBy(14.dp), Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Sign(R.drawable.ic_battery_charging, c.charge)
                        Text("${level(stop.arrivalPercent)} to ${level(stop.departurePercent)}", color = c.text, style = Type.strong)
                    }
                    stop.endedBy(state.placeOf(i)?.let { state.stops[it]?.wish } ?: StopWish(), state.staying.most)?.let { Text(it, Modifier.align(Alignment.CenterVertically), c.text, style = Type.text) }
                    NearCharge(charger, stop.walkM ?: 0, walk = c.text)
                }
                stop.stayHint?.takeIf { i in 1 until stops.lastIndex }?.let { hint -> Box(Modifier.padding(top = 8.dp)) { SignChip(R.drawable.ic_zap, hint.words) { model.takeHint(i, hint) } } }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Sign(R.drawable.ic_zap, c.charge)
                    Text("${charger.powerKw.roundToInt()} kW", color = c.charge, style = Type.strong)
                    Text(plugs(charger.plugs).orEmpty(), Modifier.weight(1f).padding(start = 8.dp), c.muted, style = Type.text)
                    if (edited(i)) Dot()
                    Text(time, color = c.muted, style = Type.text)
                }
                Text(charger.network ?: stop.name.ifBlank { "Charger" }, Modifier.padding(top = 6.dp), c.text, style = Type.strong)
                if (charger.network != null && charger.network != stop.name) Text(stop.name, color = c.muted, style = Type.small)
                Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Sign(R.drawable.ic_battery_charging)
                    Text("${level(stop.arrivalPercent)} to ${level(stop.departurePercent)}", color = c.text, style = Type.strong)
                    Text(duration(stop.chargeMinutes) + if (stop.waitMinutes >= 1) ", then wait ${duration(stop.waitMinutes)}" else "", color = c.muted, style = Type.text)
                }
            }
        }
    }
}

/** This stop has a wish of the user. */
@Composable
private fun Dot() = Box(Modifier.size(8.dp).background(LocalColours.current.accent, CircleShape).semantics { contentDescription = "Changed by you" })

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
private fun NavigateButton(state: AppState, live: DriveState, model: Model) {
    val response = state.plan ?: return
    val activity = LocalActivity.current!!
    val app = activity.applicationContext as App
    val ask = askThenDrive {
        app.driving.begin(response, activity)
        if (app.driving.live.state.value.running) model.openNavigation()
    }
    if (live.running) {
        WideButton("End the drive to ${driveGoal(live)} and start this one", main = true, icon = R.drawable.ic_navigate, tap = ask)
        DemoButton(response, Modifier.fillMaxWidth().padding(top = 8.dp)) { model.openNavigation() }
    } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WideButton(if (googleGuides(state.mapKey)) "Navigate" else "Start drive", Modifier.weight(1.4f), main = true, icon = R.drawable.ic_navigate, tap = ask)
        DemoButton(response, Modifier.weight(1f))
    }
    if (!googleGuides(state.mapKey) && response.plan.turns.isEmpty()) Note("No turns", "The roads of your server come without turns.")
}

// ---- One stop

/** Minutes. The server charges near a stop only for a stay this long, unless the user says always. */
private const val LEAST_STAY = 20

/** A meal, as a stay that the user can change on the new stop. */
private const val EAT_MINUTES = 45

private fun stopPage(state: AppState, live: DriveState, model: Model): SheetPage {
    val stops = state.shownStops
    val stop = stops.getOrNull(state.chosenStop) ?: return planPage(state, Drive(), live, model, PageStack())
    val charger = stop.charger
    // A place of the user where the car charges nearby is still that place.
    val own = charger?.takeIf { !stop.chargesNear }
    val title = own?.network ?: stop.name.substringBefore(',')
    val totals = state.alternative?.totals ?: state.plan?.plan?.totals
    val time = totals?.let { schedule(stops, it, state.planStart)[state.chosenStop] }
    return SheetPage(
        "stop ${state.chosenStop}",
        head = { TopRow(title, null, { RoundButton(R.drawable.ic_close, "Close this stop") { model.back() } }) },
        summary = {
            val c = LocalColours.current
            if (stop.name != title) Text(stop.name, color = c.text, style = Type.large)
            charger?.let {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Sign(R.drawable.ic_zap, c.charge)
                    Text("${it.powerKw.roundToInt()} kW", color = c.charge, style = Type.strong)
                    Text(listOfNotNull(plugName(it.plug), plugs(it.plugs)).joinToString(" · "), Modifier.padding(start = 6.dp), c.muted, style = Type.text)
                }
                stop.walkM?.let { metres -> Fact(R.drawable.ic_footprints, "$metres m · ${it.network ?: it.name}", "Walk") }
                NearFacts(it)
            }
            // Above the numbers and the choices, because it changes them all. One tap, and the trip is planned with it.
            val food = own?.near?.firstOrNull { it.kind == "food" && it.lat != null }
            if (food != null && state.chosenStop in 1 until stops.lastIndex && !live.follows(state)) ListBox(listOf {
                Item(R.drawable.ic_utensils, "Eat here", second = "${food.name ?: "Food"} · ${food.metres} m · $EAT_MINUTES min") { model.eatNear(state.chosenStop, food, EAT_MINUTES); model.back(); model.plan() }
            })
            if (!stop.validStep) Message("Battery too low here.\nThe battery does not reach this stop with enough left.", bad = true)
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
            val i = state.chosenStop
            if (live.follows(state)) {
                // Changing numbers is not for the road. Another charger is one tap, and then a question.
                val driving = LocalContext.current.driving
                if (charger != null && live.ahead.any { it.index == i }) {
                    WideButton("Use another charger", icon = R.drawable.ic_replace) { driving.live.without(charger.id); model.openNavigation() }
                    // For every plan from now on, and this drive asks for another one.
                    WideButton(NEVER, icon = R.drawable.ic_ban) { model.exclude(charger); driving.live.without(charger.id); model.openNavigation() }
                }
                // The destination stays, and so does a stop that is behind the car.
                if (stop.kind == StopKind.STOP && live.ahead.any { it.index == i } && state.status?.takes("leaveOut") == true) ListBox(listOf {
                    Item(R.drawable.ic_trash_2, "Take it out of the trip", end = null) { driving.live.leaveOut(i); model.openNavigation() }
                })
                // The car stands, or a passenger has the phone. Only the next stop, because every later one can still change.
                if (live.ahead.firstOrNull()?.index == i && i < stops.lastIndex) {
                    // An older server does not say what the stop has. Then the charger of the plan is all that is known.
                    val knows = state.status?.takes("allWishes") == true
                    val now = if (knows) StopWish.of(stop.wishes) else StopWish(chargeNear = charger?.takeIf { own == null }?.let { ChargeNear(it.id, it.plug) })
                    var wish by remember(stop.name, now) { mutableStateOf(now) }
                    StopWishes(wish, own != null, stop, time?.second, state.staying) { change -> wish = wish.change() }
                    if (wish != now) WideButton("Plan the rest with this", main = true, icon = R.drawable.ic_route) {
                        // That server keeps what nobody names, so the usual choice has to say its name.
                        val usual = state.staying.usual.takeIf { !knows && state.staying.known && wish.staying(it) == it && now.staying(it) != it }
                        driving.live.wish(Stop(stop.lat, stop.lon, stop.name, chargeHere = own != null).asking(wish.asks().let { it.copy(stayCharge = it.stayCharge ?: usual) }))
                        model.openNavigation()
                    }
                }
                return@SheetPage
            }
            if (i in 1 until stops.lastIndex) {
                val at = state.placeOf(i)
                val wish = at?.let { state.stops[it]?.wish } ?: StopWish()
                stop.stayHint?.let { hint -> ListBox(listOf { Item(R.drawable.ic_zap, hint.words, second = "About ${duration(hint.minutes)} faster") { model.back(); model.takeHint(i, hint) } }) }
                StopWishes(wish, own != null, stop, time?.second, state.staying, { model.openNear(Place(stop.name, stop.lat, stop.lon), after = at) }) { change -> model.wish(i, change) }
                if (own != null) ListBox(listOfNotNull(
                    { Item(R.drawable.ic_replace, "Use another charger here") { model.openReplace(i) } },
                    { Item(R.drawable.ic_ban, NEVER, end = null) { model.exclude(own) } },
                    if (at != null) ({ Item(R.drawable.ic_trash_2, "Take it out of the trip", end = null) { model.removeStop(at); model.back() } }) else null,
                ))
            }
            charger?.network?.let { network ->
                Heading("$network in your plans")
                NetworkChoice(network, state, model)
            }
            charger?.let { Credits(listOfNotNull(it.attribution, NEAR_CREDIT.takeIf { _ -> it.near.isNotEmpty() })) }
        },
        foot = if (state.busy == null && !state.changed) null else { { if (state.busy != null) Waiting(state, model) else PlanButton(state, model, "Plan again") } },
    )
}

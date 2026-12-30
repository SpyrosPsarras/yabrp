package yabrp.android

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarText
import androidx.car.app.model.DateTimeWithZone
import androidx.car.app.model.Distance
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.Destination
import androidx.car.app.navigation.model.Lane
import androidx.car.app.navigation.model.LaneDirection
import androidx.car.app.navigation.model.Maneuver
import androidx.car.app.navigation.model.MapController
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import androidx.car.app.validation.HostValidator
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.libraries.mapsplatform.turnbyturn.model.StepInfo
import com.google.android.libraries.navigation.NavigationViewForAuto
import java.util.TimeZone
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import yabrp.android.drive.DriveScreen
import yabrp.android.drive.DriveState
import yabrp.android.drive.Fix
import yabrp.android.drive.LiveService
import yabrp.android.drive.atCharger
import yabrp.android.drive.driveGoal
import yabrp.android.drive.driveScene
import yabrp.android.drive.driving
import yabrp.android.drive.lanesBitmap
import yabrp.android.drive.mayFollow
import yabrp.android.drive.minutesToNext
import yabrp.android.drive.rounded
import yabrp.android.drive.turnBitmap
import yabrp.shared.api.PlanResponse
import yabrp.shared.plan.Turn

class CarService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        else HostValidator.Builder(this).addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample).build()

    override fun onCreateSession(): Session = CarSession()
}

class CarSession : Session(), DefaultLifecycleObserver {
    private lateinit var map: CarMap
    private val driving get() = carContext.driving
    private val host get() = carContext.getCarService(NavigationManager::class.java)
    private val screens get() = carContext.getCarService(ScreenManager::class.java)

    /** The host knows that yabrp navigates. */
    private var told = false

    /** What yabrp was opened for. The first screen has to be there before it can be answered. */
    private var asked: GeoAsk? = null

    /**
     * Bound while the car shows yabrp, as in Google's sample of a navigation app. Android 14 lets a service with the location become a foreground
     * service only when it was started or bound while yabrp was in front. So a drive that starts in the car can keep GPS on with the phone locked.
     */
    private val holder = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = driving.tryAgain()
        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }

    init {
        lifecycle.addObserver(this)
    }

    override fun onCreateScreen(intent: Intent): Screen {
        map = CarMap(carContext)
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(map)
        host.setNavigationManagerCallback(object : NavigationManagerCallback {
            // Another navigation app took over. The plan stays, and with our own turns also the drive with its battery.
            override fun onStopNavigation() {
                told = false
                Guidance.stop()
                driving.yieldTurns()
            }

            override fun onAutoDriveEnabled() {
                driving.autoDrive = true
                Guidance.simulate()
            }
        })
        lifecycleScope.launch { combine(Guidance.state, driving.live.state.map { it.running }.distinctUntilChanged(), driving.guiding, ::Triple).collect { sync() } }
        lifecycleScope.launch { driving.turn.map { it?.run { turn to rounded(metres) } }.distinctUntilChanged().collect { tellTurn() } }
        lifecycleScope.launch { carContext.model.state.map { Triple(it.plan, it.mapKey, it.map) }.distinctUntilChanged().collect { map.refresh() } }
        // A plan that the phone makes shows at once, when nobody does something else in the car.
        lifecycleScope.launch {
            carContext.model.state.map { it.plan?.id }.distinctUntilChanged().drop(1).collect { if (it != null && screens.stackSize > 0 && screens.top is HomeScreen) screens.push(PlanScreen(carContext, map)) }
        }
        lifecycleScope.launch { if (carContext.model.state.value.plan == null) map.around(carContext.model.here()) }
        val home = HomeScreen(carContext, map)
        val ask = geoAsk(intent.action, intent.dataString)
        asked = ask
        val state = carContext.model.state.value
        // The trip of today is what the driver came for. Back goes to the other places.
        if (ask == null && state.plan != null && !state.changed && System.currentTimeMillis() - state.planStart < TODAY_MS) {
            screens.push(home)
            return PlanScreen(carContext, map)
        }
        return home
    }

    override fun onNewIntent(intent: Intent) { geoAsk(intent.action, intent.dataString)?.let(::answer) }

    /** What the Assistant or another app asked for. */
    private fun answer(ask: GeoAsk) {
        val state = carContext.model.state.value
        fun say(text: String) = CarToast.makeText(carContext, text, CarToast.LENGTH_LONG).show()
        // Without a server there is nothing to plan with, and the first screen says so.
        if (state.vehicle == null && (ask is GeoAsk.Go || ask is GeoAsk.Find)) return screens.popToRoot()
        when (ask) {
            is GeoAsk.Go -> {
                val stop = ask.how == GeoAsk.How.STOP_ON_THE_WAY && driving.live.state.value.running
                val pick = { screen: Screen, place: Place ->
                    if (stop) {
                        driving.live.goTo(yabrp.shared.plan.Stop(place.lat!!, place.lon!!, place.label))
                        openDrive()
                    } else screen.goTo(place, map, start = ask.how == GeoAsk.How.START)
                }
                if (ask.place != null) pick(screens.top, ask.place) else screens.push(SearchScreen(carContext, map, ask.words, pick))
            }
            is GeoAsk.Find -> screens.push(SearchScreen(carContext, map, ask.words))
            GeoAsk.End -> if (driving.live.state.value.running) driving.end() else say("There is no drive to end.")
            is GeoAsk.Voice -> carContext.model.setSound(if (ask.on) Sound.ON else Sound.OFF)
            GeoAsk.Follow -> map.follow(true)
            GeoAsk.Overview -> map.follow(false)
            GeoAsk.Unknown -> say("yabrp cannot do that.")
        }
    }

    override fun onCarConfigurationChanged(newConfiguration: Configuration) = map.draw()

    /** The first screen is there only now. A drive that began before the car screen opened would not show without this. */
    override fun onStart(owner: LifecycleOwner) {
        carContext.bindService(Intent(carContext, LiveService::class.java), holder, Context.BIND_AUTO_CREATE)
        sync()
        asked?.let { asked = null; answer(it) }
    }

    override fun onStop(owner: LifecycleOwner) = carContext.unbindService(holder)

    override fun onDestroy(owner: LifecycleOwner) {
        driving.autoDrive = false
        if (::map.isInitialized) map.tearDown()
    }

    private fun openDrive() {
        if (screens.top is DriveScreen) return
        screens.popToRoot()
        screens.push(DriveScreen(carContext, map))
    }

    /** Keeps the car in step with the drive, also when the phone started or ended it. */
    private fun sync() {
        if (screens.stackSize == 0) return
        val google = Guidance.state.value
        val live = driving.live.state.value.running
        val turns = google.running || driving.guiding.value
        if (!turns && told) {
            told = false
            host.navigationEnded()
        }
        if (!google.running && !live) {
            if (screens.top is DriveScreen) screens.popToRoot()
            return
        }
        openDrive()
        // Without turns yabrp does not navigate, and another app may.
        if (turns && !told) {
            host.navigationStarted()
            told = true
        }
        if (google.running) tellGoogle(google) else tellTurn()
    }

    private fun tellGoogle(drive: Drive) {
        val turn = drive.turn ?: return
        val step = turn.currentStep ?: return
        val name = drive.stops.getOrNull(drive.leg + 1)?.name ?: return
        host.updateTrip(
            Trip.Builder().addStep(carStep(step), estimate(turn.distanceToCurrentStepMeters, turn.timeToCurrentStepSeconds))
                .addDestination(Destination.Builder().setName(name).build(), estimate(turn.distanceToNextDestinationMeters, turn.timeToNextDestinationSeconds))
                .build(),
        )
    }

    /** Our own next turn, for the car's display behind the wheel (Google's rule NF-4). */
    private fun tellTurn() {
        if (!told || Guidance.state.value.running) return
        val state = driving.live.state.value
        val next = driving.turn.value
        val turn = next?.turn
        // Off the road there is no next turn until the new road is there.
        if (turn == null) return host.updateTrip(Trip.Builder().setLoading(true).build())
        val ahead = state.ahead.firstOrNull() ?: return
        val seconds = next.metres / ((state.speedKmh ?: 0.0) / 3.6).coerceAtLeast(8.0)
        host.updateTrip(
            Trip.Builder().addStep(carStep(turn), estimate(next.metres.roundToInt(), seconds.roundToInt()))
                .addDestination(Destination.Builder().setName(ahead.name.ifBlank { "Next stop" }).build(), estimate(ahead.distanceM.roundToInt(), (state.minutesToNext() * 60).toInt()))
                .build(),
        )
    }

    private companion object {
        const val TODAY_MS = 12 * 3_600_000L
    }
}

/** The plan with its stops. A car shows only a few rows, so a long plan goes on in another screen from stop [first]. [start]: drive it as soon as it is there. */
class PlanScreen(carContext: CarContext, private val map: CarMap, private val first: Int = 1, private var start: Boolean = false) : Screen(carContext) {
    private val model = carContext.model
    private val driving = carContext.driving

    /** When the plan on its way was asked for. */
    private var since = 0L

    init {
        lifecycleScope.launch {
            // The seconds that passed. They are not in a title, so each one is a refresh and no step of the five that a car allows.
            model.state.map { it.busy != null }.distinctUntilChanged().collectLatest { busy ->
                since = System.currentTimeMillis()
                while (busy) { delay(5_000); invalidate() }
            }
        }
        lifecycleScope.launch {
            model.state.map { listOf(it.plan, it.mapKey, it.map, it.busy, it.waitHint, it.error, it.changed, it.battery, it.early) }.distinctUntilChanged().collect {
                val state = model.state.value
                if (start && state.busy == null && state.error == null && state.plan != null && !state.changed) {
                    start = false
                    if (problem(state.plan.plan) == null) return@collect navigate(state.plan)
                }
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) map.only(scene())
                invalidate()
            }
        }
        lifecycleScope.launch { Guidance.state.map { it.message }.distinctUntilChanged().drop(1).collect { invalidate() } }
        lifecycleScope.launch { driving.live.state.map { it.message }.distinctUntilChanged().drop(1).collect { invalidate() } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                map.only(scene())
                map.follow(false)
            }

            override fun onStop(owner: LifecycleOwner) = map.only(null)
        })
    }

    /** Also when a drive to somewhere else runs under this screen. While a plan is on its way, the plain road, pale, with the first charger. */
    private fun scene() = model.state.value.let { state -> state.early?.takeIf { state.busy != null }?.let(::scene) ?: state.plan?.let { scene(it.plan, numbers = true) } }

    private fun scene(early: Early): Scene {
        val ends = listOfNotNull(early.line.firstOrNull()?.let { (lat, lon) -> Pin(lat, lon, R.drawable.ic_navigate, "", "Start") }, early.line.lastOrNull()?.let { (lat, lon) -> Pin(lat, lon, R.drawable.ic_flag, "", "Destination") })
        val charger = early.charger?.let { Pin(it.lat, it.lon, R.drawable.ic_zap, "~", it.charger.name, charge = true) }
        return Scene(ends + listOfNotNull(charger), others = listOf(early.line))
    }

    /** Google's rule DR-3: at once what is known, the seconds and Cancel. The titles stay, so the car takes each change as a refresh. */
    private fun planning(state: AppState, goal: String): Template {
        val early = state.early
        val charge = early?.charger?.let { listOf("~ ${it.charger.name}", "${kilometres(it.alongM)} · ${it.charger.powerKw.roundToInt()} kW") } ?: listOfNotNull("~ None".takeIf { early?.noCharge == true })
        // With Google a road costs money, so the car shows only the seconds.
        val looks = state.status?.sources.let { it != null && it != "google" }
        val rows = listOfNotNull(
            row("Planning", "${(System.currentTimeMillis() - since) / 1000} s", state.waitHint).setImage(carIcon(carContext, R.drawable.ic_clock, CarColor.DEFAULT), Row.IMAGE_TYPE_ICON),
            row("1  Charge", *charge.toTypedArray()).setImage(carIcon(carContext, R.drawable.ic_zap, carColor { it.charge }), Row.IMAGE_TYPE_ICON).takeIf { looks },
            row("B  $goal", early?.let { "${duration(it.minutes)} + charging · ${kilometres(it.metres)}" }).setImage(carIcon(carContext, R.drawable.ic_flag, CarColor.DEFAULT), Row.IMAGE_TYPE_ICON),
        )
        val list = ListTemplate.Builder().setSingleList(ItemList.Builder().apply { rows.forEach { addItem(it.build()) } }.build()).setHeader(header(goal))
        return carContext.withMap(list, map, ActionStrip.Builder().addAction(button("Cancel") { model.cancel(); finish() }).build())
    }

    /** The running drive, when it is not the one of this plan. */
    private fun other() = driving.live.state.value.takeIf { it.running && it.plan?.id != model.state.value.plan?.id }

    private fun header(title: String) = Header.Builder().setTitle(title).setStartHeaderAction(Action.BACK).build()

    override fun onGetTemplate(): Template {
        val state = model.state.value
        val goal = state.stops.lastOrNull()?.label?.substringBefore(',') ?: "your trip"
        val response = state.plan
        if (state.busy != null && (response == null || state.changed)) return planning(state, goal)
        val error = state.error
        // An old plan must not stand here as if it were the answer.
        if (error != null && (response == null || state.changed)) {
            if (HERE in state.stops && !(carContext.applicationContext as App).mayLocate) return askLocation { model.plan(early = true) }
            val text = if (state.codeRefused) "Your server has a new access code. Type it in yabrp on your phone. $LOOK_LATER" else error.substringBefore('\n')
            return MessageTemplate.Builder(text).setHeader(header("No plan to $goal")).addAction(button("Try again") { model.plan(early = true) }).addAction(button("Back") { finish() }).build()
        }
        if (response == null || response.plan.stops.isEmpty()) {
            return MessageTemplate.Builder(response?.let { problem(it.plan)?.second } ?: "There is no plan. Go back and choose where to go.").setHeader(header("No plan"))
                .apply { if (state.canPlan) addAction(button("Try again") { model.plan(early = true) }) }.addAction(button("Back") { finish() }).build()
        }
        val list = ListTemplate.Builder().setSingleList(rows(response)).setHeader(header(title(response.plan) ?: "yabrp"))
        // The phone or the battery changed the trip, so this plan is not the one to drive.
        val main = if (state.changed && state.canPlan) button("Plan again") { model.plan(early = true) }
            else if (response.plan.weatherToTry) button(WITH_FORECAST) { model.planWithForecast() } else button(if (other() != null) "Start this one" else if (googleGuides(state.mapKey)) "Navigate" else "Start drive") { navigate(response) }
        return carContext.withMap(list, map, ActionStrip.Builder().addAction(main).build())
    }

    private fun rows(response: PlanResponse): ItemList {
        val plan = response.plan
        val state = model.state.value
        val lines = stopLines(plan.stops).zip(plan.stops)
        val rows = mutableListOf<Row>()
        val trouble = Guidance.state.value.message ?: driving.live.state.value.message ?: problem(plan)?.second
        if (first == 1) {
            val totals = plan.totals
            val battery = plan.stops.first().departurePercent?.let { "Start with ${percent(it)}" } ?: "Your trip"
            rows += if (trouble != null) row("Cannot drive this plan", trouble).build()
                else if (state.changed) row("The trip changed", "Battery ${state.battery}% now. Plan it again").build()
                else row(battery, other()?.let { "Starting ends the drive to ${driveGoal(it)}" } ?: "Tap to change the battery", totals?.let { "${kilometres(it.distanceM)}, ${duration(it.totalMinutes)}" }).setOnClickListener { screenManager.push(BatteryScreen(carContext)) }.build()
        }
        val limit = carContext.rowLimit()
        val room = limit - rows.size
        val left = lines.drop(first)
        val shown = if (left.size <= room) left else left.take(room - 1)
        shown.forEachIndexed { i, (line, stop) ->
            val color = if (!stop.validStep) carColor { it.bad } else if (stop.charger != null) carColor { it.charge } else CarColor.DEFAULT
            rows += row("${line.marker}  ${line.name}", *carLines(stop).toTypedArray()).setImage(carIcon(carContext, stopIcon(plan.stops, first + i), color), Row.IMAGE_TYPE_ICON).build()
        }
        if (shown.size < left.size) {
            val more = "${left.size - shown.size} more stops"
            rows += if (!mayGoDeeper) row(more, "They come up during the drive").build()
                else Row.Builder().setTitle(more).setBrowsable(true).setOnClickListener { screenManager.push(PlanScreen(carContext, map, first + shown.size)) }.build()
        }
        return ItemList.Builder().apply { rows.forEach(::addItem) }.build()
    }

    private fun navigate(response: PlanResponse) {
        val problem = problem(response.plan)
        if (problem != null) return screenManager.push(NoteScreen(carContext, problem.second, problem.first))
        if (!driving.autoDrive && !(carContext.applicationContext as App).mayFollow) return screenManager.push(LocationScreen(carContext) { navigate(response) })
        driving.begin(response, activity = null)
        val now = driving.live.state.value
        if (!now.running) now.message?.let { screenManager.push(NoteScreen(carContext, "$it $LOOK_LATER", "The drive did not start")) }
        // The drive before this one had its screen already, so nothing opens it again.
        else if (screenManager.top !is DriveScreen) {
            screenManager.popToRoot()
            screenManager.push(DriveScreen(carContext, map))
        }
    }
}

fun button(title: String, tap: () -> Unit) = Action.Builder().setTitle(title).setOnClickListener(tap).build()

/** One of our colours, in both looks. The car picks one, and takes its own when ours is hard to read. */
fun carColor(pick: (Colours) -> Color) = CarColor.createCustom(pick(LIGHT).toArgb(), pick(DARK).toArgb())

private fun carIcon(carContext: CarContext, icon: Int, color: CarColor) = CarIcon.Builder(IconCompat.createWithResource(carContext, icon)).setTint(color).build()

fun mapActions(carContext: CarContext, map: CarMap) = ActionStrip.Builder().addAction(Action.PAN).addAction(
    Action.Builder().setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_my_location)).build()).setOnClickListener { map.camera() }.build(),
).build()

fun carStep(info: StepInfo): Step {
    // shortcut: no turn type, only Google's picture. A car cluster that draws its own arrows needs the type.
    val turn = Maneuver.Builder(Maneuver.TYPE_UNKNOWN)
    info.maneuverBitmap?.let { turn.setIcon(CarIcon.Builder(IconCompat.createWithBitmap(it)).build()) }
    val road = info.fullRoadName?.ifBlank { null }
    val step = Step.Builder(info.fullInstructionText?.ifBlank { null } ?: road ?: "Continue").setManeuver(turn.build())
    road?.let { step.setRoad(it) }
    val lanes = info.lanes.orEmpty().filter { it.laneDirections().isNotEmpty() }
    val picture = info.lanesBitmap
    if (lanes.isNotEmpty() && picture != null) {
        lanes.forEach { lane ->
            val carLane = Lane.Builder()
            lane.laneDirections().forEach { carLane.addDirection(LaneDirection.create(LaneDirection.SHAPE_UNKNOWN, it.isRecommended == true)) }
            step.addLane(carLane.build())
        }
        step.setLanesImage(CarIcon.Builder(IconCompat.createWithBitmap(picture)).build())
    }
    return step.build()
}

/** The display behind the wheel draws its own arrows, and one of them crashed on a shape that it did not know. */
fun carLane(direction: String): Int = when (direction) {
    "slight left" -> LaneDirection.SHAPE_SLIGHT_LEFT; "left" -> LaneDirection.SHAPE_NORMAL_LEFT; "sharp left" -> LaneDirection.SHAPE_SHARP_LEFT
    "slight right" -> LaneDirection.SHAPE_SLIGHT_RIGHT; "right" -> LaneDirection.SHAPE_NORMAL_RIGHT; "sharp right" -> LaneDirection.SHAPE_SHARP_RIGHT
    "uturn" -> LaneDirection.SHAPE_U_TURN_LEFT
    else -> LaneDirection.SHAPE_STRAIGHT
}

/** shortcut: a roundabout goes round as in countries that drive on the right. Tell the side from the country when somebody drives in Great Britain or Ireland. */
fun carManeuver(turn: Turn): Int {
    val left = turn.modifier?.endsWith("left") == true
    val right = turn.modifier?.endsWith("right") == true
    return when (turn.type) {
        "depart" -> Maneuver.TYPE_DEPART
        "arrive" -> Maneuver.TYPE_DESTINATION
        "roundabout", "rotary" -> if ((turn.exit ?: 0) > 0) Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW else Maneuver.TYPE_ROUNDABOUT_ENTER_CCW
        "merge" -> if (left) Maneuver.TYPE_MERGE_LEFT else if (right) Maneuver.TYPE_MERGE_RIGHT else Maneuver.TYPE_MERGE_SIDE_UNSPECIFIED
        "fork" -> if (left) Maneuver.TYPE_FORK_LEFT else if (right) Maneuver.TYPE_FORK_RIGHT else Maneuver.TYPE_STRAIGHT
        "on ramp" -> if (left) Maneuver.TYPE_ON_RAMP_SLIGHT_LEFT else if (right) Maneuver.TYPE_ON_RAMP_SLIGHT_RIGHT else Maneuver.TYPE_STRAIGHT
        "off ramp" -> if (left) Maneuver.TYPE_OFF_RAMP_SLIGHT_LEFT else if (right) Maneuver.TYPE_OFF_RAMP_SLIGHT_RIGHT else Maneuver.TYPE_STRAIGHT
        else -> when (turn.modifier) {
            "slight left" -> Maneuver.TYPE_TURN_SLIGHT_LEFT; "left" -> Maneuver.TYPE_TURN_NORMAL_LEFT; "sharp left" -> Maneuver.TYPE_TURN_SHARP_LEFT
            "slight right" -> Maneuver.TYPE_TURN_SLIGHT_RIGHT; "right" -> Maneuver.TYPE_TURN_NORMAL_RIGHT; "sharp right" -> Maneuver.TYPE_TURN_SHARP_RIGHT
            "uturn" -> Maneuver.TYPE_U_TURN_LEFT
            else -> Maneuver.TYPE_STRAIGHT
        }
    }
}

/** What stands on the sign, because the car has room for one line. */
fun cue(turn: Turn) = listOfNotNull(turn.exitNumber?.let { "Exit $it" }, turn.road, yabrp.android.drive.sign(turn)).joinToString(" ").ifEmpty { turn.text.substringBefore(" toward the charger ").substringBefore(". ") }

/** PROTOTYPE. A turn of the road server, for the car. */
fun carStep(turn: Turn): Step {
    fun icon(picture: android.graphics.Bitmap) = CarIcon.Builder(IconCompat.createWithBitmap(picture)).build()
    val type = carManeuver(turn)
    val step = Step.Builder(cue(turn)).setManeuver(Maneuver.Builder(type).apply { if (type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW) setRoundaboutExitNumber(turn.exit!!) }.setIcon(icon(turnBitmap(turn, 128, android.graphics.Color.WHITE))).build())
    if (turn.lanes.size > 1) {
        turn.lanes.forEach { lane ->
            step.addLane(Lane.Builder().apply { lane.directions.ifEmpty { listOf("straight") }.forEach { addDirection(LaneDirection.create(carLane(it), lane.good)) } }.build())
        }
        step.setLanesImage(icon(lanesBitmap(turn.lanes, 74, android.graphics.Color.WHITE)))
    }
    return step.build()
}

fun distance(metres: Int?): Distance {
    val m = (metres ?: 0).coerceAtLeast(0)
    return if (m < 1000) Distance.create((m / 10 * 10).toDouble(), Distance.UNIT_METERS) else Distance.create(m / 1000.0, Distance.UNIT_KILOMETERS_P1)
}

fun estimate(metres: Int?, seconds: Int?, text: String? = null): TravelEstimate {
    val left = (seconds ?: 0).coerceAtLeast(0).toLong()
    return TravelEstimate.Builder(distance(metres), DateTimeWithZone.create(System.currentTimeMillis() + left * 1000, TimeZone.getDefault())).setRemainingTimeSeconds(left)
        .apply { text?.let { setTripText(CarText.create(it)) } }.build()
}

/** Puts the Google map on the car screen, or the sketch when there is no key. */
class CarMap(private val carContext: CarContext) : SurfaceCallback {
    private val model = carContext.model
    private var container: SurfaceContainer? = null
    private var display: VirtualDisplay? = null
    private var window: Presentation? = null
    private var google: NavigationViewForAuto? = null
    private var map: GoogleMap? = null
    private var sketch: RouteSketch? = null
    private var keyless: KeylessMap? = null
    private var kind = MapKind.GOOGLE
    private var credit: TextView? = null
    private var free: Rect? = null

    /** What stays free also while the car shows its buttons. */
    private var stable: Rect? = null
    private var following = false
    private var car: Pair<Double, Double>? = null
    private var fix: Fix? = null

    /** The drive that the map shows, null for the plan. */
    private var live: DriveState? = null

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        container = surfaceContainer
        build()
    }

    /** The plan or the key changed. */
    fun refresh() {
        val state = model.state.value
        if (kind == driveMap(state, live != null) && (kind != MapKind.GOOGLE || (state.mapKey == MapKey.READY) == (google != null))) draw() else build()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        container = null
        tearDown()
    }

    private fun build() {
        tearDown()
        val target = container ?: return
        val surface = target.surface ?: return
        if (target.width == 0 || target.height == 0 || target.dpi == 0) return
        val screen = carContext.getSystemService(DisplayManager::class.java)
            .createVirtualDisplay("yabrp", target.width, target.height, target.dpi, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
        display = screen
        val shown = Presentation(carContext, screen.display)
        window = shown
        kind = driveMap(model.state.value, live != null)
        if (kind != MapKind.GOOGLE) {
            val view = keylessMap(kind, shown.context, target.dpi / 160f, info = false)!!
            keyless = view
            view.onNote = { Log.i(TAG, "Car map: $it") }
            shown.setContentView(view.view)
            if (kind == MapKind.OSM) {
                val text = TextView(shown.context).apply { this.text = OSM_CREDIT; textSize = 11f; setTextColor(0xFFFFFFFF.toInt()); setBackgroundColor(0x99000000.toInt()); setPadding(6, 2, 6, 2) }
                credit = text
                shown.addContentView(text, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
            }
            pad()
            draw()
        } else if (model.state.value.mapKey == MapKey.READY) {
            val view = NavigationViewForAuto(carContext)
            google = view
            view.onCreate(null)
            view.onStart()
            view.onResume()
            shown.setContentView(view)
            view.getMapAsync { ready ->
                if (google !== view) return@getMapAsync
                map = ready
                pad()
                draw()
            }
        } else {
            sketch = RouteSketch(shown.context).also(shown::setContentView)
            pad()
            draw()
        }
        shown.show()
    }

    fun tearDown() {
        map = null
        sketch = null
        keyless?.close()
        keyless = null
        credit = null
        google?.run { onPause(); onStop(); onDestroy() }
        google = null
        window?.dismiss()
        window = null
        display?.release()
        display = null
    }

    fun draw() {
        val shown = shown()
        sketch?.run { dark = carContext.isDarkMode; scene = shown; car = this@CarMap.car }
        keyless?.show(shown, carContext.isDarkMode)
        map?.show(carContext, shown, (container?.dpi ?: 160) / 160f, carContext.isDarkMode)
        camera()
    }

    /** A list has its own places on the map. */
    private var only: Scene? = null
    private var around: Scene? = null

    fun only(scene: Scene?) {
        only = scene
        draw()
    }

    /** Without a plan the map shows where the car is, and not the whole world. */
    fun around(place: Pair<Double, Double>?) {
        around = place?.let { (lat, lon) -> Scene(listOf(Pin(lat, lon, R.drawable.ic_car, "", "Your car"))) }
        draw()
    }

    private fun shown() = only ?: live?.let { driveScene(it, numbers = true, next = carContext.driving.turn.value, camera = carContext.driving.camera.value?.camera) } ?: model.state.value.plan?.let { scene(it.plan, numbers = true) } ?: around ?: Scene()

    /** With nothing to show, Europe and not the whole world. */
    private fun places() = shown().points.ifEmpty { listOf(36.0 to -8.0, 70.0 to 28.0) }

    private var asks = true

    /** Whether the question is still on the screen of the car. */
    fun asking(on: Boolean) {
        asks = on
        drive(live ?: return)
    }

    /** A question and the charging show the rest of the trip, and everything else follows the car. */
    fun drive(state: DriveState?) {
        val other = driveMap(model.state.value, live != null) != driveMap(model.state.value, state != null)
        live = state
        if (other) build()
        if (state != null) following = !(state.asks && asks) && !state.atCharger
        draw()
    }

    /** Each position of GPS. Google's map draws the car by itself. */
    fun car(position: Fix?) {
        keyless?.pace = live?.let { (it.speedKmh ?: 0.0) to carContext.driving.turn.value?.takeIf { turn -> turn.turn != null }?.metres }
        fix = position
        car = position?.let { it.lat to it.lon }
        sketch?.car = car
        keyless?.car(position, following)
    }

    fun follow(on: Boolean) {
        following = on
        camera()
    }

    @SuppressLint("MissingPermission") // Guidance runs only with the permission.
    fun camera() {
        keyless?.let { if (following && fix != null) it.car(fix, true) else { it.car(fix, false); it.fit(places()) } }
        val ready = map ?: return
        val size = container ?: return
        if (following) ready.followMyLocation(GoogleMap.CameraPerspective.TILTED)
        else ready.fit(shown().points, size.width, size.height, covered(), size.dpi / 160f)
    }

    /** How much of each side the car covers with its list and buttons. */
    private fun covered(free: Rect? = this.free): Rect {
        val area = free?.takeIf { !it.isEmpty } ?: return Rect()
        val size = container ?: return Rect()
        return Rect(area.left, area.top, (size.width - area.right).coerceAtLeast(0), (size.height - area.bottom).coerceAtLeast(0))
    }

    private fun pad() {
        val sides = covered()
        sketch?.covered = sides
        keyless?.cover(covered(stable ?: free))
        credit?.translationX = -sides.right.toFloat()
        credit?.translationY = -sides.bottom.toFloat()
        map?.setPadding(sides.left, sides.top, sides.right, sides.bottom)
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        // The page of Google would change its layout each time the car's buttons come and go.
        if (stable == stableArea) return
        stable = stableArea
        pad()
        if (keyless != null) camera()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        free = visibleArea
        pad()
        if (keyless == null) camera()
    }

    /** Only the page of Google asks something. */
    override fun onClick(x: Float, y: Float) {
        Log.i(TAG, "Car tap")
        keyless?.tap(x, y)
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        Log.d(TAG, "Car pan")
        keyless?.pan(-distanceX, -distanceY)
        map?.moveCamera(CameraUpdateFactory.scrollBy(distanceX, distanceY))
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (scaleFactor <= 0f) return
        keyless?.zoom(scaleFactor, focusX, focusY)
        val by = ln(scaleFactor) / ln(2f)
        map?.moveCamera(if (focusX >= 0 && focusY >= 0) CameraUpdateFactory.zoomBy(by, Point(focusX.toInt(), focusY.toInt())) else CameraUpdateFactory.zoomBy(by))
    }
}

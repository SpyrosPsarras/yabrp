package yabrp.android

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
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
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.libraries.mapsplatform.turnbyturn.model.StepInfo
import com.google.android.libraries.navigation.NavigationViewForAuto
import java.util.TimeZone
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import yabrp.android.drive.DriveScreen
import yabrp.android.drive.DriveState
import yabrp.android.drive.atCharger
import yabrp.android.drive.carBatteryText
import yabrp.android.drive.driveScene
import yabrp.android.drive.driving
import yabrp.android.drive.lanesBitmap
import yabrp.android.drive.turnBitmap
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.LatLon
import yabrp.shared.plan.Turn

class CarService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        else HostValidator.Builder(this).addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample).build()

    override fun onCreateSession(): Session = CarSession()
}

class CarSession : Session(), DefaultLifecycleObserver {
    private lateinit var map: CarMap
    private val host get() = carContext.getCarService(NavigationManager::class.java)
    private val screens get() = carContext.getCarService(ScreenManager::class.java)

    /** The host knows that yabrp navigates. */
    private var told = false

    init {
        lifecycle.addObserver(this)
    }

    override fun onCreateScreen(intent: Intent): Screen {
        map = CarMap(carContext)
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(map)
        host.setNavigationManagerCallback(object : NavigationManagerCallback {
            // Another navigation app took over. The plan stays.
            override fun onStopNavigation() {
                told = false
                Guidance.stop()
            }

            override fun onAutoDriveEnabled() = Guidance.simulate()
        })
        lifecycleScope.launch { combine(Guidance.state, carContext.driving.live.state.map { it.running }.distinctUntilChanged(), ::Pair).collect { (turns, live) -> sync(turns, live) } }
        lifecycleScope.launch { carContext.model.state.map { Triple(it.plan, it.mapKey, it.map) }.distinctUntilChanged().collect { map.refresh() } }
        return PlanScreen(carContext, map)
    }

    override fun onCarConfigurationChanged(newConfiguration: Configuration) = map.draw()

    /** The first screen is there only now. A drive that began before the car screen opened would not show without this. */
    override fun onStart(owner: LifecycleOwner) = sync(Guidance.state.value, carContext.driving.live.state.value.running)

    override fun onDestroy(owner: LifecycleOwner) {
        if (::map.isInitialized) map.tearDown()
    }

    /** Keeps the car in step with the guidance, also when the phone started or ended it. */
    private fun sync(drive: Drive, live: Boolean) {
        if (screens.stackSize == 0) return
        if (!drive.running && told) host.navigationEnded()
        if (!drive.running && !live) {
            told = false
            if (screens.top is DriveScreen) screens.popToRoot()
            return
        }
        if (screens.top !is DriveScreen) screens.push(DriveScreen(carContext, map))
        // Without Google's turns yabrp does not navigate, and another app may.
        if (drive.running && !told) host.navigationStarted()
        told = drive.running
        if (!drive.running) return
        val turn = drive.turn ?: return
        val step = turn.currentStep ?: return
        val name = drive.stops.getOrNull(drive.leg + 1)?.name ?: return
        host.updateTrip(
            Trip.Builder().addStep(carStep(step), estimate(turn.distanceToCurrentStepMeters, turn.timeToCurrentStepSeconds))
                .addDestination(Destination.Builder().setName(name).build(), estimate(turn.distanceToNextDestinationMeters, turn.timeToNextDestinationSeconds))
                .build(),
        )
    }
}

/** The plan with its stops. A car shows only a few rows, so a long plan goes on in another screen from stop [first]. */
class PlanScreen(carContext: CarContext, private val map: CarMap, private val first: Int = 1) : Screen(carContext) {
    private val model = carContext.model

    init {
        lifecycleScope.launch { model.state.map { Triple(it.plan, it.mapKey, it.map) }.distinctUntilChanged().drop(1).collect { invalidate() } }
        lifecycleScope.launch { Guidance.state.map { it.message }.distinctUntilChanged().drop(1).collect { invalidate() } }
        lifecycleScope.launch { carContext.driving.live.state.map { it.message }.distinctUntilChanged().drop(1).collect { invalidate() } }
        lifecycleScope.launch { model.state.map { it.carBattery?.percent?.roundToInt() }.distinctUntilChanged().drop(1).collect { invalidate() } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = map.follow(false)
        })
    }

    override fun onGetTemplate(): Template {
        val state = model.state.value
        val response = state.plan
        val start = if (first == 1) Action.APP_ICON else Action.BACK
        if (response == null || response.plan.stops.isEmpty()) {
            val text = if (!state.connected) "Open yabrp on your phone and connect it to your server."
                else response?.let { problem(it.plan)?.second } ?: "No plan yet. Plan a trip in yabrp on your phone, and it shows here."
            return MessageTemplate.Builder(text).setHeader(Header.Builder().setTitle("yabrp").setStartHeaderAction(Action.APP_ICON).build()).build()
        }
        val list = ListTemplate.Builder().setSingleList(rows(response))
            .setHeader(Header.Builder().setTitle(title(response.plan) ?: "yabrp").setStartHeaderAction(start).build())
        val actions = ActionStrip.Builder().addAction(button(if (state.mapKey == MapKey.READY) "Navigate" else "Start drive") { navigate(response) }).build()
        // Older hosts cannot show a map beside a list.
        if (carContext.carAppApiLevel < 7) return list.setActionStrip(actions).build()
        val template = MapWithContentTemplate.Builder().setContentTemplate(list.build()).setActionStrip(actions)
        if (state.mapKey == MapKey.READY || state.map != MapKind.GOOGLE) template.setMapController(MapController.Builder().setMapActionStrip(mapActions(carContext, map)).build())
        return template.build()
    }

    private fun rows(response: PlanResponse): ItemList {
        val plan = response.plan
        val lines = stopLines(plan.stops).zip(plan.stops)
        val rows = mutableListOf<Row>()
        fun row(title: String, vararg texts: String?) = Row.Builder().setTitle(title).also { row -> texts.filterNotNull().forEach { row.addText(it) } }
        val trouble = Guidance.state.value.message ?: carContext.driving.live.state.value.message ?: problem(plan)?.second
        if (first == 1) {
            val totals = plan.totals
            val battery = plan.stops.first().departurePercent?.let { "Start with ${percent(it)}" } ?: "Your trip"
            val now = model.state.value.carBattery?.let { "${percent(it.percent)} now. " + carBatteryText(it, System.currentTimeMillis()) }
            rows += if (trouble != null) row("Cannot drive this plan", trouble).build()
                else row(battery, now, totals?.let { "${kilometres(it.distanceM)}, ${duration(it.totalMinutes)}" }).build()
        }
        val limit = carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        val room = limit - rows.size
        val left = lines.drop(first)
        val shown = if (left.size <= room) left else left.take(room - 1)
        shown.forEachIndexed { i, (line, stop) ->
            val color = if (!stop.validStep) carColor { it.bad } else if (stop.charger != null) carColor { it.charge } else CarColor.DEFAULT
            rows += row("${line.marker}  ${line.name}", *carLines(stop).toTypedArray()).setImage(carIcon(carContext, stopIcon(plan.stops, first + i), color), Row.IMAGE_TYPE_ICON).build()
        }
        if (shown.size < left.size) {
            rows += Row.Builder().setTitle("${left.size - shown.size} more stops").setBrowsable(true)
                .setOnClickListener { screenManager.push(PlanScreen(carContext, map, first + shown.size)) }.build()
        }
        return ItemList.Builder().apply { rows.forEach(::addItem) }.build()
    }

    private fun navigate(response: PlanResponse) {
        val problem = problem(response.plan)
        if (problem == null) carContext.driving.begin(response, activity = null)
        else screenManager.push(NoteScreen(carContext, problem.second))
    }
}

class NoteScreen(carContext: CarContext, private val text: String) : Screen(carContext) {
    override fun onGetTemplate(): Template = MessageTemplate.Builder(text)
        .setHeader(Header.Builder().setTitle("Navigation is off").setStartHeaderAction(Action.BACK).build())
        .addAction(button("OK") { finish() }).build()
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

/** PROTOTYPE. A turn of the road server, for the car. */
fun carStep(turn: Turn): Step {
    fun icon(picture: android.graphics.Bitmap) = CarIcon.Builder(IconCompat.createWithBitmap(picture)).build()
    val step = Step.Builder(turn.text).setManeuver(Maneuver.Builder(Maneuver.TYPE_UNKNOWN).setIcon(icon(turnBitmap(turn, 128, android.graphics.Color.WHITE))).build())
    if (turn.lanes.size > 1) {
        turn.lanes.forEach { lane ->
            step.addLane(Lane.Builder().apply { lane.directions.ifEmpty { listOf("straight") }.forEach { addDirection(LaneDirection.create(LaneDirection.SHAPE_UNKNOWN, lane.good)) } }.build())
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

    /** The drive that the map shows, null for the plan. */
    private var live: DriveState? = null

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        container = surfaceContainer
        build()
    }

    /** The plan or the key changed. */
    fun refresh() {
        val state = model.state.value
        if (kind == state.map && (kind != MapKind.GOOGLE || (state.mapKey == MapKey.READY) == (google != null))) draw() else build()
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
        kind = model.state.value.map
        if (kind != MapKind.GOOGLE) {
            val view = keylessMap(kind, shown.context, target.dpi / 160f)!!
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

    private fun shown() = live?.let { driveScene(it, numbers = true) } ?: scene(model.state.value.plan?.plan, numbers = true)

    private var asks = true

    /** Whether the question is still on the screen of the car. */
    fun asking(on: Boolean) {
        asks = on
        drive(live ?: return)
    }

    /** A question and the charging show the rest of the trip, and everything else follows the car. */
    fun drive(state: DriveState?) {
        live = state
        if (state != null) following = !(state.asks && asks) && !state.atCharger
        draw()
    }

    /** The car on the sketch. Google's map draws it by itself. */
    fun car(position: LatLon?) {
        car = position?.let { it.lat to it.lon }
        sketch?.car = car
        keyless?.car(car, following)
    }

    fun follow(on: Boolean) {
        following = on
        camera()
    }

    @SuppressLint("MissingPermission") // Guidance runs only with the permission.
    fun camera() {
        keyless?.let { if (following && car != null) it.car(car, true) else { it.car(car, false); it.fit(shown().points) } }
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

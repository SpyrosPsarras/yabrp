package yabrp.android.drive

import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Alert
import androidx.car.app.model.CarColor
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.mapsplatform.turnbyturn.model.NavState
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import yabrp.android.CarMap
import yabrp.android.DARK
import yabrp.android.Drive
import yabrp.android.Guidance
import yabrp.android.button
import yabrp.android.carStep
import yabrp.android.distance
import yabrp.android.estimate
import yabrp.android.mapActions
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind

private const val ALERT_MS = 10_000L

/** The car writes in white on this card in both looks, so the ground is dark in both. */
private val CARD_GROUND = CarColor.createCustom(DARK.accentSoft.toArgb(), DARK.accentSoft.toArgb())

/** The drive in the car: Google's turns when there are any, and the battery with the next stop. */
class DriveScreen(carContext: CarContext, private val map: CarMap) : Screen(carContext) {
    private val driving = carContext.driving

    init {
        lifecycleScope.launch {
            // The car counts how often a screen changes, so it changes only when the text does.
            combine(Guidance.state, driving.live.state) { turns, state -> turns to state.takeIf { it.running }?.let { state -> carText(state).run { listOf(title, text, next, state.replanning) } } }
                .distinctUntilChanged().collect { invalidate() }
        }
        // shortcut: a new screen for each 10 m near a turn. A real car counts them, so that needs a look.
        lifecycleScope.launch { driving.turn.map { it?.run { turn to rounded(metres) } }.distinctUntilChanged().collect { invalidate() } }
        lifecycleScope.launch { driving.live.state.map { it.position }.distinctUntilChanged().collect(map::car) }
        lifecycleScope.launch { driving.live.state.map { it.notice?.run { Triple(kind, stopIndex, sinceUtc) } }.distinctUntilChanged().collect { warn() } }
        lifecycleScope.launch { driving.live.state.map { it.message }.distinctUntilChanged().collect { it?.let(::tell) } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                map.follow(true)
                driving.screenShows(phone = false)
            }

            override fun onStop(owner: LifecycleOwner) = driving.screenHides()

            override fun onDestroy(owner: LifecycleOwner) = map.car(null)
        })
    }

    private fun warn() {
        val notice = driving.live.state.value.notice ?: return carContext.getCarService(AppManager::class.java).dismissAlert(WARNING)
        show(warning(notice))
    }

    fun warning(notice: Notice): Alert = Alert.Builder(WARNING, androidx.car.app.model.CarText.create(headline(notice)), ALERT_MS).setSubtitle(androidx.car.app.model.CarText.create(notice.text))
        .addAction(button("Replan") { driving.live.replan() })
        .addAction(button(if (notice.kind == NoticeKind.SURPLUS) "OK" else "Ignore") { driving.live.ignore() }).build()

    private fun tell(message: String) = show(message(message))

    /** The car cuts off a long title, so what to do goes into the second line. */
    fun message(message: String): Alert = Alert.Builder(MESSAGE, androidx.car.app.model.CarText.create(message.substringBefore(". ")), ALERT_MS)
        .apply { message.substringAfter(". ", "").takeIf { it != "" }?.let { setSubtitle(androidx.car.app.model.CarText.create(it)) } }
        .addAction(button("OK") { driving.live.clearMessage() }).build()

    private fun show(alert: Alert) = carContext.getCarService(AppManager::class.java).showAlert(alert)

    override fun onGetTemplate(): Template {
        val turns = Guidance.state.value
        val state = driving.live.state.value
        val turn = turns.turn
        val step = turn?.currentStep
        val car = if (state.running) carText(state) else turns.lines.let { (battery, next) -> CarText(battery, next, next.removePrefix("Next: ")) }
        val atStop = turns.arrived || state.running && state.atCharger
        val actions = ActionStrip.Builder()
        if (atStop) actions.addAction(button("Continue") { driving.goOn() })
        else if (state.running && state.aboard == null) actions.addAction(button(if (state.replanning) "Planning" else "Replan") { driving.live.replan() })
        if (state.notice != null) actions.addAction(button(if (state.notice.kind == NoticeKind.SURPLUS) "OK" else "Ignore") { driving.live.ignore() })
        actions.addAction(button("End") { driving.end() })
        val own = driving.turn.value?.takeIf { it.turn != null && !atStop }
        val template = NavigationTemplate.Builder().setBackgroundColor(CARD_GROUND).setActionStrip(actions.build()).setMapActionStrip(mapActions(carContext, map))
        val facts = MessageInfo.Builder(car.title).apply { if (car.text.isNotEmpty()) setText(car.text) }.build()
        template.setNavigationInfo(
            when {
                own != null -> RoutingInfo.Builder().setCurrentStep(carStep(own.turn!!), distance(rounded(own.metres))).apply { own.then?.let { setNextStep(carStep(it)) } }.build()
                atStop || !turns.running && state.running -> facts
                turns.message != null -> MessageInfo.Builder(turns.message).build()
                step == null || turn.navState == NavState.REROUTING -> RoutingInfo.Builder().setLoading(true).build()
                else -> RoutingInfo.Builder().setCurrentStep(carStep(step), distance(turn.distanceToCurrentStepMeters)).build()
            },
        )
        val ahead = state.status?.stops?.firstOrNull()
        if (turn != null && !atStop) {
            // The card above has the turn, so everything goes here.
            val text = "${car.next}. ${car.title}" + if (state.running) ". ${car.text}" else ""
            template.setDestinationTravelEstimate(estimate(turn.distanceToNextDestinationMeters, turn.timeToNextDestinationSeconds, text))
        } else if (ahead != null && !atStop && state.aboard == null) {
            template.setDestinationTravelEstimate(estimate(facts(state).roadM.toInt(), secondsTo(state), if (own != null) "${car.next}. ${car.title}. ${car.text}" else car.next))
        }
        return template.build()
    }

    private companion object {
        const val WARNING = 1
        const val MESSAGE = 2
    }
}

/** Fewer changes far from the turn. */
private fun rounded(metres: Double) = (if (metres > 5_000) 1_000 else if (metres > 1_000) 100 else 10).let { (metres / it).toInt() * it }

class CarText(val title: String, val text: String, val next: String)

/** For the car: a title, one line, and the next stop. Short, because a car cuts off long lines. A warning stays in the title until it is answered. */
fun carText(state: DriveState): CarText {
    val facts = facts(state)
    val source = when {
        state.aboard != null -> "on board"
        state.status == null -> "waiting for GPS"
        state.status.batteryLive -> if (state.typed) "typed" else "live"
        else -> "estimate"
    }
    val battery = (if (state.demo) "Demo. " else "") + "Battery ${facts.battery}, $source"
    val arrival = if (state.aboard != null) facts.then.orEmpty() else listOf(facts.arrival, facts.planned).filter { it != "" }.joinToString(", ")
    val reason = state.reason?.takeIf { !facts.atCharger && state.aboard == null }?.replaceFirstChar(Char::uppercase)
    val title = state.notice?.let(::headline) ?: battery
    val ferry = facts.then?.takeIf { it.startsWith(FERRY_FIRST) }
    val text = listOfNotNull(if (state.notice == null) arrival else battery, ferry ?: reason).filter { it != "" }.joinToString(". ")
    return CarText(title, text, facts.next)
}

/** The drive to the next stop at the planned speed, corrected with the speed of this trip. */
private fun secondsTo(state: DriveState): Int {
    val ahead = state.status!!.stops.first()
    val stop = state.plan!!.plan.stops[ahead.index]
    val share = if (stop.distanceM > 0) (ahead.distanceM / stop.distanceM).coerceIn(0.0, 1.0) else 0.0
    return (stop.driveMinutes * 60 * share / state.status.correction.speed).toInt()
}

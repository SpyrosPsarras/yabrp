package yabrp.android.drive

import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Alert
import androidx.car.app.model.CarText
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.mapsplatform.turnbyturn.model.NavState
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import yabrp.android.CarMap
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

/** The drive in the car: Google's turns when there are any, and the battery with the next stop. */
class DriveScreen(carContext: CarContext, private val map: CarMap) : Screen(carContext) {
    private val driving = carContext.driving

    init {
        lifecycleScope.launch {
            // The car counts how often a screen changes, so it changes only when the text does.
            combine(Guidance.state, driving.live.state) { turns, state -> turns to state.takeIf { it.running }?.let { carText(it) to it.replanning } }
                .distinctUntilChanged().collect { invalidate() }
        }
        lifecycleScope.launch { driving.live.state.map { it.position }.distinctUntilChanged().collect(map::car) }
        lifecycleScope.launch { driving.live.state.map { it.notice?.run { Triple(kind, stopIndex, sinceUtc) } }.distinctUntilChanged().collect { warn() } }
        lifecycleScope.launch { driving.live.state.map { it.message }.distinctUntilChanged().collect { it?.let(::tell) } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                map.follow(true)
                driving.screenShows(phone = false)
            }

            override fun onStop(owner: LifecycleOwner) = driving.screenHides()
        })
    }

    private fun warn() {
        val notice = driving.live.state.value.notice ?: return carContext.getCarService(AppManager::class.java).dismissAlert(WARNING)
        show(warning(notice))
    }

    fun warning(notice: Notice): Alert = Alert.Builder(WARNING, CarText.create(notice.text), ALERT_MS)
        .addAction(button("Replan") { driving.live.replan() })
        .addAction(button(if (notice.kind == NoticeKind.SURPLUS) "OK" else "Ignore") { driving.live.ignore() }).build()

    private fun tell(message: String) = show(Alert.Builder(MESSAGE, CarText.create(message), ALERT_MS).addAction(button("OK") { driving.live.clearMessage() }).build())

    private fun show(alert: Alert) = carContext.getCarService(AppManager::class.java).showAlert(alert)

    override fun onGetTemplate(): Template {
        val turns = Guidance.state.value
        val state = driving.live.state.value
        val turn = turns.turn
        val step = turn?.currentStep
        val (battery, next) = if (state.running) carText(state) else turns.lines
        val atStop = turns.arrived || state.running && state.atCharger
        val actions = ActionStrip.Builder()
        if (atStop) actions.addAction(button("Continue") { driving.goOn() })
        else if (state.running) actions.addAction(button(if (state.replanning) "Planning" else "Replan") { driving.live.replan() })
        actions.addAction(button("End") { driving.end() })
        val template = NavigationTemplate.Builder().setActionStrip(actions.build()).setMapActionStrip(mapActions(carContext, map))
        val facts = MessageInfo.Builder(battery).apply { if (next.isNotEmpty()) setText(next) }.build()
        template.setNavigationInfo(
            when {
                atStop || !turns.running && state.running -> facts
                turns.message != null -> MessageInfo.Builder(turns.message).build()
                step == null || turn.navState == NavState.REROUTING -> RoutingInfo.Builder().setLoading(true).build()
                else -> RoutingInfo.Builder().setCurrentStep(carStep(step), distance(turn.distanceToCurrentStepMeters)).build()
            },
        )
        val text = "${next.removePrefix("Next: ")}. $battery"
        val ahead = state.status?.stops?.firstOrNull()
        if (turn != null && !atStop) {
            template.setDestinationTravelEstimate(estimate(turn.distanceToNextDestinationMeters, turn.timeToNextDestinationSeconds, text))
        } else if (ahead != null && !atStop) {
            template.setDestinationTravelEstimate(estimate(ahead.distanceM.toInt(), secondsTo(state), text))
        }
        return template.build()
    }

    private companion object {
        const val WARNING = 1
        const val MESSAGE = 2
    }
}

/** Battery, and the next stop. Short, because a car cuts off long lines. */
fun carText(state: DriveState): Pair<String, String> {
    val facts = facts(state)
    val source = when {
        state.status == null -> "waiting for GPS"
        state.status.batteryLive -> "live"
        else -> "estimate"
    }
    val next = listOf(facts.next, facts.distance, facts.arrival, facts.planned).filter { it != "" }.joinToString(", ")
    val reason = state.reason?.takeIf { !facts.atCharger }?.let { ". ${it.replaceFirstChar(Char::uppercase)}" }.orEmpty()
    return (if (state.demo) "Demo. " else "") + "Battery ${facts.battery}, $source" to next + reason
}

/** The drive to the next stop at the planned speed, corrected with the speed of this trip. */
private fun secondsTo(state: DriveState): Int {
    val ahead = state.status!!.stops.first()
    val stop = state.plan!!.plan.stops[ahead.index]
    val share = if (stop.distanceM > 0) (ahead.distanceM / stop.distanceM).coerceIn(0.0, 1.0) else 0.0
    return (stop.driveMinutes * 60 * share / state.status.correction.speed).toInt()
}

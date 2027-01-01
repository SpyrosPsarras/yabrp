package yabrp.android.drive

import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.Header
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Alert
import androidx.car.app.model.AlertCallback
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import yabrp.android.CarMap
import yabrp.android.DARK
import yabrp.android.Drive
import yabrp.android.Guidance
import yabrp.android.row
import yabrp.android.button
import yabrp.android.carStep
import yabrp.android.distance
import yabrp.android.duration
import yabrp.android.estimate
import yabrp.android.kilometres
import yabrp.android.mapActions
import yabrp.android.percent
import kotlin.math.max

private const val ALERT_MS = 10_000L

/** A question needs a look at the map. After that it stays in the buttons above the map, and the map follows the car again. */
private const val QUESTION_MS = 25_000L

/** The car writes in white on this card in both looks, so the ground is dark in both. */
private val CARD_GROUND = CarColor.createCustom(DARK.accentSoft.toArgb(), DARK.accentSoft.toArgb())

/** The drive in the car: Google's turns when there are any, and the battery with the next stop. */
class DriveScreen(carContext: CarContext, private val map: CarMap) : Screen(carContext) {
    private val driving = carContext.driving

    init {
        lifecycleScope.launch {
            // The car counts how often a screen changes, so it changes only when the text does.
            combine(Guidance.state, driving.live.state) { turns, state -> turns to state.takeIf { it.running }?.let { state -> carText(state).run { listOf(title, text, next, state.replanning, state.rerouting, state.arrived, state.goal()?.let { goal -> goal.where() }, state.missed, state.status?.passedChargeStop, state.undo) } } }
                .distinctUntilChanged().collect { invalidate() }
        }
        // shortcut: a new screen for each 10 m near a turn. A real car counts them, so that needs a look.
        lifecycleScope.launch { driving.turn.map { it?.run { turn to rounded(metres) } }.distinctUntilChanged().collect { invalidate() } }
        // Every position of GPS, so that the arrow moves at every frame.
        lifecycleScope.launch { driving.place.collect(map::car) }
        lifecycleScope.launch { driving.live.state.distinctUntilChanged { a, b -> a.sceneKey() == b.sceneKey() }.collect { map.drive(it.takeIf { state -> state.running }) } }
        lifecycleScope.launch { driving.camera.map { it?.camera }.distinctUntilChanged().drop(1).collect { map.draw() } }
        lifecycleScope.launch { driving.live.state.map { state -> Triple(state.news?.run { Triple(kind, stopIndex, sinceUtc) }, state.offer?.response?.id, state.urgency?.level) }.distinctUntilChanged().collect { warn() } }
        lifecycleScope.launch { driving.live.state.map { it.message }.distinctUntilChanged().collect { it?.let(::tell) } }
        lifecycleScope.launch {
            driving.chargeQuestion.collect { question ->
                if (question == null) carContext.getCarService(AppManager::class.java).dismissAlert(CHARGE) else show(chargeAlert(CHARGE, question, driving) { screenManager.push(ChargeScreen(carContext, question)) })
                invalidate()
            }
        }
        lifecycleScope.launch { driving.trouble.collect { it?.let(::tell) } }
        lifecycleScope.launch { driving.yielded.drop(1).collect { invalidate() } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                map.follow(true)
                driving.screenShows(phone = false)
            }

            override fun onStop(owner: LifecycleOwner) = driving.screenHides()

            override fun onDestroy(owner: LifecycleOwner) {
                map.drive(null)
                map.car(null)
            }
        })
    }

    private fun warn() {
        val state = driving.live.state.value
        if (!state.asks) return carContext.getCarService(AppManager::class.java).dismissAlert(WARNING)
        // First the answer, and the question comes with it. Without an answer the driver hears of the battery anyway.
        map.asking(true)
        show(question(state))
    }

    fun question(state: DriveState): Alert = Alert.Builder(WARNING, androidx.car.app.model.CarText.create(questionTitle(state)), QUESTION_MS).setSubtitle(androidx.car.app.model.CarText.create(questionText(state)))
        .apply { if (state.offer != null) addAction(button("Accept") { driving.live.accept() }) }
        .addAction(button("Ignore") { driving.live.ignore() })
        .setCallback(object : AlertCallback {
            override fun onCancel(reason: Int) = map.asking(false)
            override fun onDismiss() = Unit
        }).build()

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
        val arrived = state.running && state.arrived
        val atStop = turns.arrived || arrived || state.running && state.atCharger
        val yielded = driving.yielded.value
        val goal = state.goal()?.takeIf { state.running && !state.asks }
        val actions = ActionStrip.Builder()
        // First, so that it never comes to where Replan was a moment ago.
        val passed = state.status?.passedChargeStop != null && !state.asks && !atStop && state.offer == null
        if (goal != null && !atStop) actions.addAction(button("Skip") { driving.goOn(goal.index) })
        // The strip has room for four, and Charging can come below.
        else if (passed && !state.mayCharge) actions.addAction(button("Skip") { driving.live.goOnWithout() })
        if (arrived) Unit
        else if (atStop && state.offer == null) actions.addAction(button("Continue") { driving.goOn(state.ahead.firstOrNull()?.index, skips = false) })
        else if (state.offer != null) actions.addAction(button("Accept") { driving.live.accept() })
        else if (state.status?.passedChargeStop != null && !state.asks) actions.addAction(button("Way back") { driving.live.backToCharger() })
        else if (goal != null) actions.addAction(button("Others") { driving.notHere(goal.stop); screenManager.push(ElsewhereScreen(carContext)) })
        else if (state.undo != null) actions.addAction(button("Undo") { driving.live.undo() })
        else if (state.running && state.aboard == null) actions.addAction(button(if (state.replanning) "Planning" else "Replan") { driving.live.replan() })
        // The strip has room for four. At a charger there are no turns to give back.
        if (state.mayCharge) actions.addAction(button("Charging") { driving.live.charges() })
        if (state.asks) actions.addAction(button("Ignore") { driving.live.ignore() })
        // The alert goes away after a while, and the question stays.
        val charge = driving.chargeQuestion.value
        if (charge != null && !state.asks && !yielded) actions.addAction(button("Charged?") { screenManager.push(ChargeScreen(carContext, charge)) })
        if (yielded && !state.mayCharge) actions.addAction(button("Give turns") { driving.takeTurns() })
        actions.addAction(button(if (arrived) "Done" else "End") { driving.end() })
        val own = driving.turn.value?.takeIf { it.turn != null && !atStop && !(state.running && state.atPort) }
        val template = NavigationTemplate.Builder().setBackgroundColor(CARD_GROUND).setActionStrip(actions.build()).setMapActionStrip(mapActions(carContext, map))
        val facts = MessageInfo.Builder(car.title).apply { if (car.text.isNotEmpty()) setText(car.text) }.build()
        template.setNavigationInfo(
            when {
                goal != null && (own == null || own.turn!!.type == "arrive") ->
                    MessageInfo.Builder(if (state.missed) "Turn back, ${goal.where()}" else goal.where()).setText("${chargerName(goal.stop)}, ${plugsAndPower(goal.stop.charger!!)}").build()
                own != null -> RoutingInfo.Builder().setCurrentStep(carStep(carTurn(own)), distance(rounded(own.metres))).apply { own.then?.takeUnless { it.type == "arrive" }?.let { setNextStep(carStep(it)) } }.build()
                yielded && !state.asks -> MessageInfo.Builder("Another app gives the turns").setText(car.title).build()
                atStop || !turns.running && state.running -> facts
                turns.message != null -> MessageInfo.Builder(turns.message).build()
                step == null || turn.navState == NavState.REROUTING -> RoutingInfo.Builder().setLoading(true).build()
                else -> RoutingInfo.Builder().setCurrentStep(carStep(step), distance(turn.distanceToCurrentStepMeters)).build()
            },
        )
        val ahead = state.ahead.firstOrNull()
        // The car cuts this line off, so it is short. A warning is more important than the arrival.
        val next = if (ahead != null && state.aboard == null) "${percent(max(0.0, ahead.arrivalPercent))} at ${car.next}" else car.next
        if (turn != null && !atStop) {
            // The card above has the turn, so everything goes here.
            val text = "$next. ${car.title}" + if (state.running) ". ${car.text}" else ""
            template.setDestinationTravelEstimate(estimate(turn.distanceToNextDestinationMeters, turn.timeToNextDestinationSeconds, text))
        } else if (ahead != null && !atStop && state.aboard == null) {
            template.setDestinationTravelEstimate(estimate(facts(state).roadM.toInt(), (state.minutesToNext() * 60).toInt(), if (own != null && (state.low != null || state.asks)) car.title else next))
        }
        return template.build()
    }

    private companion object {
        const val WARNING = 1
        const val MESSAGE = 2
        const val CHARGE = 3
    }
}

/** Fewer changes far from the turn. */
fun rounded(metres: Double) = (if (metres > 5_000) 1_000 else if (metres > 1_000) 100 else 10).let { (metres / it).toInt() * it }

/** What would change, in one line. */
fun questionText(state: DriveState): String {
    // At the last charger nothing else counts.
    state.urgency?.takeIf { it.level > 0 && state.offer == null }?.let {
        return when {
            it.level < NO_CHARGER_AHEAD -> it.text
            state.seeking -> "${it.text} It looks for one around you."
            // The server has looked everywhere now.
            state.noOffer == NoOffer.NO_CHARGER -> "${noOfferText(NoOffer.NO_CHARGER)} Drive slowly and look for one."
            else -> it.text
        }
    }
    val offer = state.offer ?: return if (state.seeking) "Looking for a charger" else state.noOffer?.let(::noOfferText) ?: state.slowerText() ?: "No other plan found"
    // More than two do not fit into a glance.
    fun names(all: List<yabrp.shared.plan.PlanStop>) = all.take(if (all.size > 2) 1 else 2).joinToString(", ") { it.name.substringBefore(',') } + if (all.size > 2) " and ${all.size - 1} more" else ""
    return listOfNotNull(
        offer.stop?.let { offer.costs().joinToString(", ") }, offer.stop?.let { offer.arrival() },
        offer.chargers.takeIf { it.isNotEmpty() }?.let { "Add ${names(it)}, ${duration(it.sumOf { stop -> stop.chargeMinutes })}" }, offer.removed.takeIf { it.isNotEmpty() }?.let { "Leave out ${names(it)}" },
        // Last, because a car cuts off long lines.
        skippedBefore(offer.response.plan, state.plan?.plan)?.let { "You skipped $it, but no plan works without it" },
    ).joinToString(". ").ifEmpty { "Charge longer at the same chargers" }
}

/** How far the battery lasts, at a charger. */
private fun reachText(state: DriveState) = state.status?.reachM?.let { "Lasts for ${kilometres(it)} now" }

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
    val atCharger = state.atCharger && state.status != null
    // Before anything else the driver has to know why there are no turns.
    if (state.status == null) return CarText("Waiting for GPS", "Drive on. The turns start when the phone knows where it is", facts.next)
    if (state.arrived) return CarText("You have arrived", "${facts.next}, battery ${facts.battery}", facts.next)
    if (state.status.offRoute && !state.asks) return if (state.toRoad) CarText(TO_ROAD, "The turns start there. $battery", facts.next) else if (state.foundNoRoad) CarText(NO_ROAD, "$ON_WATER $battery", facts.next) else CarText("Off the road of the plan", if (state.looksForRoad) "Looking for a new road" else "Drive back to it, or tap Replan. $battery", facts.next)
    if (state.noGps && !state.asks) return CarText("No GPS signal", "The numbers wait for the next position. $battery", facts.next)
    if (state.atPort && !state.asks) {
        val name = listOf(state.ferries.firstOrNull()?.first, state.aboard).firstNotNullOfOrNull { it?.name }.orEmpty()
        return if (state.status.onFerry) CarText("On the ferry $name".trim(), "The battery stays at ${facts.battery}. ${facts.then.orEmpty()}", facts.next)
        else CarText("Wait for the ferry $name".trim(), "Check when it leaves. The battery stays at ${facts.battery} on board", facts.next)
    }
    // Nobody may read that the car charges as long as only the plan says so.
    val left = if (state.charging) "Charging, ${facts.battery}, about ${duration(state.chargeMinutesLeft())} left" else "Arrived, ${facts.arrival.replaceFirstChar(Char::lowercase).removeSuffix(" here")}"
    // The car stands at the charger, so that comes first, and the question is about what comes after.
    if (atCharger && state.asks) return CarText(left, "${questionTitle(state)}. ${questionText(state)}", facts.next)
    val title = if (state.asks) questionTitle(state) else if (atCharger) left else state.low?.let(::headline) ?: battery
    val ferry = facts.then?.takeIf { it.startsWith(FERRY_FIRST) }
    val text = listOfNotNull(if (state.asks) questionText(state) else null, if (state.guess && !state.asks && !state.atCharger) "No turns yet, the road is a guess" else if (state.toRoad && !state.asks) TO_ROAD else null, if (state.news == null && !(atCharger && !state.charging)) arrival else battery, state.slowerText()?.takeIf { state.low != null }, ferry ?: reason.takeIf { state.low == null }, atCharger.takeIf { it }?.let { reachText(state) }).filter { it != "" }.joinToString(". ")
    return CarText(title, text, facts.next)
}

/** The chargers around one that is not there. A tap goes to one at once. */
class ElsewhereScreen(carContext: CarContext) : Screen(carContext) {
    private val driving = carContext.driving

    init { lifecycleScope.launch { driving.elsewhere.drop(1).collect { invalidate() } } }

    override fun onGetTemplate(): Template {
        val header = Header.Builder().setTitle("Other chargers near").setStartHeaderAction(Action.BACK).build()
        val now = driving.elsewhere.value
        now?.problem?.let { return MessageTemplate.Builder(it).setHeader(header).addAction(button("Back") { finish() }).build() }
        val found = now?.found ?: return ListTemplate.Builder().setLoading(true).setHeader(header).build()
        val rows = found.map { one ->
            row(one.charger.name.substringBefore(','), "${(one.besideM / 10).toInt() * 10} m from there, ${one.charger.powerKw.toInt()} kW", yabrp.android.plugs(one.charger.plugs)).setOnClickListener { driving.goTo(one); finish() }.build()
        }
        return ListTemplate.Builder().setSingleList(ItemList.Builder().apply { rows.forEach(::addItem) }.build()).setHeader(header).build()
    }
}

/** Far from the turn only the road counts, and no lanes. */
private fun carTurn(next: NextTurn) = next.turn!!.let { turn ->
    if (next.far) yabrp.shared.plan.Turn(turn.lineM, next.follow?.let { "Follow $it" } ?: "Straight on", "straight", "straight") else if (next.metres > 2_000) turn.copy(lanes = emptyList()) else turn
}

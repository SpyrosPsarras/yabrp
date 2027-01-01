package yabrp.android

import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import yabrp.shared.api.FoundCharger
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.NearbyCharger
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.StayCharge
import yabrp.shared.plan.StayHint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

// The pages that belong to a plan: other plans, wishes for one stop, chargers in a list, and a place on the map.

/** Time, driving, charging, distance, stops and energy, as icons with numbers. */
@Composable
fun TotalFacts(stops: List<PlanStop>, totals: PlanTotals) {
    val ferries = stops.flatMap { it.ferries }
    FlowRow(Modifier.padding(top = 8.dp), Arrangement.spacedBy(14.dp), Arrangement.spacedBy(4.dp)) {
        Fact(R.drawable.ic_car, duration(totals.driveMinutes - ferries.sumOf { it.minutes }), "Driving")
        if (ferries.isNotEmpty()) Fact(R.drawable.ic_ship, duration(ferries.sumOf { it.minutes }), "Ferry")
        val charges = stops.count { it.charger != null }
        if (charges > 0) Fact(R.drawable.ic_battery_charging, duration(totals.chargeMinutes), "Charging")
        Fact(R.drawable.ic_route, kilometres(totals.distanceM - ferries.sumOf { it.distanceM }), "Distance")
        Fact(R.drawable.ic_plug_zap, if (charges == 0) "No charge stop" else "$charges charge ${if (charges == 1) "stop" else "stops"}", null)
        if (totals.energyWh > 0) Fact(R.drawable.ic_zap, kilowattHours(totals.energyWh), "Energy")
        val waits = stops.sumOf { it.waitMinutes }
        if (waits >= 1) Fact(R.drawable.ic_clock, duration(waits), "Waiting")
    }
}

private val AMENITIES = mapOf(
    "food" to (R.drawable.ic_utensils to "Food"), "toilets" to (R.drawable.ic_toilet to "Toilets"),
    "shop" to (R.drawable.ic_shopping_basket to "Shop"), "playground" to (R.drawable.ic_toy_brick to "Playground"),
)

const val NEAR_CREDIT = "Places nearby: © OpenStreetMap contributors"

/** What is a short walk from a charger, as icons with metres. Nothing when the server does not know. */
@Composable
fun NearFacts(charger: PlanCharger) {
    val known = charger.near.mapNotNull { near -> AMENITIES[near.kind]?.let { (icon, label) -> Triple(icon, "${near.metres} m", label) } }
    if (known.isNotEmpty()) FlowRow(Modifier.padding(top = 4.dp), Arrangement.spacedBy(14.dp), Arrangement.spacedBy(4.dp)) { known.forEach { (icon, text, label) -> Fact(icon, text, label) } }
}

/** What to do with a plan, in one row that scrolls to the side. */
@Composable
fun PlanActions(state: AppState, model: Model) {
    val context = LocalContext.current
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
        if (state.plan?.plan?.alternatives.orEmpty().isNotEmpty()) SignChip(R.drawable.ic_split, "Alternatives", tap = model::openAlternatives)
        SignChip(R.drawable.ic_zap, "Chargers on the way", tap = model::openAlong)
        SignChip(R.drawable.ic_bookmark, "Save") { model.saveTrip(); Toast.makeText(context, "Saved. You find it on the first screen.", Toast.LENGTH_SHORT).show() }
        SignChip(R.drawable.ic_calendar_plus, "Calendar") { calendar(context, state) }
    }
}

/** The plan as text for the calendar of the user, with the start and the way for any map app. */
fun planText(state: AppState): String {
    val stops = state.shownStops
    val totals = state.alternative?.totals ?: state.plan?.plan?.totals ?: return ""
    val times = schedule(stops, totals, state.planStart)
    val lines = stops.mapIndexed { i, stop ->
        val battery = if (stop.charger == null) percent(stop.arrivalPercent ?: stop.departurePercent ?: 0.0) else "${percent(stop.arrivalPercent ?: 0.0)} to ${percent(stop.departurePercent ?: 0.0)}, ${duration(stop.chargeMinutes)}"
        "${clock(if (i == 0) times[i].second else times[i].first, state.planStart)}  ${fullName(stop)}  $battery"
    }
    fun at(stop: PlanStop) = "%.5f,%.5f".format(Locale.ROOT, stop.lat, stop.lon)
    val between = stops.drop(1).dropLast(1).joinToString("%7C", transform = ::at)
    val link = "https://www.google.com/maps/dir/?api=1&origin=${at(stops.first())}&destination=${at(stops.last())}" + if (between.isEmpty()) "" else "&waypoints=$between"
    return (listOf("${duration(totals.totalMinutes)}, ${kilometres(totals.distanceM)}") + lines + link + listOfNotNull(tripLink(state)?.let { "Open in yabrp: ${it.address(state.server)}" })).joinToString("\n")
}

private fun calendar(context: Context, state: AppState) {
    val totals = state.alternative?.totals ?: state.plan?.plan?.totals ?: return
    val event = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, state.planStart).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, state.planStart + (totals.totalMinutes * 60_000).toLong())
        .putExtra(CalendarContract.Events.TITLE, "Drive to ${state.shownStops.last().name.substringBefore(',')}").putExtra(CalendarContract.Events.DESCRIPTION, planText(state))
    try {
        context.startActivity(event)
    } catch (_: android.content.ActivityNotFoundException) {
        Toast.makeText(context, "There is no calendar app on this phone.", Toast.LENGTH_LONG).show()
    }
}

// ---- Other plans

/** Every plan as a short card. A tap shows it on the map, and Use takes it. */
fun alternativesPage(state: AppState, model: Model): SheetPage {
    val plan = state.plan!!.plan
    return SheetPage(
        "alternatives",
        head = { TopRow("Alternatives", { RoundButton(R.drawable.ic_back, "Back to the plan") { model.back() } }, null) },
        body = {
            Messages(state, model)
            (listOf(null) + plan.alternatives).forEachIndexed { i, other -> Alternative(state, model, plan, other, i) }
            if (plan.alternatives.any { it.estimated }) Note("~ Estimate", "~ is an estimate. yabrp checks the road, the time and the battery when you use that way.")
        },
        foot = if (state.busy == null) null else { { Waiting(state, model) } },
    )
}

@Composable
private fun Alternative(state: AppState, model: Model, plan: Plan, other: PlanAlternative?, i: Int) {
    val c = LocalColours.current
    val stops = other?.stops ?: plan.stops
    val totals = other?.totals ?: plan.totals ?: return
    val shown = i == state.shown
    var all by rememberSaveable(plan.stops.size, i) { mutableStateOf(false) }
    // A tap on the map can choose a card that is not in sight.
    val inSight = remember { BringIntoViewRequester() }
    LaunchedEffect(shown, all) {
        withFrameNanos {} // The buttons of the shown card have their place only after this.
        if (shown) inSight.bringIntoView()
        // A card higher than the sheet, with large text, begins with its first line.
        if (shown) inSight.bringIntoView(Rect(0f, 0f, 1f, 1f))
    }
    CardBox(
        Modifier.bringIntoViewRequester(inSight).then(if (shown) Modifier.border(2.dp, c.accent, CARD) else Modifier).semantics { selected = shown; stateDescription = if (shown) "Shown" else "Tap to show it on the map" },
        tap = { model.showPlan(i) },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text((if (other?.estimated == true) "~" else "") + duration(totals.totalMinutes), color = c.text, style = Type.large)
            Box(Modifier.weight(1f), Alignment.CenterEnd) {
                (if (other == null) (if (plan.status == PlanStatus.OK) "Best plan" else "Does not work") else tag(plan, other))?.let { Badge(it, bad = other == null && plan.status != PlanStatus.OK) }
            }
        }
        TotalFacts(stops, totals)
        if (shown && all) AllStops(stops, totals, state.planStart) else if (other != null) Differences(plan.stops, stops)
        if (shown) Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(8.dp)) {
            WideButton("Use", Modifier.weight(1f).semantics { contentDescription = "Use this way" }, main = true, enabled = state.busy == null, tap = model::useShown)
            WideButton(if (all) "Fewer" else "All stops", Modifier.weight(1f), oneLine = true) { all = !all }
        }
    }
}

/** The chargers that only one of the two plans has. Most of them are often the same. */
@Composable
private fun Differences(best: List<PlanStop>, stops: List<PlanStop>) {
    val c = LocalColours.current
    fun chargers(of: List<PlanStop>, without: List<PlanStop>) = of.filter { stop -> stop.charger != null && without.none { it.charger?.id == stop.charger!!.id } }
    @Composable
    fun line(all: List<PlanStop>, icon: Int, colour: Color, sign: String) = all.take(if (all.size > 2) 1 else 2).forEach { stop ->
        Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Sign(icon, colour, 18.dp, sign)
            Text(fullName(stop) + if (all.size > 2) " and ${all.size - 1} more" else "", Modifier.weight(1f), c.text, style = Type.small, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    line(chargers(stops, best), R.drawable.ic_circle_plus, c.charge, "Other charger")
    line(chargers(best, stops), R.drawable.ic_circle_minus, c.muted, "Not on this way")
}

@Composable
private fun AllStops(stops: List<PlanStop>, totals: PlanTotals, start: Long) = Column(Modifier.padding(top = 10.dp), Arrangement.spacedBy(6.dp)) {
    val c = LocalColours.current
    val times = schedule(stops, totals, start)
    stops.forEachIndexed { n, stop ->
        if (n == 0) return@forEachIndexed
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Sign(stopIcon(stops, n), if (stop.charger != null) c.charge else c.text, 16.dp)
            Text(fullName(stop), Modifier.weight(1f), c.text, style = Type.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (stop.charger == null) Text(percent((stop.arrivalPercent ?: 0.0).coerceAtLeast(0.0)), color = c.text, style = Type.small)
            Text(clock(times[n].first, start), color = c.muted, style = Type.small)
        }
    }
}

// ---- Wishes for one stop

/**
 * Time, charging and battery on arrival at one stop. [planned] is the stop as the planner has it, and [leaves] when it goes on from there.
 * Both are null before the first plan. At a place of the user, one without [charges], the car can charge nearby as [staying] says. That is
 * null during a drive, where the plan has its charger already. [find] opens a list of chargers there.
 */
@Composable
fun StopWishes(wish: StopWish, charges: Boolean, planned: PlanStop?, leaves: Long? = null, staying: Staying? = null, find: (() -> Unit)? = null, change: (StopWish.() -> StopWish) -> Unit) {
    if (!charges) {
        TimeHere("How long?", wish, leaves, change)
        if (staying != null) ChargeWhileStaying(wish, planned, staying, find, change)
    }
    Heading("Battery on arrival")
    CardBox {
        SlideRow("Arrive with at least", wish.arrive ?: planned?.minimumPercent?.roundToInt() ?: 10, 0..90, icon = R.drawable.ic_battery_medium) { change { copy(arrive = it) } }
        FlowRow(Modifier.padding(top = 4.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            Chip("As planned", wish.arrive == null) { change { copy(arrive = null) } }
            (if (charges) listOf(5, 10, 15) else listOf(10, 20, 50)).forEach { Chip("$it%", wish.arrive == it) { change { copy(arrive = it) } } }
        }
    }
    if (charges) {
        Heading("Charging")
        val own = planned?.departurePercent?.roundToInt() ?: 80
        Segments("Charging", listOf(false to "As planned", true to "Own target"), wish.chargeTo != null) { change { copy(chargeTo = if (it) own else null) } }
        wish.chargeTo?.let { target -> CardBox { SlideRow("Charge to", target, 10..100, icon = R.drawable.ic_battery_charging) { change { copy(chargeTo = it) } } } }
        TimeHere("Leave", wish, leaves, change)
        if (wish.stay != null) Note("Charging is in this time.")
    }
}

@Composable
private fun TimeHere(title: String, wish: StopWish, leaves: Long?, change: (StopWish.() -> StopWish) -> Unit) {
    Heading(title)
    val context = LocalContext.current
    val dark = LocalColours.current.dark
    val choose = { chooseTime(context, dark, wish.leaveAt ?: leaves) { time -> change { copy(leaveAt = time, stay = null) } } }
    Segments(title, listOf(0 to "As planned", 1 to "Leave at", 2 to "Stay for"), if (wish.leaveAt != null) 1 else if (wish.stay != null) 2 else 0) {
        when (it) { 0 -> change { copy(leaveAt = null, stay = null) }; 1 -> choose(); else -> change { copy(leaveAt = null, stay = 45) } }
    }
    wish.leaveAt?.let { time ->
        WideButton(DateTimeFormatter.ofPattern("EEEE d MMMM, HH:mm", Locale.ENGLISH).format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())), icon = R.drawable.ic_clock, tap = choose)
    }
    wish.stay?.let { stay -> CardBox { SlideRow("Stay for", stay, 5..600, step = 5, icon = R.drawable.ic_clock, text = { duration(it.toDouble()) }) { change { copy(stay = it) } } } }
}

// ---- Charging near a stop

const val NEAR_INFO = "yabrp can charge the car at a charger up to 600 m away while you stay. " +
    "When it helps: only when that makes the trip faster, and for a stay of 20 minutes or more. " +
    "Always: whenever a charger is near, as full as the time allows. Without a time you wait for the charge. " +
    "The walk both ways counts in the time. Only chargers with a known power that fit your filters."

@Composable
fun StayChoice(how: StayCharge?, always: Boolean = true, choose: (StayCharge) -> Unit) = Segments(
    "Charge while you stay", listOfNotNull(StayCharge.HELPS to "When it helps", if (always) StayCharge.ALWAYS to "Always" else null, StayCharge.NEVER to "No"), how, { it?.let(choose) },
)

/** Whether the car charges near the stop, up to how much, and the chargers there. */
@Composable
private fun ChargeWhileStaying(wish: StopWish, planned: PlanStop?, staying: Staying, find: (() -> Unit)?, change: (StopWish.() -> StopWish) -> Unit) {
    val how = wish.staying(staying.usual)
    Heading("Charge while you stay", NEAR_INFO)
    StayChoice(how, staying.known) { change { staying(it, staying.usual) } }
    if (how == StayCharge.NEVER) return
    val stays = wish.stay != null || wish.leaveAt != null || how != StayCharge.HELPS || planned?.chargesNear == true
    if (staying.known && (stays || wish.chargeTo != null)) CardBox {
        // The usual limit is kept as no wish, so a later change in Settings reaches this stop.
        val to = { value: Int -> change { copy(chargeTo = value.takeIf { it != staying.most }) } }
        val target = wish.chargeTo ?: staying.most
        SlideRow("Charge to", target, 10..100, icon = R.drawable.ic_battery_charging, change = to)
        FlowRow(Modifier.padding(top = 4.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) { listOf(80, 90, 100).forEach { Chip("$it%", target == it) { to(it) } } }
    }
    if (planned == null) return
    if (planned.chargersNear.isNotEmpty()) NearChargers(planned, wish, change)
    else if (stays && find != null) ListBox(listOf { Item(R.drawable.ic_zap, "No charger near", second = "Look further away", tap = find) })
}

/** The charge near a stop ended at the limit of the user, or at the end of the stay. Null when it is neither. */
fun PlanStop.endedBy(wish: StopWish, most: Int): String? {
    val left = departurePercent?.takeIf { chargesNear } ?: return null
    val target = wish.chargeTo ?: most
    return if (left >= target - 0.5) "your limit".takeIf { target < 100 } else "all the time allows".takeIf { wish.chargeTo != null }
}

/** "100% here saves a stop". */
val StayHint.words get() = "${stayMinutes?.let { "Stay ${duration(it)}" } ?: "${percent(chargeToPercent)} here"} ${if (stayMinutes == null) "saves" else "to save"} ${if (stops == 1) "a stop" else "$stops stops"}"

/** A charger a short walk from a place: power and walk, as icons with numbers. */
@Composable
fun NearCharge(charger: PlanCharger, metres: Int, power: Color = LocalColours.current.charge, walk: Color = LocalColours.current.muted) = Row(Modifier.semantics(mergeDescendants = true) { }, Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
    Sign(R.drawable.ic_zap, power, 18.dp)
    Text("${charger.powerKw.roundToInt()} kW", color = power, style = Type.strong, maxLines = 1)
    Text("·", Modifier.padding(horizontal = 2.dp), walk, style = Type.text)
    Sign(R.drawable.ic_footprints, walk, 18.dp, "Walk")
    Text("$metres m", color = walk, style = Type.text, maxLines = 1)
}

/** The chargers near a stop of the user, to choose one. It needs a stay, so it gets one. */
@Composable
private fun NearChargers(planned: PlanStop, wish: StopWish, change: (StopWish.() -> StopWish) -> Unit) {
    val c = LocalColours.current
    fun NearbyCharger.used() = wish.chargeNear?.let { it.chargerId == charger.id && it.plug in setOf(null, charger.plug) }
        ?: (planned.chargesNear && planned.charger?.id == charger.id && planned.charger?.plug == charger.plug)
    ListBox(planned.chargersNear.map { near ->
        {
            val on = near.used()
            Row(
                Modifier.fillMaxWidth().heightIn(48.dp).selectable(on, role = Role.RadioButton) {
                    change { copy(chargeNear = ChargeNear(near.charger.id, near.charger.plug), stay = stay ?: if (leaveAt == null) 45 else null) }
                }.padding(14.dp, 8.dp),
                Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    NearCharge(near.charger, near.metres)
                    Text(listOfNotNull(near.charger.network, near.charger.name).distinct().joinToString(", "), color = c.muted, style = Type.small, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (on) Sign(R.drawable.ic_check, c.accent)
            }
        }
    })
}

/** On the card of a stop without a stay: chargers are near, and the car uses none. A tap opens the stop, with the choices. */
@Composable
fun NearHint(count: Int, stays: Boolean, tap: () -> Unit) = SignChip(R.drawable.ic_zap, "$count", tap = tap, label = "$count chargers near. ${if (stays) "The car does not charge" else "Choose a stay"}")

// ---- Chargers in a list

internal const val MOST_ROWS = 80

fun chargersPage(state: AppState, model: Model, take: (FoundCharger) -> Unit): SheetPage {
    val finder = state.finder!!
    return SheetPage(
        "chargers ${finder.title}",
        head = { TopRow(finder.title, null, { RoundButton(R.drawable.ic_close, "Close the list") { model.back() } }) },
        summary = {
            state.error?.let { Message(it, bad = true) }
            Segments("Charger power", listOf(0 to "Any", 50 to "50 kW", 150 to "150 kW", 250 to "250 kW"), finder.minKw, model::findAtLeast)
            val near = finder.found.orEmpty().any { it.charger.near.isNotEmpty() }
            if (finder.choices.size > 1 || near) Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                if (near) SignChip(R.drawable.ic_utensils, "Food nearby", finder.food) { model.filter { copy(food = !food) } }
                Chip("2 plugs or more", finder.minPlugs == 2) { model.filter { copy(minPlugs = if (minPlugs == 2) 1 else 2) } }
                Chip("6 or more", finder.minPlugs == 6) { model.filter { copy(minPlugs = if (minPlugs == 6) 1 else 6) } }
                finder.choices.take(12).forEach { network -> Chip(network, network in finder.networks) { model.filter { copy(networks = if (network in networks) networks - network else networks + network) } } }
            }
            val found = finder.shown
            if (found == null) { if (state.error == null) Note("Looking for chargers") }
            else if (found.isEmpty()) Note(if (finder.found.isNullOrEmpty()) "None within ${kilometres(finder.withinM)}" else "0 of ${finder.found.size} pass the filters")
        },
        // The cards below, as on Alternatives: the sheet opens at half height with the pins in sight, and goes lower or higher by a pull.
        body = {
            val found = finder.shown.orEmpty()
            found.take(MOST_ROWS).forEach {
                val label = if (finder.replaces != null) "Use ${it.charger.name} instead" else if (state.begins) "Go to ${it.charger.name}" else "Add ${it.charger.name}"
                val chosen = it.charger.id == finder.chosen
                ChargerCard(it, finder.line.size == 1, label.takeUnless { _ -> finder.excluding }, it.charger.id in state.excluded, { model.toggleExclude(it.charger) }, chosen, { model.chooseFound(it.charger.id.takeUnless { _ -> chosen }) }) { take(it) }
            }
            if (found.size > MOST_ROWS) Note("$MOST_ROWS of ${found.size}", "More power shows fewer.")
            val all = finder.found.orEmpty()
            (all.map { it.charger.attribution }.distinct() + listOfNotNull(NEAR_CREDIT.takeIf { all.any { it.charger.near.isNotEmpty() } })).forEach { Text(it, color = LocalColours.current.muted, style = Type.tiny) }
        },
    )
}

@Composable
private fun ChargerCard(found: FoundCharger, near: Boolean, label: String?, out: Boolean, never: () -> Unit, chosen: Boolean, choose: () -> Unit, take: () -> Unit) {
    // A tap on its pin chooses it, and the list goes to it.
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(chosen) { if (chosen) view.bringIntoView() }
    ChargerCardBox(found, near, label, out, never, chosen, choose, Modifier.bringIntoViewRequester(view), take)
}

@Composable
private fun ChargerCardBox(found: FoundCharger, near: Boolean, label: String?, out: Boolean, never: () -> Unit, chosen: Boolean, choose: () -> Unit, modifier: Modifier, take: () -> Unit) = CardBox(modifier, if (chosen) LocalColours.current.accentSoft else LocalColours.current.card, tap = choose) {
    val c = LocalColours.current
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Text(found.charger.network ?: found.charger.name, color = c.text, style = Type.strong)
            if (found.charger.network != null && found.charger.network != found.charger.name) Text(found.charger.name, color = c.muted, style = Type.small)
        }
        // A second tap takes it back.
        RoundButton(R.drawable.ic_ban, if (out) "Use ${found.charger.name} again" else "Never use ${found.charger.name}", color = if (out) c.badSoft else c.control, tap = never)
        if (!out && label != null) RoundButton(R.drawable.ic_add, label, tap = take)
    }
    // Below the buttons over the whole width, each fact whole, so large letters break between them and not in them.
    FlowRow(Modifier.padding(top = 4.dp), Arrangement.spacedBy(10.dp), Arrangement.spacedBy(2.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Sign(R.drawable.ic_zap, c.charge, 16.dp)
            Text(if (found.charger.powerKnown) "${found.charger.powerKw.roundToInt()} kW" else "? kW", color = c.charge, style = Type.small)
        }
        listOfNotNull(plugs(found.charger.plugs), if (near) "${kilometres(found.besideM)} away" else "after ${kilometres(found.alongM)}").forEach { Text(it, color = c.muted, style = Type.small) }
    }
    NearFacts(found.charger)
    if (out) Text("Excluded", color = c.bad, style = Type.small)
}

// ---- A place on the map

fun spotPage(state: AppState, model: Model): SheetPage {
    val spot = state.spot!!
    return SheetPage(
        "spot ${spot.lat} ${spot.lon}",
        head = { TopRow(spot.label.substringBefore(','), null, { RoundButton(R.drawable.ic_close, "Close this place") { model.back() } }) },
        summary = {
            spot.label.substringAfter(", ", "").takeIf { it.isNotEmpty() }?.let { Text(it, color = LocalColours.current.muted, style = Type.text) }
            // On the first screen no trip is in sight, so nothing goes into one.
            val adds = state.stops.last() != null && !state.begins
            if (adds) WideButton("Add to the trip", main = true, icon = R.drawable.ic_add) { model.useSpot(asStop = true) }
            WideButton("Go here", main = !adds, icon = R.drawable.ic_navigate) { model.useSpot(asStop = false) }
            WideButton("Chargers nearby", icon = R.drawable.ic_zap) { model.openNear(spot) }
            Heading("Save as")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val name = cut(spot.label.substringBefore(','), 60)
                for ((key, icon) in listOf("Home" to R.drawable.ic_house, "Work" to R.drawable.ic_briefcase, name to R.drawable.ic_bookmark)) {
                    val saved = state.places[key]?.let { it.lat == spot.lat && it.lon == spot.lon } == true
                    SignChip(icon, if (key == name) "Bookmark" else key, on = saved) { if (saved) model.forgetPlace(key) else model.savePlace(key, spot) }
                }
            }
        },
    )
}

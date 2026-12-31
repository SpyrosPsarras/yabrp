package yabrp.android.drive

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import yabrp.android.Badge
import yabrp.android.Between
import yabrp.android.CardBox
import yabrp.android.Drive
import yabrp.android.Heading
import yabrp.android.Item
import yabrp.android.ListBox
import yabrp.android.LocalColours
import yabrp.android.NEVER
import yabrp.android.BUTTONS
import yabrp.android.CAMERA_EDGE
import yabrp.android.LocalColumnRoom
import yabrp.android.MapsButton
import yabrp.android.ONE_ROW
import yabrp.android.TWO_ROWS
import yabrp.android.Message
import yabrp.android.Model
import yabrp.android.Note
import yabrp.android.R
import yabrp.android.RoundButton
import yabrp.android.Segments
import yabrp.android.SheetPage
import yabrp.android.Sign
import yabrp.android.Sound
import yabrp.android.Stand
import yabrp.android.Type
import yabrp.android.WideButton
import yabrp.android.asStop
import yabrp.android.chargesNear
import yabrp.android.clock
import yabrp.android.difference
import yabrp.android.duration
import yabrp.android.fullName
import yabrp.android.kilometres
import yabrp.android.obd.DongleState
import yabrp.android.obd.StopReason
import yabrp.android.percent
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.Stop
import kotlin.math.roundToInt

private val ROW = Type.title.copy(fontSize = 30.sp, lineHeight = 38.sp)
private val HEAD = Type.title.copy(fontSize = 24.sp, lineHeight = 30.sp)
private val BIG = Type.title.copy(fontSize = 36.sp, lineHeight = 42.sp)

/** The sheet of a drive: on the way, a question, or at the charger. In the order of docs/ui.md. */
fun drivePage(live: DriveState, turns: Drive, sound: Sound, model: Model): SheetPage = when {
    !live.running -> SheetPage("drive", first = Stand.LOW, byItself = true, head = { Text(turns.message ?: "", color = LocalColours.current.text, style = Type.title) })
    live.asks -> questionPage(live)
    live.atCharger && live.aboard == null -> chargingPage(live, sound, model)
    // On a ferry, at the end and before the first position there is no next stop to count down to.
    live.status == null || live.aboard != null || live.arrived || live.ahead.isEmpty() -> SheetPage(
        "drive", first = Stand.LOW, byItself = true,
        head = { Between { Text(driveTitle(live), color = LocalColours.current.text, style = Type.title); if (live.demo) DemoBadge() } },
        summary = { if (roomForMaps(live)) MapsButton(live); Trouble(live); DriveFacts(live) },
        body = { if (!roomForMaps(live)) MapsButton(live); Rest(live, sound, model) },
    )
    else -> SheetPage(
        "drive", first = Stand.LOW, byItself = true,
        head = { OnTheWay(live) },
        summary = {
            // First, because near the charger these two have to be in sight, also when there is something to say.
            live.goal()?.let { NotHere(it.stop, live) }
            if (roomForMaps(live)) MapsButton(live)
            Trouble(live)
        },
        body = { if (!roomForMaps(live)) MapsButton(live); Rest(live, sound, model) },
    )
}

/** The low sheet has room for the button of Google Maps and leaves the map more than half. Without it the button is the first thing when the sheet goes up. */
@Composable
private fun roomForMaps(live: DriveState): Boolean {
    // At a desk nobody needs it, and there is Pause already.
    if (live.demo) return false
    // While Google Maps leads the card at the top has Open or Send, and one of them is enough.
    val handed by LocalContext.current.driving.handed.collectAsState()
    if (handed != null && live.goal() == null && !live.atCharger) return false
    val others = if (live.goal() != null) 64 else 0
    // In the column Way back and Skip of a passed charger need the place.
    LocalColumnRoom.current?.let { return it >= TWO_ROWS + (12 + others).dp && live.status?.passedChargeStop == null }
    return LocalConfiguration.current.screenHeightDp >= 600 + 120 * LocalDensity.current.fontScale + others
}

/** What the driver looks at: when, how far, and with how much battery. */
@Composable
private fun OnTheWay(live: DriveState) = SmallScreen { Column(Modifier.fillMaxWidth()) {
    val c = LocalColours.current
    val next = live.ahead.first()
    val stop = live.plan!!.plan.stops[next.index]
    val facts = facts(live)
    // Also after Ignore, as long as the battery does not last.
    if (live.low != null) live.slowerText()?.let { Slower(it, Modifier.padding(bottom = 8.dp)) }
    // A new road is on its way. What the old one says stays, paler, because the battery goes on all the same.
    val looking = live.looksForRoad
    if (looking) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 6.dp).semantics { contentDescription = "Looking for a new road" }, color = c.muted)
    // Near a charger its buttons come first. The card above has the charger and how far it is, so these rows give way when the room is small.
    val room = LocalColumnRoom.current
    val near = live.goal() != null
    if (room != null && room < if (near) ONE_ROW else ONE_ROW - BUTTONS) return@Column
    Column(Modifier.alpha(if (looking) 0.5f else 1f)) {
        val minutes = live.minutesToNext()
        val now = System.currentTimeMillis()
        if (room == null || room >= if (near) TWO_ROWS else TWO_ROWS - BUTTONS) Numbers(listOfNotNull(clock(now + (minutes * 60_000).toLong(), now), duration(minutes).takeIf { minutes >= 1 }, kilometres(facts.roadM)))
        Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Sign(facts.icon, if (stop.charger != null) c.charge else c.text, 28.dp)
            // The card has the name when the charger is near. Then its plugs are here.
            Text(live.goal()?.stop?.charger?.let(::plugsAndPower) ?: stop.charger?.network?.takeIf { !stop.chargesNear } ?: stop.name.substringBefore(','), Modifier.weight(1f), c.text, style = if (LocalColumnRoom.current == null) HEAD else HEAD.copy(fontSize = 19.sp, lineHeight = 26.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (live.demo) DemoBadge()
            Sign(R.drawable.ic_battery_medium, if (live.low != null) c.bad else c.text, 28.dp, "Battery on arrival")
            // A number is never broken. The name before it gets shorter.
            Text(percent(next.arrivalPercent), color = if (live.low != null) c.bad else c.text, style = ROW, maxLines = 1, softWrap = false)
        }
        facts.then?.takeIf { it.startsWith(FERRY_FIRST) || live.atPort }?.let { Text(it, Modifier.padding(top = 6.dp), c.text, style = Type.text) }
    }
} }

/** [content] with true on a phone in landscape with large letters. They grow less there, as on the card above, or "350 kW" would be cut. */
@Composable
private fun SmallScreen(content: @Composable (Boolean) -> Unit) {
    val density = LocalDensity.current
    val tight = density.fontScale > 1.3f && LocalConfiguration.current.screenHeightDp < 480
    if (!tight) content(false) else CompositionLocalProvider(LocalDensity provides Density(density.density, 1.3f)) { content(true) }
}

@Composable
private fun Slower(text: String, modifier: Modifier = Modifier) = Row(
    modifier.fillMaxWidth().background(LocalColours.current.badSoft, RoundedCornerShape(12.dp)).padding(12.dp, 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
) {
    Sign(R.drawable.ic_turtle, LocalColours.current.bad)
    Text(text, color = LocalColours.current.text, style = Type.strong)
}

/** Side by side and each one whole: "02:52", "1 h 38 min", "147 km". With large text long ones get as small as the room needs. */
@Composable
fun Numbers(values: List<String>) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val needed = values.sumOf { measurer.measure(it, ROW, maxLines = 1).size.width } + (values.size - 1) * with(density) { 12.dp.toPx() }
    val share = minOf(1f, constraints.maxWidth / needed)
    // In real sizes, because Android makes large letters grow less than small ones.
    val size = with(density) { ROW.fontSize.toPx() } / density.density * share
    CompositionLocalProvider(LocalDensity provides Density(density.density, 1f)) {
        val style = ROW.copy(fontSize = size.sp, lineHeight = (size * 1.27f).sp)
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) { for (value in values) Text(value, color = LocalColours.current.text, style = style, maxLines = 1) }
    }
}

/** Stands in for numbers that are on their way. */
@Composable
private fun Trouble(live: DriveState) {
    val driving = LocalContext.current.driving
    val dongle by driving.dongle.state.collectAsState()
    val whileCharging by driving.dongle.readWhileCharging.collectAsState()
    val sample by driving.dongle.sample.collectAsState()
    val away by driving.turnedAway.collectAsState()
    val waits by driving.waits.collectAsState()
    val charge by driving.chargeQuestion.collectAsState()
    charge?.let { AskCharge(it) }
    // A tap that does nothing needs a reason, and the passenger a way on.
    if (away || waits != null) Message((waits?.let { "$it: when parked" } ?: "Locked while driving") + "\nWhile the car moves there is only the drive, because the phone can be in the hand of the driver. A passenger can open everything.") {
        WideButton("Passenger") { driving.passenger.value = true }
    }
    live.undo?.takeIf { !live.asks }?.let { stop ->
        Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Text(added(stop), Modifier.weight(1f), LocalColours.current.text, style = Type.strong, maxLines = 1, overflow = TextOverflow.Ellipsis)
            WideButton("Undo", Modifier.weight(1f).heightIn(56.dp).semantics { contentDescription = "Undo, take ${stop.label.substringBefore(',')} out again" }, tap = driving.live::undo)
        }
    }
    live.message?.let { text -> Message(text.replaceFirst(". ", ".\n")) { WideButton("OK", main = true, tap = driving.live::clearMessage) } }
    live.status?.passedChargeStop?.takeIf { !live.asks }?.let { index ->
        Message("Passed ${chargerName(live.plan!!.plan.stops[index])}") {
            // On one line each, so that both stay equally large with large letters.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WideButton(if (live.seeking) "Looking" else "Way back", Modifier.weight(1f).heightIn(56.dp), main = true, enabled = !live.seeking, oneLine = true) { driving.live.backToCharger() }
                WideButton("Skip", Modifier.weight(1f).heightIn(56.dp).semantics { contentDescription = "Skip this charger and go on without it" }) { driving.live.goOnWithout() }
            }
        }
    }
    UrgencyLine(live)
    // An answer that came after Ignore opens only with a tap.
    live.later?.let { WideButton("New plan", Modifier.heightIn(56.dp).semantics { contentDescription = "A new plan for the battery is ready. Show it" }, icon = R.drawable.ic_route) { driving.live.showLater() } }
    if (live.demo) DemoPause()
    if (!live.demo && driving.dongle.chosen != null && unplugs(dongle, whileCharging, readsCharge(dongle, sample), live.stand)) Message("$UNPLUG_SHORT\n$UNPLUG")
    if (live.noGps) Message("No GPS\nThe numbers wait for the next position.")
    // On a ferry the car is off, so silence is normal. At a charger the driver wants to know why. Without a chosen dongle there is nothing to retry.
    val quiet = live.demo || live.atPort || driving.dongle.chosen == null
    if (!quiet && dongle == DongleState.Checking) Note("Reading the battery")
    // Also at a charger, because that is where it happens.
    if (!live.demo) ChargeCard()
    (dongle as? DongleState.Stopped)?.takeIf { !quiet && !dongle.asksToReadCharge && it.reason != StopReason.AC_CHARGING }?.let { stopped -> Message("${stopped.reason.short}\n${stopped.reason.text}") { WideButton("Retry") { driving.dongle.retry() } } }
}

/** What the driver finds when the sheet goes up. */
@Composable
private fun ColumnScope.Rest(live: DriveState, sound: Sound, model: Model) {
    val driving = LocalContext.current.driving
    StopsAhead(live, model)
    if (live.aboard == null && live.status != null) BatteryRow(live)
    live.reason?.takeIf { live.aboard == null && !live.arrived }?.let { Note(it.replaceFirstChar(Char::uppercase) + ".") }
    val moves = (live.speedKmh ?: 0.0) >= STANDS_KMH
    val others = live.others()
    if (others.isNotEmpty()) {
        Heading("Charge somewhere else")
        ListBox(others.map { way ->
            { Item(R.drawable.ic_split, fullName(way.stop), value = difference(way.minutes), second = "${way.stop.charger!!.powerKw.roundToInt()} kW") { driving.live.via(way.asStop()) } }
        })
    }
    ListBox(listOf(
        { Item(R.drawable.ic_zap, "Chargers ahead") { model.openAlong(live.plan) } },
        { Item(R.drawable.ic_add, "Add stop", second = "Stop the car first".takeIf { moves }, end = R.drawable.ic_chevron_right.takeIf { !moves }) { if (!moves) model.openSearch(1) } },
        { Item(R.drawable.ic_route, if (live.replanning) "Planning" else "Plan again from here", end = null, tap = driving.live::replan) },
    ))
    Heading("Sound")
    Segments("Sound", Sound.entries.map { it to it.label }, sound, model::setSound)
    WideButton("End", danger = true, tap = driving::end)
}

/** The way to it is worked out when the driver taps, and comes as a question. */
fun OtherWay.asStop() = stop.asStop()

@Composable
private fun StopsAhead(live: DriveState, model: Model) {
    val plan = live.plan!!.plan
    val status = live.status ?: return
    val times = legs(plan, status, live.passed)
    val now = System.currentTimeMillis()
    var at = 0.0
    ListBox(live.ahead.mapIndexed { i, ahead ->
        val stop = plan.stops[ahead.index]
        at += times[i].first
        val arrive = clock(now + (at * 60_000).toLong(), now)
        at += times[i].second
        val battery = if (stop.charger != null) "${percent(ahead.arrivalPercent)} to ${percent(stop.departurePercent ?: 0.0)} · ${duration(stop.chargeMinutes)}" else percent(ahead.arrivalPercent)
        val icon = if (stop.meal) R.drawable.ic_utensils else if (stop.charger != null) R.drawable.ic_zap else if (ahead.index == plan.stops.lastIndex) R.drawable.ic_flag else R.drawable.ic_map_pin
        val row: @Composable () -> Unit = { Item(icon, stop.name.substringBefore(','), value = arrive, second = battery) { model.openStop(ahead.index, live.plan) } }
        row
    })
}

/** The battery now. Without the car's own value the driver corrects it with one tap for each point. */
@Composable
private fun BatteryRow(live: DriveState) {
    val c = LocalColours.current
    val driving = LocalContext.current.driving
    val status = live.status!!
    val now = status.batteryPercent.roundToInt()
    var typed by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(typed) {
        val value = typed ?: return@LaunchedEffect
        // After the last tap, because each value teaches yabrp something.
        delay(1_200)
        driving.live.type(value)
        typed = null
    }
    val shown = typed ?: now
    CardBox {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            val mine = !status.batteryLive || live.typed
            if (mine) RoundButton(R.drawable.ic_minus, "Battery one lower") { typed = (shown - 1).coerceAtLeast(0) }
            Box(Modifier.weight(1f).height(48.dp).clip(CircleShape).background(c.control), Alignment.Center) {
                Box(Modifier.align(Alignment.CenterStart).fillMaxWidth(shown / 100f).height(48.dp).background(if (live.low != null) c.bad else c.charge))
                Text("$shown%", Modifier.background(c.card, CircleShape).padding(12.dp, 2.dp), c.text, style = Type.title)
            }
            if (mine) RoundButton(R.drawable.ic_add, "Battery one higher") { typed = (shown + 1).coerceAtMost(100) }
        }
        Text("Battery now, " + (driving.chargeQuestion.collectAsState().value?.source ?: batterySource(status, live.typed)), Modifier.padding(top = 8.dp), c.muted, style = Type.small)
    }
}

// ---- A question

private fun questionPage(live: DriveState): SheetPage {
    val offer = live.offer
    val notice = live.notice
    val low = live.low != null && (offer == null || offer.lowBattery)
    // With large letters the chargers of a new stop would leave no room for the map, and the lines above count them.
    @Composable fun below() = offer?.stop != null && LocalDensity.current.fontScale > 1.3f
    return SheetPage(
        "question", first = Stand.LOW, byItself = true,
        head = {
            val c = LocalColours.current
            Row(Modifier.semantics { heading(); liveRegion = LiveRegionMode.Assertive }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Sign(if (low) R.drawable.ic_triangle_alert else if (offer?.stop != null) R.drawable.ic_map_pin else if (offer != null && offer.savedMinutes < 0) R.drawable.ic_route else R.drawable.ic_clock, if (low) c.bad else c.accent, 28.dp)
                Text(questionTitle(live), Modifier.weight(1f), c.text, style = HEAD, maxLines = if (offer?.stop != null) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
                if (live.demo) DemoBadge()
            }
        },
        summary = {
            val c = LocalColours.current
            if (offer == null) {
                if (live.seeking) {
                    Text("Looking for a charger", color = c.text, style = Type.text)
                    LinearProgressIndicator(Modifier.fillMaxWidth(), c.accent, c.control)
                } else live.noOffer?.let { Text(noOfferText(it), color = c.text, style = Type.text) }
            } else {
                // A stop can cost a day. That comes before the chargers, each line whole and as large as it fits.
                if (offer.stop != null) {
                    SmallScreen { Column { offer.costs().forEach { Text(it, color = c.text, style = HEAD, maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(12.sp, HEAD.fontSize, 0.5.sp)) } } }
                    Text(offer.arrival(), color = c.text, style = Type.strong)
                }
                if (!below()) Change(offer.chargers, offer.removed, offer.stop == null)
                val next = offer.response.plan.stops.getOrNull(1)?.takeIf { offer.stop == null }
                val note = offer.response.plan.note?.takeIf { it != live.plan?.plan?.note }
                next?.let { Text("Then ${it.name.substringBefore(',')} with ${percent(it.arrivalPercent ?: 0.0)}, ${arrival(offer)}", color = c.muted, style = Type.text) }
                note?.let { Text("$it.", color = c.text, style = Type.small) }
            }
            if (low) UrgencyLine(live)
            if (low) live.slowerText()?.let { Slower(if (offer != null || live.seeking) "Or: ${it.replaceFirstChar(Char::lowercase)}" else it) }
        },
        body = {
            if (offer != null && below()) Change(offer.chargers, offer.removed, false)
            MapsButton(live)
        },
        foot = {
            val driving = LocalContext.current.driving
            // First, because at a charger it is the most likely answer. Accept and Ignore stay where they always are.
            if (live.mayCharge) WideButton("Charging", Modifier.heightIn(56.dp).semantics { contentDescription = "The car charges here" }, icon = R.drawable.ic_zap, tap = driving.live::charges)
            WideButton("Accept", Modifier.heightIn(56.dp), main = true, enabled = offer != null, tap = driving.live::accept)
            WideButton("Ignore", Modifier.heightIn(56.dp), tap = driving.live::ignore)
            if (live.demo) DemoPause()
        },
    )
}

private fun arrival(offer: Offer): String {
    val now = System.currentTimeMillis()
    return "at the destination ${clock(now + ((offer.response.plan.totals?.totalMinutes ?: 0.0) * 60_000).toLong(), now)}"
}

/** "+ Farville". */
private fun added(stop: Stop) = "+ ${stop.label.substringBefore(',').ifBlank { "Stop" }}"

fun questionTitle(live: DriveState): String {
    val offer = live.offer
    val low = live.notice?.takeIf { offer == null || offer.lowBattery }
    return when {
        low != null -> headline(low) + (live.plan?.plan?.stops?.getOrNull(low.stopIndex ?: -1)?.let { (if (headline(low).startsWith("Not")) " for " else " at ") + it.name.substringBefore(',') } ?: "")
        offer == null -> ""
        offer.stop != null -> added(offer.stop)
        offer.savedMinutes.roundToInt() == 0 -> "Another charger, same time"
        offer.savedMinutes > 0 -> "Save ${duration(offer.savedMinutes)}"
        else -> "${duration(-offer.savedMinutes)} longer"
    }
}

/** Which chargers come and go, with a sign for each and not only a colour. */
@Composable
private fun Change(added: List<PlanStop>, removed: List<PlanStop>, always: Boolean) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    val c = LocalColours.current
    @Composable fun line(icon: Int, color: Color, text: String, sign: String) = Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Sign(icon, color, 22.dp, sign)
        Text(text, color = c.text, style = Type.strong)
    }
    // More than two of each do not fit into a glance.
    fun more(all: List<PlanStop>) = if (all.size > 2) " and ${all.size - 1} more" else ""
    fun few(all: List<PlanStop>) = if (all.size > 2) all.take(1) else all
    few(added).forEach { line(R.drawable.ic_circle_plus, c.charge, "${fullName(it)}, ${duration(it.chargeMinutes)}${more(added)}", "New") }
    few(removed).forEach { line(R.drawable.ic_circle_minus, c.bad, fullName(it) + more(removed), "No longer") }
    if (always && added.isEmpty() && removed.isEmpty()) Text("The same chargers, with other charging times", color = c.text, style = Type.strong)
}

// ---- At the charger

private fun chargingPage(live: DriveState, sound: Sound, model: Model): SheetPage {
    val stop = live.plan!!.plan.stops[live.ahead.first().index]
    val status = live.status!!
    val target = stop.departurePercent ?: 0.0
    return SheetPage(
        "charging", first = Stand.LOW, byItself = true,
        head = {
            val c = LocalColours.current
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Sign(R.drawable.ic_zap, c.charge, 28.dp)
                Text(if (live.charging) "Charging" else driveTitle(live), Modifier.weight(1f).semantics { heading() }, c.text, style = Type.title)
                if (live.demo) DemoBadge()
            }
        },
        summary = {
            val c = LocalColours.current
            val left = live.chargeMinutesLeft()
            val sample by LocalContext.current.driving.dongle.sample.collectAsState()
            // Battery and power are the largest, then the minutes. An old value shows its age, never an old kW.
            val kw = chargeKw(sample, nowS())?.takeIf { live.charging }
            // With a fresh kW the battery comes from the same reading, as in the notification.
            val battery = live.batteryNow(sample, nowS())
            Trouble(live)
            Between {
                Text(percent(battery), color = c.text, style = BIG)
                Text(kw ?: sourceWord(status, live.typed), if (kw == null) Modifier.semantics { contentDescription = batterySource(status, live.typed) } else Modifier, c.text, style = if (kw == null) Type.text else BIG)
            }
            ChargeBar(battery, target)
            Text(if (left < 0.5) "Ready to go" else "${duration(left)} to ${percent(target)}", color = c.text, style = Type.large)
            if (roomForMaps(live)) MapsButton(live)
        },
        body = {
            val driving = LocalContext.current.driving
            val c = LocalColours.current
            if (!roomForMaps(live)) MapsButton(live)
            CardBox {
                Text(fullName(stop), color = c.text, style = Type.strong)
                Text(listOfNotNull("${stop.charger?.powerKw?.roundToInt()} kW", yabrp.android.plugs(stop.charger?.plugs)).joinToString(", "), Modifier.padding(top = 4.dp, bottom = 10.dp), c.muted, style = Type.small)
                NotHere(stop, live)
                WideButton(if (live.seeking) "Looking for a charger" else "Plan without this charger", icon = R.drawable.ic_replace, enabled = !live.seeking) { stop.charger?.let { driving.live.without(it.id) } }
                stop.charger?.let { charger -> WideButton(NEVER, Modifier.padding(top = 8.dp), icon = R.drawable.ic_ban, enabled = !live.seeking) { model.exclude(charger); driving.live.without(charger.id) } }
            }
            Rest(live, sound, model)
        },
    )
}

/** The way out when a charger is not where the map says, or does not work: the ones around it, with one tap, also while the car moves. */
@Composable
private fun NotHere(stop: PlanStop, live: DriveState) {
    val driving = LocalContext.current.driving
    val elsewhere by driving.elsewhere.collectAsState()
    val other = elsewhere?.takeIf { it.missing.charger?.id == stop.charger?.id }
    // Nobody looks for a small button when the car stands, and nobody needs a large one while it moves.
    val stands = (live.speedKmh ?: 0.0) < STANDS_KMH
    // In the narrow column the word needs all the room.
    val air = if ((LocalColumnRoom.current ?: ONE_ROW) < ONE_ROW) 0.dp else 6.dp
    SmallScreen { small -> Row(Modifier.fillMaxWidth().padding(vertical = air), Arrangement.spacedBy(8.dp)) {
        // On the charge page they stand in a card, so in the column there is room for the word only.
        val tight = small || live.atCharger && LocalColumnRoom.current != null
        val high = Modifier.weight(1f).heightIn(if (stands) 64.dp else 48.dp)
        if (other == null) WideButton("Others", high.semantics { contentDescription = "The charger is not here, show others near it" }, icon = R.drawable.ic_replace.takeUnless { tight }) { driving.notHere(stop) }
        else WideButton("Back", high.semantics { contentDescription = "Back, keep this charger" }, icon = R.drawable.ic_back.takeUnless { tight }) { driving.stay() }
        WideButton("Skip", high.semantics { contentDescription = "Skip this stop and leave without a charge" }, icon = R.drawable.ic_ban.takeUnless { tight }) { driving.goOn(live.ahead.firstOrNull()?.index) }
    } }
    if (other == null) return
    Heading("Other chargers near")
    if (other.found == null) Note("Looking for chargers")
    other.problem?.let { Message(it) }
    if (!other.found.isNullOrEmpty()) ListBox(other.found.map { one ->
        { Item(R.drawable.ic_zap, one.charger.name.substringBefore(','), value = glance(one.besideM), second = plugsAndPower(one.charger)) { driving.goTo(one) } }
    })
}

/** The battery now, and with stripes the part that is not needed. */
@Composable
private fun ChargeBar(now: Double, target: Double) {
    val c = LocalColours.current
    Canvas(Modifier.fillMaxWidth().height(40.dp).clip(CircleShape).semantics { contentDescription = "Battery ${percent(now)}, charge to ${percent(target)}" }) {
        drawRect(c.control)
        val end = (size.width * target / 100).toFloat()
        val step = 10.dp.toPx()
        var x = end
        while (x < size.width + size.height) {
            drawLine(c.muted.copy(alpha = 0.5f), Offset(maxOf(x, end), if (x - size.height < end) minOf(size.height, x - end) else size.height), Offset(x, 0f), 2.dp.toPx())
            x += step
        }
        drawRect(c.charge, size = Size((size.width * now / 100).toFloat(), size.height))
        drawRect(c.text, Offset(end - 1.5.dp.toPx(), 0f), Size(3.dp.toPx(), size.height))
    }
}

// ---- On the map

/** The battery now, always in sight. The dot is full when the car itself says it. */
@Composable
fun BatteryPill(live: DriveState) {
    val status = live.status ?: return
    val c = LocalColours.current
    val source = batterySource(status, live.typed)
    val sample by LocalContext.current.driving.dongle.sample.collectAsState()
    val battery = percent(live.batteryNow(sample, nowS()))
    Pill(Modifier.semantics(mergeDescendants = true) { contentDescription = "Battery now $battery, $source" }) {
        Sign(R.drawable.ic_battery_medium, if (live.low != null) c.bad else c.charge, 24.dp)
        Text(battery, color = c.text, style = Type.title)
        Box(Modifier.padding(start = 2.dp).background(if (status.batteryLive && !live.typed) c.charge else c.muted, CircleShape).padding(4.dp))
    }
}

/** No internet. The phone goes on by itself, only a new plan has to wait. */
@Composable
fun OfflinePill(text: String = "Offline") {
    val c = LocalColours.current
    Pill(Modifier.semantics(mergeDescendants = true) { }) {
        Box(Modifier.size(10.dp).background(c.bad, CircleShape))
        Text(text, color = c.text, style = Type.strong)
    }
}

/** A fixed speed camera ahead: a round sign like one beside the road, below the speed, and the metres in steps of 50. */
@Composable
fun CameraSign(ahead: CameraAhead, modifier: Modifier = Modifier) = CardText {
    val c = LocalColours.current
    val metres = ((ahead.metres / 50).roundToInt() * 50).coerceAtLeast(50)
    Column(modifier.semantics(mergeDescendants = true) { contentDescription = "Speed camera in $metres m" }, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.shadow(6.dp, CircleShape).size(60.dp).background(CAMERA_EDGE, CircleShape).padding(6.dp).background(c.card, CircleShape), Alignment.Center) { Sign(R.drawable.ic_cctv, c.text, 32.dp) }
        Text("$metres m", Modifier.padding(top = 2.dp).background(c.card, CircleShape).padding(horizontal = 8.dp), c.text, style = Type.title, maxLines = 1)
    }
}

/** After the end of the app. It goes by itself. */
@Composable
fun WentOnPill() {
    val driving = LocalContext.current.driving
    if (!driving.wentOn.collectAsState().value) return
    LaunchedEffect(Unit) { driving.sawWentOn() }
    Pill(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) { Text("Drive goes on", color = LocalColours.current.text, style = Type.strong) }
}

@Composable
fun SpeedPill(live: DriveState) {
    val speed = live.speedKmh ?: return
    val c = LocalColours.current
    Pill(Modifier.semantics(mergeDescendants = true) { }) {
        Text("${speed.roundToInt()}", color = c.text, style = Type.title)
        Text("km/h", color = c.muted, style = Type.small)
    }
}

@Composable
private fun Pill(modifier: Modifier, content: @Composable () -> Unit) = Row(
    Modifier.shadow(6.dp, CircleShape).background(LocalColours.current.card, CircleShape).heightIn(48.dp).padding(horizontal = 14.dp).then(modifier), Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
) { content() }

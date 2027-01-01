package yabrp.android

import android.os.SystemClock
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.launch
import yabrp.android.drive.CardText
import yabrp.android.drive.DriveState
import yabrp.android.drive.askThenDrive
import yabrp.android.drive.driveGoal
import yabrp.android.drive.driving
import yabrp.android.drive.legs
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.PlanStop
import java.util.Locale

// Sharing a plan or the rest of a drive, and handing the way over to Google Maps.

private const val MAPS = "com.google.android.apps.maps"

/** Nine places on the way and the last one. A browser on a phone takes three. developers.google.com/maps/documentation/urls */
const val MAPS_STOPS = 10
const val BROWSER_STOPS = 4

/** The way through the first [most] of these stops. Without [from] it starts where the phone is. A stop where the car charges nearby is that charger. */
fun mapsLink(stops: List<PlanStop>, wishes: Preferences, from: PlanStop? = null, most: Int = MAPS_STOPS): String {
    fun at(stop: PlanStop) = "%.6f%%2C%.6f".format(Locale.ROOT, stop.lat, stop.lon)
    val sent = stops.take(most)
    val avoid = listOfNotNull("ferries".takeIf { wishes.avoidFerries }, "highways".takeIf { wishes.avoidHighways }, "tolls".takeIf { wishes.avoidTolls })
    return "https://www.google.com/maps/dir/?api=1&travelmode=driving" + (from?.let { "&origin=${at(it)}" } ?: "") + "&destination=${at(sent.last())}" +
        (if (sent.size > 1) "&waypoints=" + sent.dropLast(1).joinToString("%7C", transform = ::at) else "") + (if (avoid.isEmpty()) "" else "&avoid=" + avoid.joinToString("%2C"))
}

/** "3 stops", or what happens when Google does not take all of them. */
fun stopsText(count: Int, most: Int) = if (count > most) "First $most of $count stops" else if (count == 1) "1 stop" else "$count stops"

/** The stops that are left. A charger stays until its charge is known or the driver goes on, because a red light can be near it too. */
val DriveState.stopsLeft: List<PlanStop> get() = plan?.plan?.stops.orEmpty().let { stops -> ahead.filter { status?.visits?.get(it.index) != StopVisit.CHARGED }.mapNotNull { stops.getOrNull(it.index) } }

/**
 * What goes to Google Maps: nothing that is behind the car. Before the first position, also after a restart of the app, and off the road the
 * tracker has no arrivals. Then it is what the plan has after the last stop that is done, and after the place where the car left the road.
 */
val DriveState.stopsToGo: List<PlanStop> get() {
    val now = status
    if (now != null && !now.offRoute) return stopsLeft
    val stops = plan?.plan?.stops.orEmpty()
    val metres = stops.runningFold(0.0) { passed, stop -> passed + stop.distanceM }.drop(1)
    val done = (now?.visits ?: keptVisits).filterValues { it == StopVisit.CHARGED || it == StopVisit.SKIPPED }.keys.maxOrNull() ?: 0
    // A charge stop stays open when the car has driven past it without a charge.
    return stops.filterIndexed { i, _ -> i > maxOf(passed, done) && (now == null || metres[i] >= now.distanceM || i >= (now.chargeStop ?: Int.MAX_VALUE)) }
}

/** Google Maps leads to other stops than yabrp counts with: the plan changed, or the last one that Google took is reached. */
fun DriveState.leavesMaps(handed: List<LatLon>): Boolean {
    fun other(left: List<PlanStop>): Boolean {
        if (left.isEmpty()) return false
        val places = left.map { LatLon(it.lat, it.lon) }
        val on = handed.dropWhile { distanceM(it, places.first()) > SAME_M }
        return on.isEmpty() || on.size > places.size || on.zip(places).any { (a, b) -> distanceM(a, b) > SAME_M }
    }
    // A charger that was done when Google got the stops is not in them, and not in these either.
    return other(stopsLeft)
}

private const val SAME_M = 50.0

private val Context.hasMaps get() = packageManager.getLaunchIntentForPackage(MAPS) != null

/** Opens the app, or the browser when it is not there. */
private fun Context.openMaps(link: String, navigate: Boolean): Boolean {
    val view = Intent(Intent.ACTION_VIEW, Uri.parse(link + if (navigate) "&dir_action=navigate" else "")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    for (intent in listOf(Intent(view).setPackage(MAPS), view)) try {
        startActivity(intent)
        walkLog { "maps ${SystemClock.uptimeMillis()} link sent to ${intent.`package` ?: "any app"}" }
        return true
    } catch (e: ActivityNotFoundException) {
        walkLog { "maps ${SystemClock.uptimeMillis()} no app for ${intent.`package` ?: "the link"}" }
    }
    Toast.makeText(this, "No app for maps", Toast.LENGTH_LONG).show()
    return false
}

/** Google Maps leads from here on. The drive with its battery, warnings and charging goes on in yabrp. */
fun Context.leadWithMaps(from: String) {
    val live = driving.live.state.value
    val stops = live.stopsToGo.take(if (hasMaps) MAPS_STOPS else BROWSER_STOPS)
    walkLog { "maps ${SystemClock.uptimeMillis()} tap from=$from stops=${stops.size} plan=${live.plan?.id} offRoute=${live.status?.offRoute} handed=${driving.handed.value?.size}" }
    // A tap never does nothing without a word.
    if (stops.isEmpty()) return Toast.makeText(this, "No stops left", Toast.LENGTH_LONG).show()
    if (openMaps(mapsLink(stops, model.state.value.wishes), navigate = true)) driving.handOver(stops.map { LatLon(it.lat, it.lon) })
}

/** Back to Google Maps, which still guides. */
fun Context.showMaps() = packageManager.getLaunchIntentForPackage(MAPS)?.let { walkLog { "maps ${SystemClock.uptimeMillis()} opened, no link" }; startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } ?: leadWithMaps("open")

/** Every app but yabrp itself, which takes shared places. */
private fun send(context: Context, text: String) = context.startActivity(
    Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share")
        .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java))),
)

private fun line(time: Long, start: Long, stop: PlanStop, arrive: Double, leave: Double?) =
    "${clock(time, start)}  ${stop.name.substringBefore(',')}  ${percent(arrive)}" + if (stop.charger != null && leave != null) " to ${percent(leave)}, ${duration(stop.chargeMinutes)}" else ""

/** The plan for somebody else: no start, because that is often a home. */
fun shareText(state: AppState): String {
    val stops = state.shownStops
    val totals = state.alternative?.totals ?: state.plan?.plan?.totals ?: return ""
    val times = schedule(stops, totals, state.planStart)
    val lines = stops.indices.drop(1).map { line(times[it].first, state.planStart, stops[it], stops[it].arrivalPercent ?: 0.0, stops[it].departurePercent) }
    return (listOf("To ${stops.last().name.substringBefore(',')}: ${duration(totals.totalMinutes)}, ${kilometres(totals.distanceM)}") + lines + mapsLink(stops.drop(1), state.wishes)).joinToString("\n")
}

/** What is left of a drive. */
fun shareText(live: DriveState, wishes: Preferences, now: Long): String {
    val plan = live.plan!!.plan
    var minutes = 0.0
    val lines = live.ahead.zip(legs(plan, live.status!!, live.passed)).mapNotNull { (ahead, leg) ->
        val stop = plan.stops[ahead.index]
        minutes += leg.first
        val there = now + (minutes * 60_000).toLong()
        minutes += leg.second
        line(there, now, stop, ahead.arrivalPercent, stop.departurePercent).takeIf { stop in live.stopsLeft }
    }
    return (listOf("On the way to ${driveGoal(live)}") + lines + listOfNotNull(live.stopsLeft.takeIf { it.isNotEmpty() }?.let { mapsLink(it, wishes) })).joinToString("\n")
}

/** Google Maps first, then every other app. [text] is made when it is sent, because a drive goes on. */
@Composable
private fun ShareSheet(maps: List<Way>, planId: String?, text: () -> String, close: () -> Unit) = Dialog(close) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    ShareCard(maps.map { way -> way.copy(tap = { close(); way.tap() }) }, planId != null, busy, problem) { linked ->
        if (!linked) { close(); send(context, text()); return@ShareCard }
        busy = true
        problem = null
        scope.launch {
            try {
                val path = context.model.client().shareLink(planId!!).path ?: throw ServerException("NO_LINK", "The server made no link")
                close()
                send(context, text() + "\nThe plan, for 7 days: ${context.model.state.value.server.trimEnd('/')}/${path.trimStart('/')}")
            } catch (e: ServerException) {
                problem = e.message
            }
            busy = false
        }
    }
}

/** One way to go on with Google Maps. */
data class Way(val label: String, val stops: String, @DrawableRes val icon: Int = R.drawable.ic_navigate, val tap: () -> Unit)

@Composable
fun ShareCard(maps: List<Way>, canLink: Boolean, busy: Boolean, problem: String?, send: (linked: Boolean) -> Unit) {
    val c = LocalColours.current
    var linked by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(CARD).background(c.panel).verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) {
        Text("Share", color = c.text, style = Type.title)
        if (maps.isNotEmpty()) ListBox(maps.map { way -> { Item(way.icon, way.label, Modifier.heightIn(64.dp), second = way.stops, tap = way.tap) } })
        ListBox(listOf({ Item(R.drawable.ic_share_2, if (busy) "Making the link" else "Send", Modifier.heightIn(64.dp)) { if (!busy) send(linked) } }))
        if (canLink) Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(48.dp).toggleable(linked, role = Role.Switch) { linked = it }, Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Text("With plan link", Modifier.weight(1f), c.text, style = Type.text)
                Switch(linked, null, colors = SwitchDefaults.colors(checkedTrackColor = c.accent, checkedThumbColor = c.onAccent, uncheckedTrackColor = c.control, uncheckedThumbColor = c.muted, uncheckedBorderColor = c.muted))
            }
            Info("The link shows this plan in a browser for 7 days, without the place where you start. It has the address of your server, and it works only where that server can be reached.")
        }
        problem?.let { Message(it, bad = true) }
    }
}

/** Share on the page of a plan. Call the result on a tap. */
@Composable
fun askShare(state: AppState): () -> Unit {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val live by context.driving.live.state.collectAsState()
    val response = state.plan
    val drive = askThenDrive {
        context.driving.begin(response ?: return@askThenDrive, null)
        if (!context.driving.live.state.value.running) return@askThenDrive
        context.model.openNavigation()
        // The first position comes later, so the stops are those of the plan.
        val stops = response.plan.stops.drop(1).take(if (context.hasMaps) MAPS_STOPS else BROWSER_STOPS)
        if (context.openMaps(mapsLink(stops, state.wishes), navigate = true)) context.driving.handOver(stops.map { LatLon(it.lat, it.lon) })
    }
    if (open && response != null) {
        val stops = state.shownStops
        val count = stopsText(stops.size - 1, if (context.hasMaps) MAPS_STOPS else BROWSER_STOPS)
        val mine = state.alternative == null && !state.changed && problem(response.plan) == null
        ShareSheet(
            listOfNotNull(
                Way("Drive with Google Maps", count, tap = drive).takeIf { mine && !live.running },
                Way("See in Google Maps", count, R.drawable.ic_map_pin) { context.openMaps(mapsLink(stops.drop(1), state.wishes, stops.first(), if (context.hasMaps) MAPS_STOPS else BROWSER_STOPS), navigate = false) },
            ),
            // The server has a link for the best plan only.
            response.id.takeIf { mine }, { shareText(state) },
        ) { open = false }
    }
    return { open = true }
}

/** One tap, and Google Maps leads to the stops that are left. On every page of the drive, because on the map there is not always room. */
@Composable
fun MapsButton(live: DriveState) {
    val context = LocalContext.current
    val handed by context.driving.handed.collectAsState()
    if (live.arrived || live.stopsToGo.isEmpty()) return
    val stale = handed?.let(live::leavesMaps) == true
    WideButton(
        if (stale) "Google Maps · new stops" else if (handed != null) "Google Maps · again" else "Google Maps",
        Modifier.handsOver { context.leadWithMaps("button") }.heightIn(56.dp).semantics { contentDescription = if (stale) "The stops changed. Send them to Google Maps" else "Google Maps leads to the stops that are left" },
        main = stale, icon = R.drawable.ic_navigate, oneLine = true, tap = { context.leadWithMaps("button") },
    )
}

@Composable
fun ShareDrive(live: DriveState) {
    MapButton(R.drawable.ic_share_2, "Share", tap = askShareDrive(live) ?: return)
}

/** Share during a drive: one tap, and one choice. Null when nothing is left. */
@Composable
fun askShareDrive(live: DriveState): (() -> Unit)? {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    if (live.arrived || live.stopsLeft.isEmpty()) return null
    if (open) ShareSheet(
        listOf(Way("Google Maps", stopsText(live.stopsLeft.size, if (context.hasMaps) MAPS_STOPS else BROWSER_STOPS)) { context.leadWithMaps("share") }), live.plan?.id,
        { context.driving.live.state.value.let { now -> if (now.running && now.status != null) shareText(now, context.model.state.value.wishes, System.currentTimeMillis()) else "" } },
    ) { open = false }
    return { open = true }
}

/** Why there is no turn on the screen, and the way back. */
@Composable
fun OtherLeads(google: Boolean, stale: Boolean, send: () -> Unit, show: () -> Unit, own: () -> Unit) = CardText {
    val c = LocalColours.current
    CardBox(color = c.card) {
        Row(Modifier.padding(bottom = 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Sign(if (stale) R.drawable.ic_triangle_alert else R.drawable.ic_navigate, if (stale) c.bad else c.accent, 28.dp)
            Text(if (stale) "New stops" else if (google) "Google Maps leads" else "Another app leads", Modifier.weight(1f), c.text, style = Type.title)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val tap = if (stale) send else show
            if (google) WideButton(if (stale) "Send" else "Open", Modifier.weight(1f).handsOver(tap), main = true, oneLine = true, tap = tap)
            WideButton("Use yabrp", Modifier.weight(1f), oneLine = true, tap = own)
        }
    }
}

package yabrp.android.drive

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import yabrp.android.Badge
import yabrp.android.CardBox
import yabrp.android.LocalColours
import yabrp.android.Message
import yabrp.android.Note
import yabrp.android.R
import yabrp.android.Sign
import yabrp.android.Type
import yabrp.android.WideButton
import yabrp.android.obd.DongleState
import yabrp.shared.api.NoticeKind

/** Above the panel, in the head of the sheet. */
fun driveTitle(state: DriveState) = when {
    state.aboard != null -> "Ferry"
    state.arrived -> "Arrived"
    state.atCharger -> "At the charger"
    else -> "On the way"
}

/** The top of the sheet while the car drives: a warning or an answer, then the battery and the next stop. */
@Composable
fun DrivePanel(state: DriveState) = Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
    val driving = LocalContext.current.driving
    val dongle by driving.dongle.state.collectAsState()
    val message = state.message
    val notice = state.notice
    val replan = @Composable { modifier: Modifier, main: Boolean ->
        WideButton(if (state.replanning) "Planning" else "Replan", modifier, main = main, enabled = !state.replanning, tap = driving.live::replan)
    }
    if (message != null) Message(message) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            replan(Modifier.weight(1f), false)
            WideButton("OK", Modifier.weight(1f), main = true, tap = driving.live::clearMessage)
        }
    } else if (notice != null) Message(notice.text, bad = notice.kind != NoticeKind.SURPLUS) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            replan(Modifier.weight(1f), true)
            WideButton(if (notice.kind == NoticeKind.SURPLUS) "OK" else "Ignore", Modifier.weight(1f), tap = driving.live::ignore)
        }
    }
    DriveFacts(state)
    if (state.noGps) Note("No GPS signal. The numbers wait for the next position.")
    // At a charger and on a ferry the car is off, so silence is normal. Without a chosen dongle there is nothing to retry.
    val quiet = state.demo || state.atCharger || state.aboard != null || driving.dongle.chosen == null
    if (!quiet && dongle == DongleState.Checking) Note("Asking the car for the battery")
    (dongle as? DongleState.Stopped)?.takeIf { !quiet }?.let { stopped ->
        Message(stopped.reason.text) { WideButton("Retry") { driving.dongle.retry() } }
    }
}

/** Battery and next stop. Large, because the driver only glances at it. */
@Composable
fun DriveFacts(state: DriveState) = CardBox {
    val c = LocalColours.current
    // Between the end of the drive and the next screen it is drawn once more.
    if (!state.running) return@CardBox
    val facts = facts(state)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Sign(R.drawable.ic_battery_medium, c.charge, 28.dp)
        Text(facts.battery, color = c.text, style = Type.title.copy(fontSize = 34.sp, lineHeight = 40.sp))
        Text(facts.source, Modifier.weight(1f), c.muted, style = Type.small)
        if (state.demo) Badge("Demo")
    }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Sign(facts.icon, if (facts.icon == R.drawable.ic_zap) c.charge else c.text)
        Text(facts.next, Modifier.weight(1f), c.text, style = Type.large)
        Text(facts.distance, color = c.text, style = Type.large)
    }
    if (facts.arrival != "") Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp)) {
        Text(facts.arrival, Modifier.alignByBaseline(), c.text, style = Type.large)
        Text(facts.planned, Modifier.alignByBaseline(), c.muted, style = Type.text)
    }
    state.reason?.takeIf { !facts.atCharger && state.aboard == null && !state.arrived }?.let { Text(it.replaceFirstChar(Char::uppercase), Modifier.padding(top = 2.dp), c.text, style = Type.text) }
    facts.then?.let { Text(it, Modifier.padding(top = 6.dp), c.muted, style = Type.text) }
}

/** The bottom of the sheet. */
@Composable
fun DriveButtons(state: DriveState, arrived: Boolean, stops: () -> Unit) = Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    val driving = LocalContext.current.driving
    WideButton("Stops", Modifier.weight(1f), tap = stops)
    when {
        arrived || state.atCharger -> WideButton("Continue", Modifier.weight(1.2f), main = true, tap = driving::goOn)
        // The card with a warning or an answer has its own.
        state.notice == null && state.message == null && state.aboard == null && !state.arrived ->
            WideButton(if (state.replanning) "Planning" else "Replan", Modifier.weight(1.2f), enabled = !state.replanning, tap = driving.live::replan)
    }
    WideButton("End", Modifier.weight(1f), tap = driving::end)
}

/** PROTOTYPE. The next turn, at the top of the map. */
@Composable
fun TurnCard(next: NextTurn, modifier: Modifier) = Column(modifier.padding(horizontal = 12.dp).fillMaxWidth().background(LocalColours.current.accentSoft, RoundedCornerShape(24.dp)).padding(16.dp, 12.dp)) {
    val c = LocalColours.current
    val turn = next.turn
    val ink = c.onAccentSoft.toArgb()
    if (turn == null) return@Column Text("Off the route. Drive back, or tap Replan.", color = c.onAccentSoft, style = Type.large)
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(remember(turn, ink) { turnBitmap(turn, 160, ink).asImageBitmap() }, null, Modifier.size(56.dp))
        Column(Modifier.weight(1f)) {
            Text(if (next.metres >= 1000) "%.1f km".format(java.util.Locale.ROOT, next.metres / 1000) else "${(next.metres / 10).toInt() * 10} m", color = c.onAccentSoft, style = Type.title.copy(fontSize = 28.sp, lineHeight = 32.sp))
            Text(turn.text, color = c.onAccentSoft, style = Type.large)
        }
    }
    if (turn.lanes.size > 1) Image(remember(turn, ink) { lanesBitmap(turn.lanes, 96, ink).asImageBitmap() }, "Lanes", Modifier.padding(top = 6.dp).height(34.dp))
    next.then?.let { Text("Then: ${it.text}", Modifier.padding(top = 4.dp), c.onAccentSoft, style = Type.text) }
}

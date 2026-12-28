package yabrp.android.drive

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import yabrp.android.Badge
import yabrp.android.CardBox
import yabrp.android.LocalColours
import yabrp.android.R
import yabrp.android.Sign
import yabrp.android.Type

/** Above the panel, in the head of the sheet. */
fun driveTitle(state: DriveState) = when {
    state.aboard != null -> "Ferry"
    state.arrived -> "Arrived"
    state.atCharger -> "At the charger"
    else -> "On the way"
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

/** In the place of the turns, so that nobody wonders where they are. */
@Composable
fun GuessCard() = Column(Modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(LocalColours.current.card).padding(16.dp, 14.dp)) {
    Text(NO_TURNS, color = LocalColours.current.text, style = Type.title)
    Text(GUESSED, color = LocalColours.current.text, style = Type.text)
}

/** The next turn, at the top of the map. Bright when it is close. */
@Composable
fun TurnCard(next: NextTurn, live: DriveState, modifier: Modifier) {
    val c = LocalColours.current
    val turn = next.turn
    val close = turn != null && next.metres < CLOSE_M
    val ground = if (close) c.accent else c.card
    val color = if (close) c.onAccent else c.text
    val ink = color.toArgb()
    Column(modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(ground)) {
        if (turn == null) return@Column Row(Modifier.padding(16.dp, 14.dp).heightIn(56.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            if (live.looksForRoad) CircularProgressIndicator(Modifier.size(32.dp), color)
            Column {
                Text(if (live.toRoad) TO_ROAD else if (live.foundNoRoad) NO_ROAD else if (live.looksForRoad) "Looking for a new road" else "Off the road of the plan", color = color, style = Type.title)
                if (live.toRoad) Text(if (next.metres < 50_000) "It is ${spoken(next.metres)} from here, and the turns start there." else "The turns start there.", color = color, style = Type.text)
                else if (live.foundNoRoad) Text(ON_WATER, color = color, style = Type.text)
            }
        }
        Row(Modifier.padding(16.dp, 12.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            Image(remember(turn, ink) { turnBitmap(turn, 160, ink).asImageBitmap() }, null, Modifier.size(56.dp))
            Column(Modifier.weight(1f)) {
                Text(if (next.metres >= 1000) "%.1f km".format(java.util.Locale.ROOT, next.metres / 1000) else "${(next.metres / 10).toInt() * 10} m", color = color, style = Type.title.copy(fontSize = 32.sp, lineHeight = 36.sp))
                Text(turn.text, color = color, style = Type.large, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (turn.lanes.size > 1) Image(remember(turn, ink) { lanesBitmap(turn.lanes, 96, ink).asImageBitmap() }, "Lanes", Modifier.padding(start = 16.dp, bottom = 10.dp).height(34.dp))
        next.then?.let { then ->
            Row(Modifier.fillMaxWidth().background(c.control).padding(16.dp, 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Image(remember(then) { turnBitmap(then, 96, c.text.toArgb()).asImageBitmap() }, null, Modifier.size(24.dp))
                Text(then.text, color = c.text, style = Type.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private const val CLOSE_M = 2_000.0

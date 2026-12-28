package yabrp.android.drive

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import yabrp.android.Badge
import yabrp.android.CardBox
import yabrp.android.LocalColours
import yabrp.android.R
import yabrp.android.Sign
import yabrp.android.Type
import yabrp.shared.plan.Turn
import kotlin.math.roundToInt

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

/** Near the charger there is nothing else to look for: where it is, what it is, and the last turns to it. */
@Composable
fun GoalCard(goal: Goal, next: NextTurn?, missed: Boolean) = CardText {
    val c = LocalColours.current
    Column(Modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(c.accent)) {
        if (missed) Text("You passed the charger, turn back", Modifier.fillMaxWidth().background(c.bad).padding(16.dp, 8.dp), if (c.dark) c.panel else Color.White, style = Type.title)
        Row(Modifier.padding(12.dp, 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Box(contentAlignment = Alignment.Center) {
                if (goal.turnDeg == null) Icon(painterResource(R.drawable.ic_zap), null, Modifier.size(80.dp), c.onAccent)
                else Icon(painterResource(R.drawable.ic_arrow_up), goal.where(), Modifier.size(92.dp).rotate(goal.turnDeg.toFloat()), c.onAccent)
            }
            Column(Modifier.weight(1f)) {
                Text(glance(goal.metres), color = c.onAccent, style = Type.title.copy(fontSize = 44.sp, lineHeight = 48.sp, fontWeight = FontWeight.Bold), maxLines = 1)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Sign(R.drawable.ic_zap, c.onAccent, 26.dp, "Charge here")
                    Text(goal.stop.charger?.network ?: goal.stop.name.substringBefore(','), color = c.onAccent, style = SIGN, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(listOfNotNull(yabrp.android.plugs(goal.stop.charger?.plugs), goal.stop.charger?.powerKw?.let { "${it.roundToInt()} kW" }).joinToString(", "), color = c.onAccent, style = Type.large)
                goal.stop.name.substringBefore(',').takeIf { it != goal.stop.charger?.network }?.let { Text(it, color = c.onAccent, style = Type.text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        val turn = next?.turn?.takeIf { it.type != "arrive" } ?: return@Column
        Row(Modifier.fillMaxWidth().background(c.control).padding(16.dp, 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Image(remember(turn, c) { turnBitmap(turn, 200, c.text.toArgb()).asImageBitmap() }, turn.text, Modifier.size(56.dp))
            Text(glance(next.metres), color = c.text, style = Type.title.copy(fontSize = 30.sp, lineHeight = 36.sp))
            turn.road?.let { Shield(it, 26) }
            (turn.toward?.takeIf { it != goal.stop.charger?.network } ?: turn.street)?.let { Text(it, color = c.text, style = Type.large, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

/** In the place of the turns, so that nobody wonders where they are. */
@Composable
fun GuessCard() = Column(Modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(LocalColours.current.card).padding(16.dp, 14.dp)) {
    Text(NO_TURNS, color = LocalColours.current.text, style = Type.title)
    Text(GUESSED, color = LocalColours.current.text, style = Type.text)
}

/** The largest letters of Android would push the arrow off this card, and its numbers are large already. */
@Composable
private fun CardText(content: @Composable () -> Unit) = LocalDensity.current.let { CompositionLocalProvider(LocalDensity provides Density(it.density, it.fontScale.coerceAtMost(1.3f)), content = content) }

/** The number of a road, as on its signs. */
@Composable
fun Shield(number: String, high: Int = 30) = Text(
    number, Modifier.background(Color(0xFF1F6B4C), RoundedCornerShape(6.dp)).border(2.dp, Color.White, RoundedCornerShape(6.dp)).padding(9.dp, 2.dp),
    Color.White, style = Type.title.copy(fontSize = (high * 0.8f).sp, lineHeight = high.sp, fontWeight = FontWeight.Bold), maxLines = 1,
)

/** "73 km", "1.1 km", "240 m". */
fun glance(metres: Double) = if (metres >= 9_950) "${(metres / 1000).roundToInt()} km" else if (metres >= 950) "%.1f km".format(java.util.Locale.ROOT, metres / 1000) else "${(metres / 10).toInt() * 10} m"

/** What stands on the sign: the place, or the name of a road without a number. */
fun sign(turn: Turn): String? = turn.toward ?: turn.street ?: if (turn.road != null) null else turn.text.substringAfter(" toward ", "").ifEmpty { turn.text.substringAfter(" onto ", "") }.substringBefore(". ").ifEmpty { null }

/** The next turn, at the top of the map. For a glance: an arrow, how far, and the sign. The whole sentence is for the voice. */
@Composable
fun TurnCard(next: NextTurn, live: DriveState, modifier: Modifier) = CardText {
    val c = LocalColours.current
    val turn = next.turn
    val close = turn != null && next.metres < CLOSE_M
    val ground = if (close) c.accent else c.card
    val color = if (close) c.onAccent else c.text
    val ink = color.toArgb()
    Column(modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(ground).semantics(mergeDescendants = true) { contentDescription = turn?.text.orEmpty() }) {
        if (turn == null) return@Column Row(Modifier.padding(16.dp, 14.dp).heightIn(56.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            if (live.looksForRoad) CircularProgressIndicator(Modifier.size(32.dp), color)
            Column {
                Text(if (live.toRoad) TO_ROAD else if (live.foundNoRoad) NO_ROAD else if (live.looksForRoad) "Looking for a new road" else "Off the road of the plan", color = color, style = Type.title)
                if (live.toRoad) Text(if (next.metres < 50_000) "It is ${spoken(next.metres)} from here, and the turns start there." else "The turns start there.", color = color, style = Type.text)
                else if (live.foundNoRoad) Text(ON_WATER, color = color, style = Type.text)
            }
        }
        val shown = if (next.far) Turn(turn.lineM, "", "straight") else turn
        Row(Modifier.padding(start = 12.dp, end = 16.dp, top = 10.dp, bottom = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Image(remember(shown, ink) { turnBitmap(shown, 280, ink).asImageBitmap() }, null, Modifier.size(if (next.far) 72.dp else 96.dp))
            Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                Text(glance(next.metres), color = color, style = Type.title.copy(fontSize = 44.sp, lineHeight = 48.sp, fontWeight = FontWeight.Bold), maxLines = 1)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val words = if (next.far) null else sign(turn)
                    if (next.far) Text(if (next.follow != null) "Follow" else "Straight on", color = color, style = SIGN)
                    turn.exitNumber?.takeUnless { next.far }?.let { Text("Exit $it", color = color, style = SIGN, maxLines = 1) }
                    (if (next.far) next.follow else turn.road)?.let { Shield(it) }
                    words?.let { Text(it, color = color, style = SIGN, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
        // On a motorway a driver changes lanes early, in a town there is another turn before.
        if (!next.far && turn.lanes.size > 1 && next.metres < (if ((live.speedKmh ?: 0.0) > 75) 2_000 else 600)) {
            Image(remember(turn, ink) { lanesBitmap(turn.lanes, 160, ink).asImageBitmap() }, "Lanes", Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp).height(48.dp), alignment = Alignment.CenterStart)
        }
        val charger = live.status?.chargeStop?.let { live.plan!!.plan.stops[it].charger }
        if (charger != null && next.then == null && (next.toStopM ?: Double.MAX_VALUE) < 2_500) Row(Modifier.fillMaxWidth().background(c.control).padding(16.dp, 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Sign(R.drawable.ic_zap, c.charge, 28.dp, "Charging stop")
            Text(charger.network ?: charger.name, Modifier.weight(1f), c.text, style = Type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(glance(next.toStopM!!), color = c.text, style = Type.title)
        }
        next.then?.takeUnless { next.far }?.let { then ->
            Row(Modifier.fillMaxWidth().background(c.control).padding(16.dp, 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Text("then", color = c.text, style = Type.large)
                Image(remember(then) { turnBitmap(then, 140, c.text.toArgb()).asImageBitmap() }, null, Modifier.size(40.dp))
                then.road?.let { Shield(it, 24) }
                sign(then)?.let { Text(it, color = c.text, style = Type.large, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}

private val SIGN = Type.title.copy(fontSize = 25.sp, lineHeight = 32.sp)
private const val CLOSE_M = 1_000.0

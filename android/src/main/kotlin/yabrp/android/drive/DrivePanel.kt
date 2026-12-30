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
import androidx.compose.foundation.text.TextAutoSize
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
import yabrp.android.Info
import yabrp.android.LocalColours
import yabrp.android.NearCharge
import yabrp.android.R
import yabrp.android.Sign
import yabrp.android.Type
import yabrp.android.chargesNear
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.Turn
import kotlin.math.roundToInt

/** Above the panel, in the head of the sheet. */
fun driveTitle(state: DriveState) = when {
    state.aboard != null -> "Ferry"
    state.arrived -> "Arrived"
    state.atCharger -> "Arrived"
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
        if (state.demo) DemoBadge()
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

/** The name once, the longer one: "Recharge McDonald's Eidsvoll" of Recharge is "McDonald's Eidsvoll". A short name fits whole, and "Dal" alone would be the town. */
fun chargerName(stop: PlanStop) = if (stop.chargesNear) stop.name.substringBefore(',') else stop.name.substringBefore(',').trim().let { name -> stop.charger?.network?.let { name.takeIf { name.length <= SHORT_NAME } ?: name.removePrefix(it).trim(' ', '-', ':').ifEmpty { it } } ?: name }

private const val SHORT_NAME = 14

/** "6 × 300 kW". */
fun plugsAndPower(charger: PlanCharger) = listOfNotNull(charger.plugs?.let { "$it ×" }, "${charger.powerKw.roundToInt()} kW").joinToString(" ")

/** No turn is left: this way to the charger. After driving past it the arrow turns back. [compact] in the narrow column of a wide screen. */
@Composable
fun GoalCard(goal: Goal, missed: Boolean, compact: Boolean = false) = CardText {
    val icon = if (compact) 64.dp else 96.dp
    val c = LocalColours.current
    Column(Modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(if (missed) c.bad else c.accent).semantics(mergeDescendants = true) { contentDescription = (if (missed) "You passed the charger, turn back. " else "Charge here. ") + "${goal.stop.name}, ${goal.where()}" + goal.stop.walkM?.let { ". Then walk $it m" }.orEmpty() }) {
        val ink = if (missed) c.badInk else c.onAccent
        Row(Modifier.padding(12.dp, 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            if (missed) Image(remember(ink) { turnBitmap(Turn(0.0, "", "turn", "uturn"), 280, ink.toArgb()).asImageBitmap() }, null, Modifier.size(icon))
            else Icon(painterResource(R.drawable.ic_zap), null, Modifier.size(icon).padding(8.dp), ink)
            Column(Modifier.weight(1f)) {
                Distance(goal.metres, ink, compact)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (missed) Sign(R.drawable.ic_zap, ink, 26.dp)
                    Text(chargerName(goal.stop), color = ink, style = if (compact) SIGN_SMALL else SIGN, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                goal.stop.walkM?.let { NearCharge(goal.stop.charger!!, it, ink, ink) }
            }
            // Where it is, when it is not straight ahead.
            goal.turnDeg?.takeIf { !missed && it in 25.0..335.0 }?.let { Icon(painterResource(R.drawable.ic_arrow_up), null, Modifier.size(44.dp).rotate(it.toFloat()), ink) }
        }
    }
}

/** In the place of the turns, so that nobody wonders where they are. */
@Composable
fun GuessCard() = Column(Modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(LocalColours.current.card).padding(16.dp, 14.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) { Text(NO_TURNS, Modifier.weight(1f), LocalColours.current.text, style = Type.title); Info(GUESSED) }
}

/** The largest letters of Android would push the arrow off this card, and its numbers are large already. */
@Composable
internal fun CardText(content: @Composable () -> Unit) = LocalDensity.current.let { CompositionLocalProvider(LocalDensity provides Density(it.density, it.fontScale.coerceAtMost(1.3f)), content = content) }

/** The number of a road, as on its signs. */
@Composable
fun Shield(number: String, high: Int = 30) = Text(
    number, Modifier.background(Color(0xFF1F6B4C), RoundedCornerShape(6.dp)).border(2.dp, Color.White, RoundedCornerShape(6.dp)).padding(9.dp, 2.dp),
    Color.White, style = Type.title.copy(fontSize = (high * 0.8f).sp, lineHeight = high.sp, fontWeight = FontWeight.Bold), maxLines = 1,
    // Smaller before it is cut: "E" is not the E 18.
    softWrap = false, autoSize = TextAutoSize.StepBased(10.sp, (high * 0.8f).sp, 1.sp),
)

/** "73 km", "1.1 km", "240 m", "Now". */
fun glance(metres: Double) = if (metres >= 9_950) "${(metres / 1000).roundToInt()} km" else if (metres >= 950) "%.1f km".format(java.util.Locale.ROOT, metres / 1000) else if (metres < 10) "Now" else "${(metres / 10).toInt() * 10} m"

/** What stands on the sign: the place, or the name of a road without a number. */
fun sign(turn: Turn): String? = turn.toward ?: turn.street ?: if (turn.road != null) null else turn.text.substringBefore(" toward the charger ").substringAfter(" toward ", "").ifEmpty { turn.text.substringBefore(" toward the charger ").substringAfter(" onto ", "") }.substringBefore(". ").ifEmpty { null }

/** The next turn, at the top of the map. For a glance: an arrow, how far, and the sign. The whole sentence is for the voice. [compact] in the narrow column of a wide screen. */
@Composable
fun TurnCard(next: NextTurn, live: DriveState, modifier: Modifier, compact: Boolean = false) = CardText {
    val sign = if (compact) SIGN_SMALL else SIGN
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
                if (live.toRoad) { if (next.metres < 50_000) Text(glance(next.metres), color = color, style = Type.title.copy(fontSize = 34.sp, lineHeight = 40.sp)) } else if (live.foundNoRoad) Text(ON_WATER, color = color, style = Type.text)
            }
        }
        val shown = if (next.far) Turn(turn.lineM, "", "straight") else turn
        Row(Modifier.padding(start = 12.dp, end = 16.dp, top = 10.dp, bottom = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Image(remember(shown, ink) { turnBitmap(shown, 280, ink).asImageBitmap() }, null, Modifier.size(if (compact) 64.dp else if (next.far) 72.dp else 96.dp))
            Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                Distance(next.metres, color, compact)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    // In the narrow column the numbers of the exit and the road have no room for a word beside them. "Exi…" helps nobody.
                    val words = sign(turn)?.takeUnless { next.far || compact && turn.exitNumber != null && turn.road != null }
                    if (next.far) Text(if (next.follow != null) "Follow" else "Straight on", color = color, style = sign, maxLines = 1)
                    // The numbers stay whole, and the words get shorter.
                    turn.exitNumber?.takeUnless { next.far }?.let { Text("Exit $it", color = color, style = sign, maxLines = 1, softWrap = false) }
                    (if (next.far) next.follow else turn.road)?.let { Shield(it, if (compact) 24 else 30) }
                    words?.let { Text(it, Modifier.weight(1f, fill = false), color, style = sign, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
        // On a motorway a driver changes lanes early, in a town there is another turn before.
        if (!next.far && turn.lanes.size > 1 && next.metres < (if ((live.speedKmh ?: 0.0) > 75) 2_000 else 600)) {
            Image(remember(turn, ink) { lanesBitmap(turn.lanes, 160, ink).asImageBitmap() }, "Lanes", Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp).height(48.dp), alignment = Alignment.CenterStart)
        }
        val then = next.then?.takeUnless { next.far || it.type == "arrive" }
        val charger = live.status?.chargeStop?.let { live.plan!!.plan.stops[it] }?.takeIf { it.charger != null && (next.toStopM ?: Double.MAX_VALUE) < 2_500 }
        // One small row below: the turn that follows at once, and the charger that all this leads to.
        if (then != null || charger != null) Row(Modifier.fillMaxWidth().background(if (live.missed) c.bad else c.control).padding(16.dp, 6.dp).heightIn(40.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            val color = if (live.missed) c.badInk else c.text
            if (then != null) {
                Text("then", color = color, style = Type.large)
                Image(remember(then, color) { turnBitmap(then, 140, color.toArgb()).asImageBitmap() }, null, Modifier.size(40.dp))
                if (charger == null) {
                    then.road?.let { Shield(it, 24) }
                    sign(then)?.let { Text(it, color = color, style = Type.large, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
            if (charger != null) {
                Sign(R.drawable.ic_zap, if (live.missed) color else c.charge, 26.dp, if (live.missed) "You passed the charger" else "Charging stop")
                Text(chargerName(charger), Modifier.weight(1f), color, style = Type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(glance(next.toStopM!!), color = color, style = Type.title)
            }
        }
    }
}

private val SIGN = Type.title.copy(fontSize = 25.sp, lineHeight = 32.sp)
private val SIGN_SMALL = Type.title.copy(fontSize = 20.sp, lineHeight = 26.sp)

private fun distance(compact: Boolean) = Type.title.copy(fontSize = if (compact) 34.sp else 44.sp, lineHeight = if (compact) 38.sp else 48.sp, fontWeight = FontWeight.Bold)

/** On a narrow screen the number gets smaller, because "1.7" without its unit says nothing. */
@Composable
private fun Distance(metres: Double, color: Color, compact: Boolean) = distance(compact).let {
    Text(glance(metres), color = color, style = it, maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(16.sp, it.fontSize, 1.sp))
}

private const val CLOSE_M = 1_000.0

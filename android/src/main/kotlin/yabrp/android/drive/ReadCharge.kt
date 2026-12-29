package yabrp.android.drive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import yabrp.android.CardBox
import yabrp.android.LocalColours
import yabrp.android.Note
import yabrp.android.R
import yabrp.android.Sign
import yabrp.android.SignChip
import yabrp.android.Type
import yabrp.android.WideButton
import yabrp.android.duration
import yabrp.android.percent
import kotlinx.coroutines.delay
import yabrp.android.obd.DongleState
import yabrp.android.obd.StopReason
import yabrp.shared.api.LiveSample
import kotlin.math.roundToInt

/** The reader stopped at a DC charge, and a tap on Read may allow it (design 11.7, rule 7). */
val DongleState.asksToReadCharge get() = this is DongleState.Stopped && reason == StopReason.FAST_CHARGING

/** No answer is what a car says that is off. */
private val OFF = setOf(StopReason.CAR_OFF, StopReason.CAR_OFF_OR_CHARGING)

/** Where the car is in a real drive. [ENDED] is after one, and [NONE] is before the first and in a demo. */
enum class Stand { NONE, MOVES, CHARGER, ARRIVED, ENDED }

val DriveState.stand get() = if (!running || demo) Stand.NONE else if (arrived) Stand.ARRIVED else if (atCharger) Stand.CHARGER else Stand.MOVES

/**
 * Whether the driver has to unplug the dongle before leaving the locked car: at an AC charge, when the car went off at a charger, and
 * always at the end of a drive, because at home the plug comes after it. Never while yabrp offers to read a charge or [readsCharge],
 * because that needs the dongle in the car.
 */
fun unplugs(dongle: DongleState, whileCharging: Boolean, readsCharge: Boolean, stand: Stand): Boolean {
    if (whileCharging || readsCharge || dongle.asksToReadCharge) return false
    val reason = (dongle as? DongleState.Stopped)?.reason
    return stand == Stand.ARRIVED || stand == Stand.ENDED || reason == StopReason.AC_CHARGING || stand == Stand.CHARGER && reason in OFF
}

/** The dongle reads a charge now. */
fun readsCharge(dongle: DongleState, sample: LiveSample?) = dongle == DongleState.Reading && sample?.isCharging == 1

/** With a fresh reading of a charge it is the number that comes with the kW, so that no two numbers are on the screen. */
fun DriveState.batteryNow(sample: LiveSample?, nowS: Double) = sample?.soc?.takeIf { charging && chargeKw(sample, nowS) != null } ?: status!!.batteryPercent

/** A charge symbol, a few words and Read. The button sits below, so large text never squeezes it. */
@Composable
fun ReadCharge(read: () -> Unit) = CardBox {
    val c = LocalColours.current
    Row(Modifier.padding(bottom = 10.dp).clearAndSetSemantics { contentDescription = StopReason.FAST_CHARGING.text }, Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Sign(R.drawable.ic_battery_charging, c.charge, 28.dp)
        Text("Car on, unlocked", color = c.text, style = Type.text)
    }
    WideButton("Read", main = true, tap = read)
}

/** The switch on the dongle's card, and the one thing to know before turning it on. */
@Composable
fun ReadWhileCharging() {
    val c = LocalColours.current
    val dongle = LocalContext.current.driving.dongle
    val on by dongle.readWhileCharging.collectAsState()
    Row(Modifier.fillMaxWidth().heightIn(48.dp).toggleable(on, role = Role.Switch, onValueChange = dongle::readWhileCharging), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Sign(R.drawable.ic_battery_charging, c.charge, 24.dp)
        Text("Read battery while charging", Modifier.weight(1f), c.text, style = Type.text)
        Switch(on, null, colors = SwitchDefaults.colors(checkedTrackColor = c.accent, checkedThumbColor = c.onAccent, uncheckedTrackColor = c.control, uncheckedThumbColor = c.muted, uncheckedBorderColor = c.muted))
    }
    Note("Can set off a car alarm.")
}

/** On the drive and the charge page: Read at a DC charge, the switch at an AC charge, and once after Read the offer "Always". */
@Composable
fun ChargeCard() {
    val dongle = LocalContext.current.driving.dongle
    val state by dongle.state.collectAsState()
    val offers by dongle.offersAlways.collectAsState()
    ChargeCard(state, offers, dongle::readCharge) { dongle.readWhileCharging(true) }
}

@Composable
fun ChargeCard(state: DongleState, offersAlways: Boolean, read: () -> Unit, always: () -> Unit) {
    val c = LocalColours.current
    when {
        state.asksToReadCharge -> ReadCharge(read)
        state is DongleState.Stopped && state.reason == StopReason.AC_CHARGING -> CardBox {
            Row(Modifier.clearAndSetSemantics { contentDescription = StopReason.AC_CHARGING.text }, Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Sign(R.drawable.ic_battery_charging, c.charge, 28.dp)
                Text("AC", color = c.text, style = Type.text)
            }
            ReadWhileCharging()
        }
        offersAlways && state == DongleState.Reading -> SignChip(R.drawable.ic_battery_charging, "Always", label = "Always read the battery while charging", tap = always)
    }
}

/** The time for [chargeKw] and [chargeLine], new every 10 seconds, so that an old kW goes away by itself. */
@Composable
fun nowS(): Double {
    var now by remember { mutableDoubleStateOf(System.currentTimeMillis() / 1000.0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(10_000)
            now = System.currentTimeMillis() / 1000.0
        }
    }
    return now
}

/**
 * "72% · 38 kW · 18 min" while the dongle reads a charge, with the minutes to the planned % when there is a plan. A value older than
 * 90 seconds gives its age and no kW: "72% · 3 min ago".
 */
fun chargeLine(sample: LiveSample?, nowS: Double, minutesLeft: Double? = null): String? {
    val charge = sample?.takeIf { it.isCharging == 1 } ?: return null
    val kw = chargeKw(charge, nowS)
    val age = (nowS - (charge.utc ?: 0.0)).takeIf { kw == null }?.let { "${duration(it / 60)} ago" }
    return listOfNotNull(charge.soc?.let(::percent), kw ?: age, minutesLeft?.takeIf { kw != null && it >= 0.5 }?.let(::duration)).joinToString(" · ")
}

/** "38 kW" while the dongle reads a charge, from a sample of the last 90 seconds. Rounds come every 30 seconds. */
fun chargeKw(sample: LiveSample?, nowS: Double): String? = sample?.takeIf { it.isCharging == 1 && nowS - (it.utc ?: 0.0) <= 90 }?.power?.let { "${(-it).roundToInt()} kW" }

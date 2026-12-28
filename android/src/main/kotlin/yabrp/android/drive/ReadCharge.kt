package yabrp.android.drive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import yabrp.android.CardBox
import yabrp.android.LocalColours
import yabrp.android.R
import yabrp.android.Sign
import yabrp.android.Type
import yabrp.android.WideButton
import yabrp.android.obd.DongleState
import yabrp.android.obd.StopReason
import yabrp.shared.api.LiveSample
import kotlin.math.roundToInt

/** The reader stopped at a DC charge, and a tap on Read may allow it (design 11.7, rule 7). */
val DongleState.asksToReadCharge get() = this is DongleState.Stopped && reason == StopReason.FAST_CHARGING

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

/** "38 kW" while the dongle reads a charge, from a sample of the last 90 seconds. Rounds come every 30 seconds. */
fun chargeKw(sample: LiveSample?, nowS: Double): String? = sample?.takeIf { it.isCharging == 1 && nowS - (it.utc ?: 0.0) <= 90 }?.power?.let { "${(-it).roundToInt()} kW" }

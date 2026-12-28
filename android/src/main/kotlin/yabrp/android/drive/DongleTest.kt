package yabrp.android.drive

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import yabrp.android.CardBox
import yabrp.android.Heading
import yabrp.android.LocalColours
import yabrp.android.Message
import yabrp.android.Note
import yabrp.android.Type
import yabrp.android.WideButton
import yabrp.android.obd.DongleState
import yabrp.android.obd.Extent

/** A page of the settings in test builds, for the parked car. Every button goes through DongleReader, so the rules of design 11.7 hold here too. */
@Composable
fun DongleTest() {
    val context = LocalContext.current
    val dongle = context.driving.dongle
    val state by dongle.state.collectAsState()
    if (dongle.chosen == null) return Message("First choose the dongle: Settings, Vehicle, Dongle in the car.")
    val busy = state == DongleState.Checking || state == DongleState.Reading
    Note("Try the three steps in this order. After each one, copy the text. It has no position and no device address.")
    WideButton("1. Connect. Asks the car nothing", main = true, enabled = !busy) { dongle.retry(Extent.VOLTAGE) }
    WideButton("2. One check. Asks the car once", main = true, enabled = !busy) { dongle.retry(Extent.CHECK) }
    WideButton("3. Read all values. At most 9 questions", main = true, enabled = !busy) { dongle.retry(Extent.ROUND) }
    if (busy) {
        Note("Working. This takes up to 30 seconds.")
        WideButton("Stop", tap = dongle::stop)
    }
    if (state is DongleState.Stopped) {
        val report = dongle.report()
        Heading("Result")
        WideButton("Copy the text") { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("yabrp dongle test", report)) }
        CardBox { SelectionContainer { Text(report, color = LocalColours.current.text, style = Type.tiny, fontFamily = FontFamily.Monospace) } }
    }
}

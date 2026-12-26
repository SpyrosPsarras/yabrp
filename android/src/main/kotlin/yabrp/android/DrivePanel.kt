package yabrp.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Battery now and at the next stop, at the top of the sheet while the car drives. The live part of the app fills it. */
@Composable
fun DrivePanel(battery: String, next: String, warning: String? = null, replan: (() -> Unit)? = null) = Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
    val c = LocalColours.current
    warning?.let { text -> Message(text, bad = true, action = replan?.let { { WideButton("Replan", main = true, tap = it) } }) }
    CardBox(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Sign(R.drawable.ic_battery_medium, c.charge)
            Text(battery, color = c.text, style = Type.title)
        }
        if (next.isNotEmpty()) Text(next, Modifier.padding(top = 6.dp), color = c.text, style = Type.text)
    }
}

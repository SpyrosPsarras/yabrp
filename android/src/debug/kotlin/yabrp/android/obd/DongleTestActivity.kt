package yabrp.android.obd

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/** For the owner in the parked car. Every button goes through [DongleReader], so the rules of design 11.7 hold here too. */
class DongleTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val dongle = Dongle.of(this)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Screen(dongle, ::copy) } } }
    }

    private fun copy(text: String) =
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("yabrp dongle test", text))
}

@Composable
private fun Screen(dongle: Dongle, copy: (String) -> Unit) {
    val state by dongle.state.collectAsState()
    var allowed by remember { mutableStateOf(dongle.mayConnect) }
    var chosen by remember { mutableStateOf(dongle.chosen) }
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { allowed = dongle.mayConnect }
    val busy = state == DongleState.Checking || state == DongleState.Reading

    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(8.dp)) {
        Text("yabrp dongle test", style = MaterialTheme.typography.headlineSmall)
        if (!allowed) {
            Text("yabrp needs \"Nearby devices\" to talk to a paired dongle.")
            Button({ ask.launch(Dongle.PERMISSIONS) }) { Text("Allow") }
            return@Column
        }
        if (chosen == null) {
            // Vgate's guide: vLinker MC-Android is the Classic side, vLinker MC-IOS the Low Energy side.
            Text("Pair the dongle in Android's Bluetooth settings first: \"vLinker MC-Android\" or \"vLinker MC\", code 1234. Then choose it here.")
            var paired by remember { mutableStateOf(dongle.paired()) }
            for (device in paired) {
                OutlinedButton({ dongle.choose(device); chosen = device.name }, Modifier.fillMaxWidth()) { Text(device.name) }
            }
            if (paired.isEmpty()) Text("No paired devices, or Bluetooth is off.")
            Button({ paired = dongle.paired() }) { Text("Look again") }
            return@Column
        }
        Text("Dongle: $chosen")
        Wide("1. Connect. Sends the car nothing", !busy) { dongle.retry(Extent.VOLTAGE) }
        Wide("2. One check. Sends 1 request", !busy) { dongle.retry(Extent.CHECK) }
        Wide("3. One round. Sends at most 9 requests", !busy) { dongle.retry(Extent.ROUND) }
        if (busy) {
            Text("Working. This takes up to 30 seconds.")
            OutlinedButton(dongle::stop) { Text("Stop") }
        }
        if (state is DongleState.Stopped) {
            val report = dongle.report()
            Button({ copy(report) }) { Text("Copy the text below") }
            SelectionContainer { Text(report, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
        OutlinedButton({ dongle.choose(null); chosen = null }, enabled = !busy) { Text("Choose another dongle") }
    }
}

@Composable
private fun Wide(text: String, enabled: Boolean, action: () -> Unit) = Button(action, Modifier.fillMaxWidth(), enabled) { Text(text) }

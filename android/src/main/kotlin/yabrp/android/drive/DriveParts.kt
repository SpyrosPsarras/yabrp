package yabrp.android.drive

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import yabrp.android.AppState
import yabrp.android.CarBattery
import yabrp.android.Model
import yabrp.android.duration
import yabrp.android.obd.Dongle
import yabrp.android.obd.DongleState
import yabrp.android.percent
import yabrp.shared.api.PlanResponse

private const val FRESH_MS = 120_000L

/** Where a battery % of the car comes from: live, estimate, or how old it is. */
fun carBatteryText(value: CarBattery, nowMs: Long): String {
    val age = nowMs - value.atMs
    return when {
        age > FRESH_MS -> (if (value.live) "From the car" else "Estimate") + ", ${duration(age / 60_000.0)} ago"
        value.live -> "Live from the car"
        else -> "Estimate, the car is silent"
    }
}

/** Says where the start battery of a new plan comes from, and offers the value of the car when the user typed another one. */
@Composable
fun StartBattery(state: AppState, model: Model) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.carBattery) {
        while (true) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }
    val car = state.carBattery
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (state.batteryTyped) "Typed" else car?.let { carBatteryText(it, now) } ?: "Not read from the car, set it yourself",
            Modifier.weight(1f), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
        )
        if (state.batteryTyped && car != null) TextButton(model::useCarBattery) { Text("Use ${percent(car.percent)}. ${carBatteryText(car, now)}") }
    }
}

/** Chooses the dongle in the settings. */
@Composable
fun DongleSettings() {
    val dongle = LocalContext.current.driving.dongle
    val state by dongle.state.collectAsState()
    var allowed by remember { mutableStateOf(dongle.mayConnect) }
    var chosen by remember { mutableStateOf(dongle.chosen) }
    var paired by remember { mutableStateOf(dongle.paired()) }
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        allowed = dongle.mayConnect
        paired = dongle.paired()
    }
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        Text("Dongle in the car", style = MaterialTheme.typography.titleMedium)
        val name = chosen
        if (name != null) {
            Text(name)
            (state as? DongleState.Stopped)?.let { Text(it.reason.text, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (state == DongleState.Reading) Text("Reads the car", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton({ dongle.retry() }, Modifier.heightIn(48.dp), enabled = state != DongleState.Checking && state != DongleState.Reading) { Text("Try now") }
                TextButton({ dongle.choose(null); chosen = null }, Modifier.heightIn(48.dp)) { Text("Remove") }
            }
            return@Column
        }
        Text("With a Vgate vLinker MC+, yabrp reads the battery while the car is on. Unplug the dongle when you leave the car locked and charging.")
        if (!allowed) return@Column OutlinedButton({ ask.launch(Dongle.PERMISSIONS) }, Modifier.heightIn(48.dp)) { Text("Allow Bluetooth") }
        // Vgate's guide: vLinker MC-Android is the Classic side, vLinker MC-IOS the Low Energy side.
        Text("Pair it in Android's Bluetooth settings first: \"vLinker MC-Android\" or \"vLinker MC\", code 1234.")
        paired.forEach { device ->
            OutlinedButton({ dongle.choose(device); chosen = device.name; dongle.retry() }, Modifier.fillMaxWidth().heightIn(48.dp)) { Text(device.name) }
        }
        TextButton({ paired = dongle.paired() }, Modifier.heightIn(48.dp)) { Text(if (paired.isEmpty()) "No paired device. Look again" else "Look again") }
    }
}

/** Only in builds for tests: drives the plan without a car. */
@Composable
fun DemoButton(response: PlanResponse) {
    val driving = LocalContext.current.driving
    if (!driving.canDemo || response.plan.profile == null) return
    var open by remember { mutableStateOf(false) }
    TextButton({ open = true }, Modifier.fillMaxWidth().heightIn(48.dp)) { Text("Demo drive") }
    if (open) AlertDialog(
        { open = false }, title = { Text("Demo drive") }, confirmButton = { TextButton({ open = false }) { Text("Cancel") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Drives this plan at your desk. It does not touch the dongle or a car. It stops at each warning until you answer.")
                DemoKind.entries.forEach { kind ->
                    Text(kind.label, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(20, 100).forEach { times ->
                            OutlinedButton({ open = false; driving.demo(response, kind, times) }, Modifier.weight(1f).heightIn(48.dp)) { Text("$times x speed") }
                        }
                    }
                }
            }
        },
    )
}

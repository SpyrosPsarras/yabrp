package yabrp.android.drive

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import yabrp.android.CardBox
import yabrp.android.Heading
import yabrp.android.Item
import yabrp.android.ListBox
import yabrp.android.LocalColours
import yabrp.android.Message
import yabrp.android.Note
import yabrp.android.R
import yabrp.android.Sign
import yabrp.android.Type
import yabrp.android.WideButton
import yabrp.android.obd.Dongle
import yabrp.android.obd.DongleState
import yabrp.android.obd.PairedDongle
import yabrp.android.obd.StopReason

/** One word for what the dongle does. */
fun dongleWord(name: String?, state: DongleState) = when {
    name == null -> "None"
    state == DongleState.Reading -> "Reads the battery"
    state == DongleState.Checking -> "Asking the car"
    state is DongleState.Stopped -> if (state.reason == StopReason.UNREACHABLE) "Not in reach" else state.reason.short
    else -> "Not tried yet"
}

/** On the page of the car: the dongle and what it does. A tap opens its page. */
@Composable
fun DongleRow(open: () -> Unit) {
    val dongle = LocalContext.current.driving.dongle
    val name by dongle.name.collectAsState()
    val state by dongle.state.collectAsState()
    ListBox(listOf { Item(R.drawable.ic_plug_zap, "Dongle", value = dongleWord(name, state), second = name, tap = open) })
}

/** The dongle that the user chose, or the way to one. */
@Composable
fun DonglePage() {
    val name by LocalContext.current.driving.dongle.name.collectAsState()
    name?.let { Chosen(it) } ?: Choose()
}

@Composable
private fun Chosen(name: String) {
    val c = LocalColours.current
    val context = LocalContext.current
    val dongle = context.driving.dongle
    val state by dongle.state.collectAsState()
    val whileCharging by dongle.readWhileCharging.collectAsState()
    val sample by dongle.sample.collectAsState()
    var unpaired by remember { mutableStateOf(dongle.unpaired) }
    LifecycleResumeEffect(name) { unpaired = dongle.unpaired; onPauseOrDispose {} }
    // Without a drive this is where a charge shows: "72% · 38 kW", or its age.
    val charge = chargeLine(sample, nowS()).takeIf { state == DongleState.Reading }
    CardBox {
        Text(name, color = c.text, style = Type.strong)
        val now = state
        when {
            now.asksToReadCharge -> ReadCharge(dongle::readCharge)
            charge != null -> Row(Modifier.padding(vertical = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Sign(R.drawable.ic_battery_charging, c.charge, 28.dp)
                Text(charge, color = c.text, style = Type.title)
            }
            now is DongleState.Stopped -> Row(Modifier.padding(top = 4.dp, bottom = 6.dp)) { Note(dongleWord(name, now), now.reason.text) }
            else -> Text(dongleWord(name, now), Modifier.padding(top = 4.dp, bottom = 6.dp), c.muted, style = Type.small)
        }
        WideButton("Try now", enabled = now != DongleState.Checking && now != DongleState.Reading) { dongle.retry() }
    }
    if (unpaired) Message("Not paired any more\nAndroid has forgotten this dongle. yabrp still has it. Pair it again in Android's Bluetooth settings, code 1234.") { WideButton("Bluetooth settings", tap = context::openBluetooth) }
    CardBox {
        ReadWhileCharging()
        if (!whileCharging && !state.asksToReadCharge && charge == null) Note("Unplug while charging", UNPLUG)
    }
    // Asks first, because a dongle removed by accident looks as if yabrp had lost it.
    var asks by rememberSaveable(name) { mutableStateOf(false) }
    if (!asks) ListBox(listOf { Item(R.drawable.ic_trash_2, "Remove", end = null) { asks = true } })
    else CardBox {
        Text("Remove $name from yabrp?", Modifier.padding(bottom = 10.dp), c.text, style = Type.text)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WideButton("Keep", Modifier.weight(1f), main = true) { asks = false }
            WideButton("Remove", Modifier.weight(1f)) { dongle.choose(null) }
        }
    }
}

@Composable
private fun Choose() {
    val context = LocalContext.current
    val dongle = context.driving.dongle
    var refused by remember { mutableStateOf(false) }
    var allowed by remember { mutableStateOf(dongle.mayConnect) }
    var paired by remember { mutableStateOf(dongle.paired()) }
    var off by remember { mutableStateOf(dongle.bluetoothOff) }
    val look = { allowed = dongle.mayConnect; paired = dongle.paired(); off = dongle.bluetoothOff }
    // Back from Android's settings the list is new, without a button for it.
    LifecycleResumeEffect(Unit) { look(); onPauseOrDispose {} }
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { look(); refused = !allowed }
    Note("Reads the battery while you drive", "yabrp reads an e-Golf through a Vgate vLinker MC+ while the car is on. Without a dongle you type the battery, and everything else works.")
    if (!allowed) {
        if (refused) return Message("Without Bluetooth yabrp cannot read the dongle. Everything else works. To change it, open the settings of yabrp, then Permissions, Nearby devices.") { WideButton("Open settings", tap = context::openSettings) }
        Note("Android calls it \"Nearby devices\"", "yabrp uses this permission only for the dongle that you choose.")
        return WideButton("Allow Bluetooth", main = true) { ask.launch(Dongle.PERMISSIONS) }
    }
    if (off) return Message("Bluetooth is off") { WideButton("Bluetooth settings", tap = context::openBluetooth) }
    val (likely, others) = paired.partition { it.likely }
    val take = { device: PairedDongle -> dongle.choose(device); dongle.retry() }
    if (likely.isNotEmpty()) {
        Heading("Tap your dongle")
        ListBox(likely.map { device -> { Item(R.drawable.ic_plug_zap, device.name, end = null) { take(device) } } })
    } else PairFirst()
    if (others.isNotEmpty()) {
        var open by rememberSaveable { mutableStateOf(false) }
        ListBox(listOf<@Composable () -> Unit> { Item(null, "Other devices", value = "${others.size}", end = if (open) null else R.drawable.ic_chevron_right) { open = !open } } +
            if (open) others.map { device -> { Item(null, device.name, end = null) { take(device) } } } else emptyList())
    }
    if (likely.isNotEmpty()) ListBox(listOf { Item(null, "Pair another one", tap = context::openBluetooth) })
}

@Composable
private fun PairFirst() {
    val c = LocalColours.current
    val context = LocalContext.current
    @Composable
    fun step(n: Int, text: String) = Row(Modifier.padding(bottom = 10.dp), Arrangement.spacedBy(12.dp)) {
        Text("$n", color = c.accent, style = Type.large)
        Text(text, Modifier.weight(1f), c.text, style = Type.text)
    }
    CardBox {
        step(1, "Plug the dongle in and switch the car on.")
        // Vgate's guide: vLinker MC-Android is the Classic side, vLinker MC-IOS the Low Energy side.
        step(2, "Pair \"vLinker MC-Android\" or \"vLinker MC\", not the one with IOS.")
        Column(Modifier.padding(bottom = 12.dp)) {
            Text("Code", color = c.muted, style = Type.small)
            Text("1234", color = c.text, style = Type.title)
        }
        WideButton("Bluetooth settings", main = true, tap = context::openBluetooth)
    }
}

private fun Context.openBluetooth() = try {
    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
} catch (_: ActivityNotFoundException) {
    // A device without that page. The text says what to do.
}

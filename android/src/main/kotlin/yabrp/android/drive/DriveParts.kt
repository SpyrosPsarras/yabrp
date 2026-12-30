package yabrp.android.drive

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.delay
import yabrp.android.Badge
import yabrp.android.AppState
import yabrp.android.CarBattery
import yabrp.android.CardBox
import yabrp.android.Heading
import yabrp.android.Item
import yabrp.android.ListBox
import yabrp.android.LocalColours
import yabrp.android.LocalColumnRoom
import yabrp.android.Message
import yabrp.android.Model
import yabrp.android.Note
import yabrp.android.R
import yabrp.android.RoundButton
import yabrp.android.Segments
import yabrp.android.Sign
import yabrp.android.TopRow
import yabrp.android.Type
import yabrp.android.WideButton
import yabrp.android.duration
import yabrp.android.obd.Dongle
import yabrp.android.obd.DongleState
import yabrp.android.percent
import yabrp.shared.api.PlanResponse
import kotlin.math.roundToInt

private const val FRESH_MS = 120_000L

/** The age of a value, only when it is old: "5 min". */
private fun age(value: CarBattery, nowMs: Long) = (nowMs - value.atMs).takeIf { it > FRESH_MS }?.let { duration(it / 60_000.0) }

/** Where the number of the slider comes from: a sign, one word, and the whole sentence for a screen reader. */
fun batterySource(state: AppState, nowMs: Long): Triple<Int, String, String> {
    val car = state.carBattery
    val old = car?.let { age(it, nowMs) }
    return when {
        state.batteryTyped || car == null -> Triple(R.drawable.ic_sliders_horizontal, "You", "Battery set by you")
        car.live -> Triple(R.drawable.ic_car, listOfNotNull("Car", old).joinToString(" · "), "Battery read from the car" + old?.let { ", $it ago" }.orEmpty())
        else -> Triple(R.drawable.ic_route, listOfNotNull("Estimate", old).joinToString(" · "), "Battery worked out during the drive" + old?.let { ", $it ago" }.orEmpty())
    }
}

/** The value of the car, offered when the user typed another one. */
fun batteryOffer(state: AppState, nowMs: Long): Pair<String, String>? {
    val car = state.carBattery?.takeIf { state.batteryTyped && it.percent.roundToInt() != state.battery } ?: return null
    val old = age(car, nowMs)
    val from = if (car.live) "read from the car" else "worked out during the drive"
    return listOfNotNull(percent(car.percent), old).joinToString(" · ") to "Use ${percent(car.percent)}, $from" + old?.let { ", $it ago" }.orEmpty()
}

/** Under the battery slider: where the number comes from, and one chip with the value of the car when the user typed another one. */
@Composable
fun StartBattery(state: AppState, model: Model) {
    val c = LocalColours.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.carBattery) {
        while (true) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }
    val dongle = LocalContext.current.driving.dongle.chosen != null
    // Without a dongle or a drive there is nothing to explain: the number is what the user sets.
    if (state.carBattery == null && !dongle) return
    val (icon, word, said) = batterySource(state, now)
    Row(Modifier.fillMaxWidth().testTag("start battery"), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Row(Modifier.weight(1f).semantics(mergeDescendants = true) { contentDescription = said }, Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Sign(icon, c.muted, 16.dp)
            Text(word, color = c.muted, style = Type.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        batteryOffer(state, now)?.let { (text, use) ->
            Row(
                Modifier.heightIn(44.dp).clip(CircleShape).background(c.control).clickable(role = Role.Button, onClick = model::useCarBattery).semantics { contentDescription = use }.padding(horizontal = 12.dp),
                Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
            ) {
                Sign(R.drawable.ic_car, c.accent, 16.dp)
                Text(text, color = c.accent, style = Type.small, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** Chooses the dongle, on the page of the car. */
@Composable
fun DongleSettings() {
    val c = LocalColours.current
    val context = LocalContext.current
    val dongle = context.driving.dongle
    var refused by remember { mutableStateOf(false) }
    val state by dongle.state.collectAsState()
    val whileCharging by dongle.readWhileCharging.collectAsState()
    var allowed by remember { mutableStateOf(dongle.mayConnect) }
    var chosen by remember { mutableStateOf(dongle.chosen) }
    var paired by remember { mutableStateOf(dongle.paired()) }
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        allowed = dongle.mayConnect
        refused = !allowed
        paired = dongle.paired()
    }
    Heading("Dongle in the car")
    val name = chosen
    if (name != null) return CardBox {
        Text(name, color = c.text, style = Type.strong)
        val sample by dongle.sample.collectAsState()
        // Without a drive this is where a charge shows: "72% · 38 kW", or its age.
        val charge = chargeLine(sample, nowS()).takeIf { state == DongleState.Reading }
        val text = when (val now = state) {
            DongleState.Checking -> "Asking the car"
            DongleState.Reading -> "Reads the battery"
            is DongleState.Stopped -> now.reason.short
            DongleState.Idle -> "Not tried yet"
        }
        when {
            state.asksToReadCharge -> ReadCharge(dongle::readCharge)
            charge != null -> Row(Modifier.padding(vertical = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Sign(R.drawable.ic_battery_charging, c.charge, 28.dp)
                Text(charge, color = c.text, style = Type.title)
            }
            state is DongleState.Stopped -> Row(Modifier.padding(top = 4.dp, bottom = 6.dp)) { Note(text, (state as DongleState.Stopped).reason.text) }
            else -> Text(text, Modifier.padding(top = 4.dp, bottom = 6.dp), c.muted, style = Type.small)
        }
        ReadWhileCharging()
        if (!whileCharging && !state.asksToReadCharge && charge == null) Note("Unplug while charging", UNPLUG)
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WideButton("Try now", Modifier.weight(1f), enabled = state != DongleState.Checking && state != DongleState.Reading) { dongle.retry() }
            WideButton("Remove", Modifier.weight(1f)) { dongle.choose(null); chosen = null }
        }
    }
    CardBox {
        Text("A Vgate vLinker MC+ reads the battery while the car is on.", Modifier.padding(bottom = 6.dp), c.text, style = Type.text)
        if (!whileCharging) Note("Unplug while charging", UNPLUG)
        // Vgate's guide: vLinker MC-Android is the Classic side, vLinker MC-IOS the Low Energy side.
        if (allowed) Note("Pair it in Android's Bluetooth settings first: \"vLinker MC-Android\" or \"vLinker MC\", code 1234.")
    }
    if (!allowed) {
        if (refused) Message("Without Bluetooth yabrp cannot read the dongle. Everything else works. To change it, open the settings of yabrp, then Permissions, Nearby devices.") { WideButton("Open settings", tap = context::openSettings) }
        else Note("Android calls the permission \"Nearby devices\". yabrp uses it only for the dongle that you choose.")
        return WideButton("Allow Bluetooth") { ask.launch(Dongle.PERMISSIONS) }
    }
    if (paired.isNotEmpty()) ListBox(paired.map { device -> { Item(null, device.name, end = null) { dongle.choose(device); chosen = device.name; dongle.retry() } } })
    WideButton(if (paired.isEmpty()) "No paired device. Look again" else "Look again") { paired = dongle.paired() }
}

/** Where the drive goes. */
fun driveGoal(live: DriveState) = live.plan?.plan?.stops?.lastOrNull()?.name?.substringBefore(',').orEmpty()

/** The plan page shows the trip of the running drive, and not another one. */
fun DriveState.follows(state: AppState) = running && plan?.id == state.plan?.id

/** At the top of every page but the drive itself. A tap goes back to it. */
@Composable
fun DriveStrip(live: DriveState, back: () -> Unit) {
    val c = LocalColours.current
    val driving = LocalContext.current.driving
    Row(
        Modifier.fillMaxWidth().background(c.accent).clickable(role = Role.Button, onClickLabel = "Back to the drive", onClick = back).windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 6.dp),
        Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
    ) {
        Sign(R.drawable.ic_navigate, c.onAccent)
        Text(if (live.demo) "Demo drive to ${driveGoal(live)}" else "Driving to ${driveGoal(live)}", Modifier.weight(1f), c.onAccent, style = Type.strong, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text("End", Modifier.clip(CircleShape).background(c.onAccent).clickable(role = Role.Button) { driving.end() }.heightIn(44.dp).wrapContentHeight().padding(horizontal = 18.dp), c.accent, style = Type.strong)
    }
}

/** "Demo 20x": the pace now, which is less while yabrp waits for an answer. In the narrow column only "20x", or the destination has no room. */
@Composable
fun DemoBadge() = LocalContext.current.driving.demoPace.collectAsState().value.let { Badge(if (it == 0) "Demo" else if (LocalColumnRoom.current != null) "${it}x" else "Demo ${it}x") }

/** Stops the demo and lets it go on. */
@Composable
fun DemoPause(modifier: Modifier = Modifier) {
    val driving = LocalContext.current.driving
    val paused by driving.paused.collectAsState()
    WideButton(if (paused) "Go on" else "Pause the demo", modifier) { driving.paused.value = !paused }
}

/** How bad a low battery is, and the last charger in reach. */
@Composable
fun UrgencyLine(live: DriveState) {
    val urgency = live.urgency ?: return
    val c = LocalColours.current
    Text(urgency.text, color = if (urgency.level > 0) c.bad else c.text, style = if (urgency.level > 1) Type.large else Type.strong)
}

/** Two rows that nobody may mix up: "+25% use" is about the battery, and "20x" is how fast the demo runs. */
@Composable
fun DemoChoice(kind: DemoKind, times: Int, use: (DemoKind) -> Unit, pace: (Int) -> Unit) {
    @Composable
    fun Head(icon: Int, text: String) = Row(Modifier.padding(top = 4.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Sign(icon, LocalColours.current.muted)
        Text(text, color = LocalColours.current.text, style = Type.strong)
    }
    Head(R.drawable.ic_battery_medium, "Battery")
    Segments("Battery", DemoKind.entries.map { it to it.label }, kind, use)
    Head(R.drawable.ic_gauge, "Pace")
    Segments("Pace", listOf(1 to "1x", 5 to "5x", 20 to "20x", 100 to "100x"), times, pace)
}

/** Only in builds for tests: drives the plan without a car. */
@Composable
fun DemoButton(response: PlanResponse, modifier: Modifier, started: () -> Unit = {}) {
    val driving = LocalContext.current.driving
    if (!driving.canDemo || response.plan.profile == null) return
    var open by rememberSaveable { mutableStateOf(false) }
    WideButton("Demo", modifier) { open = true }
    if (!open) return
    var kind by rememberSaveable { mutableStateOf(DemoKind.NORMAL) }
    var times by rememberSaveable { mutableIntStateOf(20) }
    Dialog({ open = false }) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(LocalColours.current.panel).verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp),
        ) {
            TopRow("Demo drive", null, { RoundButton(R.drawable.ic_close, "Close") { open = false } })
            Note("At your desk, without a car", "Drives this plan without the dongle or a car. At a warning and while yabrp plans it drives on, at 5x at most, so that the answer comes in time. Only Pause stops it.")
            DemoChoice(kind, times, { kind = it }) { times = it }
            WideButton("Start demo", main = true) { open = false; driving.demo(response, kind, times); started() }
        }
    }
}

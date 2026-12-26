package yabrp.android

import android.Manifest
import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import android.graphics.Color.TRANSPARENT as Transparent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import yabrp.shared.api.PlanResponse
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStop
import kotlin.math.roundToInt

private val LIGHT = lightColorScheme(
    primary = Color(0xFF00695C), onPrimary = Color.White, primaryContainer = Color(0xFFB2DFDB), onPrimaryContainer = Color(0xFF00201B),
    secondaryContainer = Color(0xFFD5E8E3), onSecondaryContainer = Color(0xFF0E1F1B), background = Color(0xFFF8FAF9), surface = Color(0xFFF8FAF9),
    surfaceVariant = Color(0xFFDFE5E2), onSurfaceVariant = Color(0xFF434B48), surfaceContainerHighest = Color(0xFFE7ECEA),
)
private val DARK = darkColorScheme(
    primary = Color(0xFF80CBC4), onPrimary = Color(0xFF003731), primaryContainer = Color(0xFF005048), onPrimaryContainer = Color(0xFFB2DFDB),
    secondaryContainer = Color(0xFF2B403B), onSecondaryContainer = Color(0xFFD5E8E3), background = Color(0xFF101413), surface = Color(0xFF101413),
    surfaceVariant = Color(0xFF38403D), onSurfaceVariant = Color(0xFFBFC9C5), surfaceContainerHighest = Color(0xFF2A302E),
)

@Composable
fun YabrpApp(model: Model) {
    val state by model.state.collectAsState()
    val drive by Guidance.state.collectAsState()
    val dark = when (state.look) { Look.DARK -> true; Look.LIGHT -> false; Look.DEVICE -> isSystemInDarkTheme() }
    val activity = LocalContext.current as ComponentActivity
    // The icons of the status bar must stand out from the app, not from the device setting.
    LaunchedEffect(dark) { SystemBarStyle.auto(Transparent, Transparent) { dark }.let { activity.enableEdgeToEdge(it, it) } }
    CompositionLocalProvider(LocalDark provides dark) { MaterialTheme(if (dark) DARK else LIGHT) {
        BackHandler(state.screen != Screen.FORM && (state.connected || state.screen != Screen.SETUP)) { model.back() }
        // Guidance can start or end in the car too.
        LaunchedEffect(drive.running) {
            if (drive.running) model.openNavigation() else if (state.screen == Screen.NAVIGATION) model.back()
        }
        Surface(Modifier.fillMaxSize()) {
            when (state.screen) {
                Screen.SETUP -> SetupScreen(state, model)
                Screen.CAR -> VehicleScreen(state, model)
                Screen.FORM -> FormScreen(state, model)
                Screen.SEARCH -> SearchScreen(state, model)
                Screen.PLAN -> PlanResultScreen(state, drive, model)
                Screen.NAVIGATION -> DriveView(state, drive, model)
            }
        }
        state.busy?.let { Waiting(it, state.waitHint, model::cancel) }
    } }
}

@Composable
private fun Waiting(text: String, hint: String?, cancel: () -> Unit) = Dialog(cancel) {
    Card {
        Column(Modifier.padding(24.dp), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text(text, style = MaterialTheme.typography.titleMedium)
            hint?.let { Text(it, textAlign = TextAlign.Center) }
            TextButton(cancel) { Text("Cancel") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Page(title: String, back: (() -> Unit)?, actions: @Composable () -> Unit = {}, bottom: @Composable () -> Unit = {}, content: @Composable (PaddingValues) -> Unit) =
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { if (back != null) IconButton(back) { Icon(painterResource(R.drawable.ic_back), "Back") } },
                actions = { actions() },
            )
        },
        bottomBar = bottom,
        content = content,
    )

/** A page that scrolls as a whole. */
@Composable
private fun ScrollPage(title: String, back: (() -> Unit)?, actions: @Composable () -> Unit = {}, bottom: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) =
    Page(title, back, actions, bottom) { padding ->
        Column(
            Modifier.padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp).fillMaxWidth(),
            Arrangement.spacedBy(12.dp),
            content = content,
        )
    }

@Composable
private fun Note(text: String, error: Boolean = false, title: String? = null, action: @Composable () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(if (error) colors.errorContainer else colors.secondaryContainer, if (error) colors.onErrorContainer else colors.onSecondaryContainer),
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(Modifier.padding(16.dp, 12.dp)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            Text(text)
            action()
        }
    }
}

@Composable
private fun Messages(state: AppState) {
    state.error?.let { Note(it, error = true) }
    state.notice?.let { Note(it) }
}

@Composable
private fun SetupScreen(state: AppState, model: Model) {
    var server by rememberSaveable { mutableStateOf(state.server) }
    var token by rememberSaveable { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val connect = {
        focus.clearFocus()
        model.connect(server, token)
    }
    ScrollPage(if (state.connected) "Settings" else "Welcome to yabrp", if (state.connected) ({ model.back() }) else null) {
        Text("yabrp plans trips on your own yabrp server. Type its address and token.")
        Messages(state)
        OutlinedTextField(
            server, { server = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Server address") },
            placeholder = { Text("192.168.1.10:8080") }, supportingText = { Text("Outside your home network it must start with https://") },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            token, { token = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Token") },
            supportingText = { Text("The YABRP_TOKEN of your server. Leave it empty if the server has none.") },
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = { TextButton({ visible = !visible }) { Text(if (visible) "Hide" else "Show") } },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions { connect() },
        )
        Button(connect, Modifier.fillMaxWidth().heightIn(56.dp), enabled = server.isNotBlank()) { Text("Connect") }
        Text("Look", style = MaterialTheme.typography.titleMedium)
        Look.entries.forEach { look ->
            Row(
                Modifier.fillMaxWidth().selectable(look == state.look, role = Role.RadioButton) { model.setLook(look) }.heightIn(48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(look == state.look, null)
                Text(look.label, Modifier.padding(start = 12.dp))
            }
        }
    }
}

@Composable
private fun VehicleScreen(state: AppState, model: Model) = ScrollPage("Choose your car", { model.back() }) {
    Messages(state)
    state.status?.let { status -> warnings(status).forEach { Note(it) } }
    if (state.vehicles.isEmpty() && state.busy == null) {
        Text("There is no car to choose from. Check the connection to your server.")
        OutlinedButton(model::openCars) { Text("Try again") }
    }
    state.vehicles.forEach { vehicle ->
        OutlinedCard({ model.chooseCar(vehicle) }, Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(vehicle.name, style = MaterialTheme.typography.titleMedium)
                if (vehicle == state.vehicle) Text("Your car now", color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun FormScreen(state: AppState, model: Model) {
    val app = LocalContext.current.applicationContext as App
    // The model says what is wrong when the user refuses.
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { model.plan() }
    ScrollPage(
        "Plan a trip", null,
        actions = { TextButton(model::openSetup) { Text("Settings") } },
        bottom = {
            Surface(shadowElevation = 8.dp) {
                Button(
                    { if (HERE in state.stops && !app.mayLocate) ask.launch(App.LOCATION) else model.plan() },
                    Modifier.fillMaxWidth().padding(16.dp, 12.dp).navigationBarsPadding().heightIn(56.dp),
                    enabled = state.canPlan,
                ) { Text(if (null in state.stops) "Choose where to go" else "Plan trip") }
            }
        },
    ) {
        Messages(state)
        if (state.error != null && state.status == null) OutlinedButton(model::refresh) { Text("Check the server again") }
        OutlinedCard(Modifier.fillMaxWidth()) {
            state.stops.forEachIndexed { i, place ->
                val role = when (i) { 0 -> "From"; state.stops.lastIndex -> "To"; else -> "Stop $i" }
                Row(Modifier.fillMaxWidth().clickable { model.openSearch(i) }.heightIn(64.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(role, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            place?.label ?: "Choose a place", style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            color = if (place == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    if (i in 1 until state.stops.lastIndex) IconButton({ model.removeStop(i) }) { Icon(painterResource(R.drawable.ic_close), "Remove $role") }
                }
                HorizontalDivider()
            }
            TextButton(model::addStop, Modifier.heightIn(48.dp)) {
                Icon(painterResource(R.drawable.ic_add), null)
                Text("Add a stop on the way")
            }
        }
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp, 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Battery at the start", Modifier.weight(1f))
                    Text("${state.battery}%", style = MaterialTheme.typography.headlineSmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ model.setBattery(state.battery - 1) }) { Icon(painterResource(R.drawable.ic_remove), "One percent less") }
                    Slider(
                        state.battery.toFloat(), { model.setBattery(it.roundToInt()) },
                        Modifier.weight(1f).semantics { contentDescription = "Battery at the start" }, valueRange = 0f..100f,
                    )
                    IconButton({ model.setBattery(state.battery + 1) }) { Icon(painterResource(R.drawable.ic_add), "One percent more") }
                }
            }
        }
        OutlinedCard(model::openCars, Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp, 12.dp)) {
                Text("Car", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(state.vehicle?.name ?: "Choose your car", style = MaterialTheme.typography.titleMedium)
            }
        }
        state.plan?.let { OutlinedButton(model::openPlan, Modifier.fillMaxWidth().heightIn(48.dp)) { Text("Open the last plan", maxLines = 1) } }
        state.status?.let { status -> warnings(status).forEach { Note(it) } }
    }
}

@Composable
private fun SearchScreen(state: AppState, model: Model) {
    var text by rememberSaveable { mutableStateOf(state.searchText) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalFocusManager.current
    val search = {
        keyboard.clearFocus()
        model.search(text)
    }
    LaunchedEffect(Unit) { if (state.results == null) focus.requestFocus() }
    val title = when (state.searchFor) { 0 -> "Where do you start?"; state.stops.lastIndex -> "Where to?"; else -> "Stop on the way" }
    ScrollPage(title, { model.back() }) {
        OutlinedTextField(
            text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true, label = { Text("City, address or place") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions { search() },
            trailingIcon = { TextButton(search, enabled = text.isNotBlank()) { Text("Search") } },
        )
        Messages(state)
        val results = state.results
        if (results == null) {
            OutlinedButton(model::useHere, Modifier.fillMaxWidth().heightIn(56.dp)) {
                Icon(painterResource(R.drawable.ic_my_location), null)
                Spacer(Modifier.width(8.dp))
                Text("Use my current position")
            }
            Text(
                "You can also find the place in Google Maps, tap Share there and choose yabrp.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (results.isEmpty()) {
            Text("Nothing found for \"${state.searchText}\". Check the spelling, or add the city or country.")
        } else {
            OutlinedCard(Modifier.fillMaxWidth()) {
                results.forEachIndexed { i, result ->
                    if (i > 0) HorizontalDivider()
                    Box(Modifier.fillMaxWidth().clickable { model.pick(result) }.heightIn(56.dp).padding(16.dp, 12.dp), Alignment.CenterStart) { Text(result.label) }
                }
            }
        }
    }
}

@Composable
private fun PlanResultScreen(state: AppState, drive: Drive, model: Model) {
    val response = state.plan ?: return
    val plan = response.plan
    val wide = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE && plan.stops.isNotEmpty()
    val navigate = @Composable { NavigateBar(state, response, drive, model) }
    Page(title(plan) ?: "${state.stops.first()?.label} to ${state.stops.last()?.label}", { model.back() }, bottom = { if (!wide) navigate() }) { padding ->
        val map: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier) {
                RouteMap(plan, state.mapKey, Modifier.weight(1f).fillMaxWidth())
                mapNote(state.mapKey)?.let {
                    Text(it, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(16.dp, 6.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        when {
            plan.stops.isEmpty() -> PlanDetails(state, response, drive, model, Modifier.padding(padding))
            // The stops get the whole height, because it is scarce here.
            wide -> Row(Modifier.padding(padding)) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    map(Modifier.weight(1f))
                    navigate()
                }
                PlanDetails(state, response, drive, model, Modifier.weight(1f))
            }
            else -> Column(Modifier.padding(padding)) {
                map(Modifier.weight(0.34f))
                PlanDetails(state, response, drive, model, Modifier.weight(0.66f))
            }
        }
    }
}

@Composable
private fun PlanDetails(state: AppState, response: PlanResponse, drive: Drive, model: Model, modifier: Modifier) {
    val plan = response.plan
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { Messages(state) } }
        drive.message?.takeIf { !drive.running }?.let { item { Note(it, error = true) { TextButton(Guidance::clearMessage) { Text("OK") } } } }
        problem(plan)?.let { (title, reason) ->
            item { Note(reason, error = true, title = title) { TextButton({ model.back() }) { Text("Change the trip") } } }
        }
        plan.totals?.let { totals ->
            item {
                val charges = plan.stops.count { it.chargeMinutes > 0 }
                Text("${duration(totals.totalMinutes)}, ${kilometres(totals.distanceM)}", style = MaterialTheme.typography.headlineSmall)
                Text(if (charges == 0) "No charge stop needed" else "$charges charge ${if (charges == 1) "stop" else "stops"}, ${duration(totals.chargeMinutes)} charging")
                val start = plan.stops.first().departurePercent
                val end = plan.stops.last().arrivalPercent
                if (start != null && end != null) Text("Start with ${percent(start)}, arrive with ${percent(end.coerceAtLeast(0.0))}")
                if (plan.estimated) Text("The roads to the chargers are estimated.")
            }
        }
        if (plan.stops.isNotEmpty()) item { StopList(plan.stops) }
        if (plan.alternatives.isNotEmpty()) item { Alternatives(plan, model) }
        item { Credits(response) }
    }
}

@Composable
private fun StopList(stops: List<PlanStop>) = OutlinedCard(Modifier.fillMaxWidth()) {
    stopLines(stops).zip(stops).forEachIndexed { i, (line, stop) ->
        val red = MaterialTheme.colorScheme.error
        if (i > 0) HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp)) {
            Box(Modifier.size(28.dp).background(Color(markerColor(stop)), CircleShape), Alignment.Center) { Text(line.marker, color = Color.White, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(line.name, style = MaterialTheme.typography.titleMedium)
                line.drive?.let { Text("Drive $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Text(line.battery, color = if (line.failed) red else Color.Unspecified, fontWeight = FontWeight.Medium)
                if (line.failed) Text("The battery does not last for this drive.", color = red)
                line.charger?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

@Composable
private fun Alternatives(plan: Plan, model: Model) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text("Other ways to charge", style = MaterialTheme.typography.titleMedium)
    Text("The times are estimates. Tap one to check it and use it.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    plan.alternatives.forEachIndexed { i, other ->
        val chargers = other.stops.filter { it.charger != null }
        OutlinedCard({ model.useAlternative(i) }, Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp, 12.dp)) {
                Text("${duration(other.totals.totalMinutes)}, ${chargers.size} charge ${if (chargers.size == 1) "stop" else "stops"}", style = MaterialTheme.typography.titleMedium)
                Text(chargers.joinToString { it.name })
            }
        }
    }
}

@Composable
private fun Credits(response: PlanResponse) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    val plan = response.plan
    val lines = buildList {
        if (plan.stops.isNotEmpty() && !plan.weatherIncluded) add("Weather not included")
        addAll(plan.sources)
        add("Plan ${response.id}")
    }
    lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
private fun NavigateBar(state: AppState, response: PlanResponse, drive: Drive, model: Model) {
    if (problem(response.plan) != null) return
    val activity = LocalContext.current as Activity
    val app = activity.applicationContext as App
    val start = { Guidance.start(app, response, activity) }
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { start() }
    val blocked = navigateBlocked(state.mapKey, response.plan)
    val here = drive.running && drive.planId == response.id
    Surface(shadowElevation = 8.dp) {
        Column(Modifier.fillMaxWidth().padding(16.dp, 12.dp).navigationBarsPadding(), Arrangement.spacedBy(6.dp)) {
            Button(
                {
                    val wanted = App.LOCATION + if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
                    if (here) model.openNavigation() else ask.launch(wanted)
                },
                Modifier.fillMaxWidth().heightIn(56.dp), enabled = blocked == null,
            ) {
                Icon(painterResource(R.drawable.ic_navigate), null)
                Spacer(Modifier.width(8.dp))
                Text(if (here) "Back to navigation" else "Navigate")
            }
            blocked?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

/** Google's guidance with yabrp's battery panel under it. Big buttons only, because the car moves (design 5.7). */
@Composable
private fun DriveView(state: AppState, drive: Drive, model: Model) = Column(Modifier.fillMaxSize()) {
    if (state.mapKey == MapKey.READY) NavigationMap(state.plan?.plan, Modifier.weight(1f).fillMaxWidth()) else Spacer(Modifier.weight(1f))
    val (battery, next) = drive.lines
    Surface(shadowElevation = 8.dp) {
        Column(Modifier.fillMaxWidth().padding(16.dp).navigationBarsPadding(), Arrangement.spacedBy(8.dp)) {
            drive.message?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            Text(battery, style = MaterialTheme.typography.headlineSmall)
            if (next.isNotEmpty()) Text(next, style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton({ model.back() }, Modifier.weight(1f).heightIn(56.dp)) { Text("Stops") }
                if (drive.arrived) Button(Guidance::next, Modifier.weight(1f).heightIn(56.dp)) { Text("Continue") }
                OutlinedButton(Guidance::stop, Modifier.weight(1f).heightIn(56.dp)) { Text("End") }
            }
        }
    }
}

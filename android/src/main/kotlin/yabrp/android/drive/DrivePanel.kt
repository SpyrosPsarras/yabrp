package yabrp.android.drive

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import yabrp.android.Drive
import yabrp.android.Guidance
import yabrp.android.LocalDark
import yabrp.android.MapKey
import yabrp.android.NavigationMap
import yabrp.android.RouteSketch
import yabrp.android.obd.DongleState
import yabrp.shared.api.NoticeKind

/** What the buttons of the panel do. */
class DriveActions(
    val replan: () -> Unit,
    val ignore: () -> Unit,
    val clear: () -> Unit,
    val retry: () -> Unit,
    val goOn: () -> Unit,
    val stops: () -> Unit,
    val end: () -> Unit,
)

@Composable
fun DrivingScreen(key: MapKey, guidance: Drive, stops: () -> Unit) {
    val driving = LocalContext.current.driving
    val state by driving.live.state.collectAsState()
    val dongle by driving.dongle.state.collectAsState()
    if (!state.running) return
    val actions = DriveActions(driving.live::replan, driving.live::ignore, driving.live::clearMessage, { driving.dongle.retry() }, driving::goOn, stops, driving::end)
    // Without a chosen dongle there is nothing to retry.
    val reader = dongle.takeIf { driving.dongle.chosen != null && !state.demo }
    val map = @Composable { modifier: Modifier ->
        if (key == MapKey.READY && guidance.running) NavigationMap(state.plan?.plan, modifier) else DriveSketch(state, modifier)
    }
    if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) {
        Row(Modifier.fillMaxSize()) {
            map(Modifier.weight(1f).fillMaxHeight())
            DrivePanel(state, guidance, reader, actions, Modifier.weight(1f).fillMaxHeight().statusBarsPadding())
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            map(Modifier.weight(1f).fillMaxWidth().statusBarsPadding())
            DrivePanel(state, guidance, reader, actions, Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.7f).dp))
        }
    }
}

/** The road, the stops and the car, while there is no Google map. */
@Composable
private fun DriveSketch(state: DriveState, modifier: Modifier) {
    val night = LocalDark.current
    AndroidView(::RouteSketch, modifier) {
        it.dark = night
        if (it.tag !== state.plan) {
            it.tag = state.plan
            it.show(state.plan?.plan)
        }
        it.car = state.position?.let { here -> here.lat to here.lon }
    }
}

/** Battery, next stop and warnings. Big text and big buttons only, because the car moves (design 5.7). */
@Composable
fun DrivePanel(state: DriveState, guidance: Drive, dongle: DongleState?, actions: DriveActions, modifier: Modifier = Modifier) = Surface(modifier, shadowElevation = 8.dp) {
    val facts = facts(state)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp).navigationBarsPadding(), Arrangement.spacedBy(10.dp)) {
        val message = state.message
        if (message != null) Banner(message, error = false) {
            Wide(if (state.replanning) "Planning" else "Replan", !state.replanning, main = false, actions.replan)
            Wide("OK", true, main = true, actions.clear)
        } else state.notice?.let { notice ->
            val good = notice.kind == NoticeKind.SURPLUS
            Banner(notice.text, error = !good) {
                Wide(if (state.replanning) "Planning" else "Replan", !state.replanning, main = true, actions.replan)
                Wide(if (good) "OK" else "Ignore", true, main = false, actions.ignore)
            }
        }
        guidance.message?.let { Text(it) }

        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            Text(facts.battery, style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.SemiBold)
            Column(Modifier.weight(1f)) {
                Text("Battery")
                Text(facts.source, color = muted)
            }
            if (state.demo) Text("Demo", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        }
        if (state.noGps) Text("No GPS signal. The numbers wait for the next position.")
        // While the car charges, silence is normal.
        if (dongle is DongleState.Stopped && !state.atCharger) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(dongle.reason.text, Modifier.weight(1f), muted, style = MaterialTheme.typography.bodyMedium)
                TextButton(actions.retry, Modifier.heightIn(48.dp)) { Text("Retry") }
            }
        }
        if (dongle == DongleState.Checking) Text("Asking the car for the battery", color = muted)
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
            Text(facts.next, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            Text(facts.distance, style = MaterialTheme.typography.titleLarge)
        }
        if (facts.arrival != "") {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(facts.arrival, Modifier.alignByBaseline(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(facts.planned, Modifier.alignByBaseline(), muted, style = MaterialTheme.typography.titleMedium)
            }
        }
        state.reason?.takeIf { !facts.atCharger }?.let { Text(it.replaceFirstChar(Char::uppercase)) }
        facts.then?.let { Text(it, color = muted) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Wide("Stops", true, main = false, actions.stops)
            when {
                facts.atCharger || guidance.arrived -> Wide("Continue", true, main = true, actions.goOn)
                state.notice == null && message == null -> Wide(if (state.replanning) "Planning" else "Replan", !state.replanning, main = false, actions.replan)
            }
            Wide("End", true, main = false, actions.end)
        }
    }
}

@Composable
private fun RowScope.Wide(text: String, enabled: Boolean, main: Boolean, action: () -> Unit) {
    val modifier = Modifier.weight(1f).heightIn(56.dp)
    if (main) Button(action, modifier, enabled) { Text(text) } else OutlinedButton(action, modifier, enabled, colors = ButtonDefaults.outlinedButtonColors(contentColor = LocalContentColor.current)) { Text(text) }
}

@Composable
private fun Banner(text: String, error: Boolean, buttons: @Composable RowScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Card(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive },
        colors = CardDefaults.cardColors(if (error) colors.errorContainer else colors.secondaryContainer, if (error) colors.onErrorContainer else colors.onSecondaryContainer),
    ) {
        Column(Modifier.padding(14.dp), Arrangement.spacedBy(10.dp)) {
            Text(text, style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), content = buttons)
        }
    }
}

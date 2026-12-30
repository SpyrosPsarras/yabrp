package yabrp.android.drive

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import yabrp.android.App
import yabrp.android.Info
import yabrp.android.LocalColours
import yabrp.android.Model
import yabrp.android.model
import yabrp.android.Type
import yabrp.android.WideButton

private fun Context.has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** Android 12 and later let the user give only an approximate position, which is up to 3 km off. That is too far to follow a road. */
val Context.mayFollow get() = model.state.value.location == true && has(Manifest.permission.ACCESS_FINE_LOCATION)

/** What yabrp does with the location. The user agrees before the first use (design 10.3). */
const val LOCATION_CONSENT = "yabrp reads your location only to start a plan where you are and to follow a drive. " +
    "Your location and the battery values of the car go only to your own server. It keeps your last 200 plans, and forgets a drive when it restarts. " +
    "While Google guides you, Google gets your position too.\n\nWithout it you can still plan: search for the start. You can change this in the settings."

/** The question in one line. [LOCATION_CONSENT] is behind the info tap. */
const val LOCATION_ASK = "For plans from where you are, and drives. Only to your server."

/** Asks once, also after an update from a version without this question. */
@Composable
fun LocationQuestion(model: Model) = Reason("Your location", LOCATION_ASK, "Allow", { model.setLocation(true) }, "No", { model.setLocation(false) }, LOCATION_CONSENT)

/** A drive that Android ended more than 2 hours ago. */
@Composable
fun KeptQuestion(to: String, answer: (Boolean) -> Unit) = Reason("Your drive", "Go on with the drive to $to?", "Yes", { answer(true) }, "No", { answer(false) })

private const val ASKED = "asked for notifications"
private val Context.asked get() = getSharedPreferences("drive", Context.MODE_PRIVATE)

/** The question about notifications comes once. Without them a drive works, only the warnings outside yabrp are missing. */
private val Context.wantsNotifications
    get() = Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS) && !asked.getBoolean(ASKED, false)

private enum class Ask { NOTHING, LOCATION, REFUSED, NOTIFICATIONS }

/** Asks for what a drive needs, one thing after the other and each with its reason, and then calls [begin]. Call the result on a tap. */
@Composable
fun askThenDrive(begin: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var ask by rememberSaveable { mutableStateOf(Ask.NOTHING) }
    fun next() {
        ask = if (context.wantsNotifications) Ask.NOTIFICATIONS else Ask.NOTHING
        if (ask == Ask.NOTHING) begin()
    }
    val location = rememberLauncherForActivityResult(RequestMultiplePermissions()) { if (context.mayFollow) next() else ask = Ask.REFUSED }
    val notifications = rememberLauncherForActivityResult(RequestMultiplePermissions()) { begin() }
    when (ask) {
        Ask.NOTHING -> Unit
        Ask.LOCATION -> if (context.model.state.collectAsState().value.location != true) Reason(
            "Your location", LOCATION_ASK,
            "Allow", { ask = Ask.NOTHING; context.model.setLocation(true); location.launch(App.LOCATION) }, "No", { ask = Ask.NOTHING; context.model.setLocation(false) }, LOCATION_CONSENT,
        ) else Reason(
            "Your location", "Next, choose Precise.",
            "Continue", { ask = Ask.NOTHING; location.launch(App.LOCATION) }, "Not now", { ask = Ask.NOTHING },
            "yabrp follows the car along the road of your plan, to compare the battery with it. It does that only while a drive runs.",
        )
        Ask.REFUSED -> Reason(
            "No drive without the precise location", "Switch on Precise in the settings of yabrp.",
            "Open settings", { ask = Ask.NOTHING; context.openSettings() }, "Not now", { ask = Ask.NOTHING },
            "Without it yabrp does not know where on the road you are. You can still make plans. In the settings of yabrp open Permissions, Location, and switch on precise location.",
        )
        Ask.NOTIFICATIONS -> {
            val done = { ask = Ask.NOTHING; context.asked.edit { putBoolean(ASKED, true) } }
            Reason(
                "Warnings while another app is open", "Battery and warnings only.",
                "Continue", { done(); notifications.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }, "Without warnings", { done(); begin() },
                "During a drive yabrp shows your battery in a notification, and warns you when the next charger gets too far. Nothing else.",
            )
        }
    }
    return { if (context.mayFollow) next() else ask = Ask.LOCATION }
}

/** Sets the answer about the location. No ends a drive, so then it asks once. */
@Composable
fun askLocation(model: Model): (Boolean) -> Unit {
    var ends by rememberSaveable { mutableStateOf(false) }
    val live by LocalContext.current.driving.live.state.collectAsState()
    if (ends) Reason("Ends the drive", "No drive without your location.", "End the drive", { ends = false; model.setLocation(false) }, "Go on", { ends = false })
    return { allowed -> if (!allowed && live.running && !live.demo) ends = true else model.setLocation(allowed) }
}

/** Asks for the position as the start of a plan, with the reason. [then] runs in any case, and says what is wrong without a position. */
@Composable
fun askThenPlan(then: () -> Unit): () -> Unit {
    var open by rememberSaveable { mutableStateOf(false) }
    val location = rememberLauncherForActivityResult(RequestMultiplePermissions()) { then() }
    val model = LocalContext.current.model
    if (open && model.state.collectAsState().value.location != true) Reason(
        "Your location", LOCATION_ASK,
        "Allow", { open = false; model.setLocation(true); location.launch(App.LOCATION) }, "No", { open = false; model.setLocation(false); then() }, LOCATION_CONSENT,
    ) else if (open) Reason(
        "Your location", "Your trip starts where you are.",
        "Continue", { open = false; location.launch(App.LOCATION) }, "Not now", { open = false },
        "yabrp reads your position once. You can also search for the start.",
    )
    return { open = true }
}

fun Context.openSettings() = try {
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
} catch (_: ActivityNotFoundException) {
    // A device without that page. The text says where to look.
}

@Composable
private fun Reason(title: String, text: String, yes: String, onYes: () -> Unit, no: String, onNo: () -> Unit, info: String? = null) = Dialog(onNo) {
    val c = LocalColours.current
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(c.panel).verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), c.text, style = Type.title)
            info?.let { Info(it) }
        }
        Text(text, color = c.text, style = Type.text)
        WideButton(yes, main = true, tap = onYes)
        WideButton(no, tap = onNo)
    }
}

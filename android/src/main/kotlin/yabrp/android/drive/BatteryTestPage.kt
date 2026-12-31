package yabrp.android.drive

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import yabrp.android.CardBox
import yabrp.android.Heading
import yabrp.android.LocalColours
import yabrp.android.Message
import yabrp.android.Note
import yabrp.android.Type
import yabrp.android.WideButton

/** A page of the settings in test builds: the true battery use of docs/measuring.md. */
@Composable
fun BatteryTestPage() {
    val context = LocalContext.current
    val test = context.driving.batteryTest
    val status by test.status.collectAsState()
    val result by test.result.collectAsState()
    if (!remember { test.drive() != null }) return Message("This build has no standard drive.")
    Note("Measures what yabrp costs the battery, with Android's own counter. Unplug the phone, switch off automatic brightness, and leave it lying still near you: it tells you when to switch the screen off and on. It plays the standard drive on your server and takes about 1 h 40 min. Your server keeps no drive of it.")
    // Both drive, so they ask first for the location and the notifications, as Start drive does.
    val startTest = askThenDrive { test.start(zeroMinutes = 10, backgroundMinutes = 10) }
    val compare = askThenDrive(test::compare)
    if (status == null || !test.running) {
        WideButton("Start the test", main = true, tap = startTest)
        Note("Or compare the map settings: 17 minutes on the screen. Every minute it changes between as now, less map data, less data with 20 frames a second on straight roads, and as now again, which shows how large the noise is.")
        WideButton("Compare the map settings", tap = compare)
    } else WideButton("Stop the test", danger = true, tap = test::stop)
    status?.let { Note(it) }
    result?.let { text ->
        Heading("Result")
        WideButton("Share the result") { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "yabrp battery test")) }
        CardBox { SelectionContainer { Text(text, color = LocalColours.current.text, style = Type.tiny, fontFamily = FontFamily.Monospace) } }
    }
}

/** Over everything during a zero line of the battery test, with the minutes that are left. Touches do nothing, and the screen stays on. At the end the result. */
@Composable
fun BatteryCover(test: BatteryTest) {
    val cover by test.cover.collectAsState()
    val note by test.coverNote.collectAsState()
    val now = cover ?: return
    if (now is Cover.Result) return BatteryResult(test)
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {}) {
        if (now is Cover.Picture) Image(now.bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        // Small and dim, so that the zero line stays almost black or the picture of the drive. In the middle, over the map, and not over the
        // turn card or the sheet of the picture.
        note?.let { Text(it, Modifier.align(Alignment.Center).background(Color.Black).padding(horizontal = 12.dp, vertical = 6.dp), color = Color.Gray, style = Type.small) }
    }
}

/** The result by itself at the end, because the page of the test may be closed by then. */
@Composable
private fun BatteryResult(test: BatteryTest) {
    val context = LocalContext.current
    val result by test.result.collectAsState()
    Column(Modifier.fillMaxSize().background(LocalColours.current.panel).statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) {
        Heading("Battery test: done")
        result?.let { text ->
            WideButton("Share the result", main = true) { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "yabrp battery test")) }
            CardBox { SelectionContainer { Text(text, color = LocalColours.current.text, style = Type.tiny, fontFamily = FontFamily.Monospace) } }
        }
        WideButton("Close") { test.cover.value = null }
    }
}

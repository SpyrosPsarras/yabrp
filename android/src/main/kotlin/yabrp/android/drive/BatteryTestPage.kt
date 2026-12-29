package yabrp.android.drive

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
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
    if (status == null || !test.running) WideButton("Start the test", main = true) { test.start(zeroMinutes = 10, backgroundMinutes = 10) }
    else WideButton("Stop the test", danger = true, tap = test::stop)
    status?.let { Note(it) }
    result?.let { text ->
        Heading("Result")
        WideButton("Share the result") { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "yabrp battery test")) }
        CardBox { SelectionContainer { Text(text, color = LocalColours.current.text, style = Type.tiny, fontFamily = FontFamily.Monospace) } }
    }
}

/** Over everything during a zero line of the battery test. Touches do nothing, and the screen stays on. */
@Composable
fun BatteryCover(test: BatteryTest) {
    val cover by test.cover.collectAsState()
    val now = cover ?: return
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {}) {
        if (now is Cover.Picture) Image(now.bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
    }
}

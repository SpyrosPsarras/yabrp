package yabrp.android

import android.app.Activity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** The keyboard takes [high] dp from the bottom, and the clock 24 dp from the top, as on the emulated phone in landscape. 0 closes it. */
fun Activity.keyboard(high: Int) = runOnUiThread {
    val px = resources.displayMetrics.density
    val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, (24 * px).toInt(), 0, 0))
        .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (high * px).toInt())).setVisible(WindowInsetsCompat.Type.ime(), high > 0).build()
    ViewCompat.dispatchApplyWindowInsets(window.decorView, insets)
}

package yabrp.android

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Less than this above the keyboard has no room for a title, a field and two results below each other. */
private val LOW = 280.dp

/** Letters grow less there, or the second result is under the keyboard. */
private const val MOST_SCALE = 1.15f

/** Somebody types a search and the keyboard leaves only a strip, see [SearchFrame]. */
val LocalStrip = compositionLocalOf { false }

/** Closes the keyboard, and the cursor stays. Without a touch Android gives a focus that is cleared to the first field, which opens the keyboard again. */
@Composable
fun closesKeyboard(): () -> Unit {
    val keyboard = LocalSoftwareKeyboardController.current
    return { keyboard?.hide() }
}

/** The keyboard of a phone in landscape takes more than half of the screen. */
@Composable
fun keyboardLeavesStrip(): Boolean {
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime.getBottom(density)
    return keyboard > 0 && LocalWindowInfo.current.containerSize.height - keyboard - WindowInsets.statusBars.getTop(density) < with(density) { LOW.roundToPx() }
}

/**
 * The [title], the [search] and the [list] below each other, at most [most] wide. In a [strip] above the keyboard there is no title, and the
 * list is beside the search. It is one layout for both, because a field that moves to another one loses the keyboard. With [fills] it takes all of the height.
 */
@Composable
fun SearchFrame(strip: Boolean, title: @Composable () -> Unit, search: @Composable () -> Unit, list: @Composable () -> Unit, modifier: Modifier = Modifier, most: Dp = Dp.Infinity, fills: Boolean = true) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides if (strip) Density(density.density, density.fontScale.coerceAtMost(MOST_SCALE)) else density, LocalStrip provides strip) {
        Layout(listOf({ if (!strip) title() }, search, list), modifier) { (top, field, rows), space ->
            val whole = space.maxWidth
            val wide = if (strip || most == Dp.Infinity) whole else minOf(whole, most.roundToPx())
            val loose = space.copy(minWidth = 0, minHeight = 0)
            if (strip) {
                val left = wide * 2 / 5
                val fields = field.map { it.measure(loose.copy(minWidth = left, maxWidth = left)) }
                val results = rows.map { it.measure(loose.copy(minWidth = wide - left, maxWidth = wide - left)) }
                val high = if (fills) space.maxHeight else maxOf(fields.sumOf { it.height }, results.maxOfOrNull { it.height } ?: 0)
                layout(whole, high) {
                    var y = 0
                    fields.forEach { it.placeRelative(0, y); y += it.height }
                    results.forEach { it.placeRelative(left, 0) }
                }
            } else {
                val exact = loose.copy(minWidth = wide, maxWidth = wide)
                val above = (top + field).map { it.measure(exact) }
                val used = above.sumOf { it.height }
                val room = (space.maxHeight - used).coerceAtLeast(0)
                val results = rows.map { it.measure(exact.copy(maxHeight = room)) }
                layout(whole, if (fills) space.maxHeight else used + results.sumOf { it.height }) {
                    var y = 0
                    (above + results).forEach { it.placeRelative((whole - wide) / 2, y); y += it.height }
                }
            }
        }
    }
}

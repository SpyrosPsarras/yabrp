package yabrp.android

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlin.math.roundToInt

// The parts that every screen is made of. Sizes and names are those of docs/ui.md.

val CARD = RoundedCornerShape(18.dp)
private val PILL = RoundedCornerShape(24.dp)

@Composable
fun Sign(@DrawableRes icon: Int, color: Color = LocalColours.current.text, size: Dp = 20.dp, description: String? = null) =
    Icon(painterResource(icon), description, Modifier.size(size), color)

@Composable
fun RoundButton(@DrawableRes icon: Int, label: String, modifier: Modifier = Modifier, color: Color = LocalColours.current.control, dot: Boolean = false, tap: () -> Unit) =
    // The dot says that something is set there, also to TalkBack.
    Box(modifier.size(48.dp).clip(CircleShape).background(color).clickable(onClickLabel = label, role = Role.Button, onClick = tap).then(if (dot) Modifier.semantics { stateDescription = "Changed" } else Modifier), Alignment.Center) {
        Sign(icon, description = label)
        if (dot) Box(Modifier.align(Alignment.TopEnd).padding(top = 11.dp, end = 12.dp).size(8.dp).background(LocalColours.current.accent, CircleShape))
    }

/** A round button on the map. */
@Composable
fun MapButton(@DrawableRes icon: Int, label: String, tap: () -> Unit) =
    RoundButton(icon, label, Modifier.shadow(6.dp, CircleShape), LocalColours.current.card, tap = tap)

@Composable
fun WideButton(text: String, modifier: Modifier = Modifier, main: Boolean = false, danger: Boolean = false, enabled: Boolean = true, @DrawableRes icon: Int? = null, oneLine: Boolean = ' ' !in text, tap: () -> Unit) {
    val c = LocalColours.current
    val color = when { !enabled -> c.muted; danger -> c.panel; main -> c.onAccent; else -> c.text }
    Row(
        modifier.fillMaxWidth().heightIn(48.dp).clip(PILL).background(if (danger) c.bad else if (main && enabled) c.accent else c.control).clickable(enabled, role = Role.Button, onClick = tap).padding(if (oneLine && ' ' in text) 8.dp else 16.dp, 8.dp),
        Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
    ) {
        icon?.let { Sign(it, color) }
        // One word never breaks in its middle, it gets smaller.
        if (!oneLine) Text(text, color = color, style = Type.strong, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        else Text(text, color = color, style = Type.strong, maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(10.sp, Type.strong.fontSize, 0.5.sp))
    }
}

/** A button without a ground, for the small steps under a list. */
@Composable
fun PlainButton(@DrawableRes icon: Int, text: String, tap: () -> Unit) =
    Row(Modifier.heightIn(48.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = tap).padding(horizontal = 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Sign(icon)
        Text(text, style = Type.text)
    }

@Composable
fun CardBox(modifier: Modifier = Modifier, color: Color = LocalColours.current.card, tap: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().clip(CARD).background(color).then(if (tap == null) Modifier else Modifier.clickable(role = Role.Button, onClick = tap)).padding(14.dp), content = content)

/** Rows in one card, with a line between them. */
@Composable
fun ListBox(rows: List<@Composable () -> Unit>, modifier: Modifier = Modifier) = Column(modifier.fillMaxWidth().clip(CARD).background(LocalColours.current.card)) {
    rows.forEachIndexed { i, row ->
        if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(LocalColours.current.line))
        row()
    }
}

@Composable
fun Item(@DrawableRes icon: Int?, text: String, modifier: Modifier = Modifier, value: String = "", second: String? = null, @DrawableRes end: Int? = R.drawable.ic_chevron_right, more: Pair<String, () -> Unit>? = null, tap: () -> Unit) = BoxWithConstraints(modifier) {
    val c = LocalColours.current
    // With large text a word of the name would break in the middle beside the value, so then the value goes below the name.
    val measurer = rememberTextMeasurer()
    val room = with(LocalDensity.current) { (maxWidth - 40.dp - (if (icon != null) 32.dp else 0.dp) - (if (end == null) 0.dp else if (more != null) 60.dp else 32.dp)).roundToPx() }
    val below = value.isNotEmpty() && text.split(' ').maxOf { measurer.measure(it, Type.text).size.width } + measurer.measure(value, Type.text).size.width > room
    Row(Modifier.fillMaxWidth().heightIn(48.dp).clickable(role = Role.Button, onClick = tap).padding(14.dp, 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        icon?.let { Sign(it, c.muted) }
        Column(Modifier.weight(1f)) {
            Text(text, color = c.text, style = Type.text)
            second?.let { Text(it, color = c.muted, style = Type.small) }
            if (below) Text(value, color = c.muted, style = Type.text)
        }
        if (value.isNotEmpty() && !below) Text(value, color = c.muted, style = Type.text)
        // With [more] the icon at the end is a button of its own.
        if (more != null && end != null) RoundButton(end, more.first, color = Color.Transparent, tap = more.second) else end?.let { Sign(it, c.muted) }
    }
}

@Composable
fun Heading(text: String, info: String? = null) = Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(text, Modifier.weight(1f).semantics { heading() }, LocalColours.current.text, style = Type.strong)
    info?.let { Info(it) }
}

/** An explanation behind an info tap. A screen reader gets the whole text on the button. */
@Composable
fun Info(text: String) {
    var open by remember { mutableStateOf(false) }
    RoundButton(R.drawable.ic_info, text, color = Color.Transparent) { open = true }
    if (open) Dialog({ open = false }) {
        val c = LocalColours.current
        Column(Modifier.fillMaxWidth().clip(CARD).background(c.panel).verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.spacedBy(12.dp)) {
            Text(text, color = c.text, style = Type.text)
            WideButton("OK") { open = false }
        }
    }
}

@Composable
fun Note(text: String) = Text(text, color = LocalColours.current.muted, style = Type.small)

/** A few words, and the explanation behind an info tap. */
@Composable
fun Note(text: String, more: String) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(text, Modifier.weight(1f), LocalColours.current.muted, style = Type.small)
    Info(more)
}

@Composable
fun Badge(text: String, modifier: Modifier = Modifier, bad: Boolean = false) {
    val c = LocalColours.current
    Text(text, modifier.background(if (bad) c.badSoft else c.accentSoft, RoundedCornerShape(12.dp)).padding(10.dp, 3.dp), if (bad) c.bad else c.onAccentSoft, style = Type.small)
}

/** A message in the panel. Red only when something is wrong. The first line shows, the rest is behind an info tap. */
@Composable
fun Message(text: String, bad: Boolean = false, title: String? = null, action: (@Composable () -> Unit)? = null) {
    val c = LocalColours.current
    val more = text.substringAfter('\n', "").trim()
    Column(Modifier.fillMaxWidth().clip(CARD).background(if (bad) c.badSoft else c.card).padding(14.dp).semantics { liveRegion = if (bad) LiveRegionMode.Assertive else LiveRegionMode.Polite }) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            // The button of the info tap has the same symbol, and one is enough.
            if (bad || more.isEmpty()) Sign(if (bad) R.drawable.ic_triangle_alert else R.drawable.ic_info, if (bad) c.bad else c.muted)
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                title?.let { Text(it, color = c.text, style = Type.strong) }
                Text(text.substringBefore('\n'), color = c.text, style = Type.text)
            }
            if (more.isNotEmpty()) Info(more)
        }
        action?.let { Box(Modifier.padding(top = 8.dp)) { it() } }
    }
}

@Composable
fun <T> Segments(label: String, options: List<Pair<T, String>>, value: T, choose: (T) -> Unit) {
    val c = LocalColours.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // A word never breaks in its middle. When the longest one has no room, all of them get smaller.
        val room = constraints.maxWidth.toFloat() / options.size - with(density) { 14.dp.toPx() }
        val share = minOf(1f, room / options.flatMap { it.second.split(' ') }.maxOf { measurer.measure(it, Type.strong).size.width })
        fun fit(style: TextStyle) = if (share == 1f) style else style.copy(fontSize = with(density) { (style.fontSize.toPx() * share).toSp() }, lineHeight = with(density) { (style.lineHeight.toPx() * share).toSp() })
        Row(Modifier.fillMaxWidth().background(c.control, PILL).padding(2.dp).selectableGroup().semantics { contentDescription = label }) {
            options.forEach { (key, text) ->
                val on = key == value
                Box(
                    Modifier.weight(1f).heightIn(44.dp).clip(PILL).background(if (on) c.accent else Color.Transparent).selectable(on, role = Role.RadioButton) { choose(key) }.padding(horizontal = 6.dp),
                    Alignment.Center,
                ) { Text(text, color = if (on) c.onAccent else c.text, style = fit(if (on) Type.strong else Type.text), textAlign = TextAlign.Center) }
            }
        }
    }
}

@Composable
fun Chip(text: String, on: Boolean = false, tap: () -> Unit) {
    val c = LocalColours.current
    Box(Modifier.heightIn(44.dp).clip(PILL).background(if (on) c.accent else c.control).selectable(on, role = Role.Button, onClick = tap).padding(horizontal = 14.dp), Alignment.Center) {
        Text(text, color = if (on) c.onAccent else c.text, style = Type.text)
    }
}

/** A chip with an icon. It does something, or it is a choice that is [on]. */
@Composable
fun SignChip(@DrawableRes icon: Int, text: String, on: Boolean = false, label: String? = null, tap: () -> Unit) {
    val c = LocalColours.current
    Row(
        Modifier.heightIn(44.dp).clip(PILL).background(if (on) c.accent else c.control).clickable(role = Role.Button, onClick = tap)
            .then(if (label == null) Modifier else Modifier.semantics(mergeDescendants = true) { contentDescription = label }).padding(14.dp, 6.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        Sign(icon, if (on) c.onAccent else c.text, 18.dp)
        // Large text takes a second line where the chip is as wide as the page.
        Text(text, color = if (on) c.onAccent else c.text, style = Type.text)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SlideRow(
    label: String, value: Int, range: IntRange, modifier: Modifier = Modifier, step: Int = 1, @DrawableRes icon: Int? = null, text: (Int) -> String = { "$it%" }, change: (Int) -> Unit,
) = Column(modifier.fillMaxWidth()) {
    val c = LocalColours.current
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        icon?.let { Sign(it) }
        Text(label, Modifier.weight(1f), c.text, style = Type.text)
        Text(text(value), color = c.text, style = Type.strong)
    }
    val slide = remember(range, step) { SliderState(value.toFloat(), steps = (range.last - range.first) / step - 1, trackRange = range.first.toFloat()..range.last.toFloat()) }
    slide.value = value.toFloat()
    Slider(
        slide, { change(range.first + ((it - range.first) / step).roundToInt() * step) },
        Modifier.fillMaxWidth().height(44.dp).semantics { contentDescription = label; stateDescription = text(value) },
        thumb = { Box(Modifier.size(28.dp).background(c.panel, CircleShape).border(4.dp, c.charge, CircleShape)) },
        track = { state ->
            val part = (state.value - range.first) / (range.last - range.first)
            Box(Modifier.fillMaxWidth().height(28.dp).drawBehind {
                // The thumb stays inside the ends, so the track reaches half a thumb further on both sides.
                val half = 14.dp.toPx()
                val round = CornerRadius(half)
                val left = -half
                drawRoundRect(c.control, Offset(left, 0f), Size(size.width + 2 * half, size.height), round)
                drawRoundRect(c.charge, Offset(left, 0f), Size(part * size.width + 2 * half, size.height), round)
            })
        },
    )
}

/** A small icon with a number, as in the summary of a plan. */
@Composable
fun Fact(@DrawableRes icon: Int, text: String, label: String?) = Row(
    Modifier.semantics(mergeDescendants = true) { }, Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
) {
    Sign(icon, LocalColours.current.muted, 18.dp, label)
    Text(text, color = LocalColours.current.muted, style = Type.small)
}

/** Back or nothing at the left, the title in the middle, one button at the right. */
@Composable
fun TopRow(title: String, left: (@Composable () -> Unit)?, right: (@Composable () -> Unit)?, style: TextStyle = Type.title, modifier: Modifier = Modifier) =
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Box(Modifier.size(48.dp)) { left?.invoke() }
        Text(title, Modifier.weight(1f).semantics { heading() }, LocalColours.current.text, style = style, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
        // Two buttons fit too, and the title gets less room.
        Box(Modifier.defaultMinSize(48.dp, 48.dp)) { right?.invoke() }
    }

/** At both ends of a line, and below each other when they do not fit, so that large text never squeezes one of them. */
@Composable
fun Between(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) =
    FlowRow(modifier.fillMaxWidth(), Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) { content() }

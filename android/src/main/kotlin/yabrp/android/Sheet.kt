package yabrp.android

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import android.content.Context
import android.os.SystemClock
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.platform.LocalContext
import android.graphics.Rect
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import yabrp.android.drive.DriveState
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.launch

/** How far the sheet is open. LOW shows the top and the summary, MIDDLE about half the screen, HIGH everything below the top of the map. */
enum class Stand { LOW, MIDDLE, HIGH }

/** What one screen puts into the sheet. */
class SheetPage(
    /** Another key starts again at [first], scrolled to the top. */
    val key: Any,
    val first: Stand = Stand.MIDDLE,
    /** Always as high as possible, for the search with its keyboard. */
    val full: Boolean = false,
    val head: @Composable () -> Unit,
    /** Stays visible at LOW. */
    val summary: @Composable ColumnScope.() -> Unit = {},
    val body: @Composable ColumnScope.() -> Unit = {},
    /** Stays at the bottom, for the one main button. */
    val foot: (@Composable ColumnScope.() -> Unit)? = null,
    /** It opens without a tap, so a finger can be on its way to what was there before. Its first half second takes no tap. */
    val byItself: Boolean = false,
)

private const val SETTLE_MS = 500L

/** Debug builds tell the walks (tools/walks) what a tap did. Off until `setprop log.tag.yabrpArrow VERBOSE`. */
fun Context.walkLog(text: () -> String) {
    if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 && android.util.Log.isLoggable("yabrpArrow", android.util.Log.VERBOSE)) android.util.Log.v("yabrpArrow", text())
}

/** Takes every touch before the page sees it. */
@Composable
private fun noTaps(): Modifier {
    val context = LocalContext.current
    return Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach {
                if (it.changedToDownIgnoreConsumed()) context.walkLog { "finger ${it.uptimeMillis} taken by a sheet that has just opened" }
                it.consume()
            }
        }
    }
}

/** Half a second or [ms], by the frames, so a test moves it with its clock. */
private suspend fun settle(ms: Long = SETTLE_MS) {
    val start = withFrameMillis { it }
    do { val now = withFrameMillis { it } } while (now - start < ms)
}

/** A finger, a cable or a phone holder that rests on the glass holds a question back no longer than this. */
private const val HELD_MS = 3_000L

/** Whether the page takes taps yet. Under a key of the page, so each new page starts again. */
@Composable
private fun takesTaps(page: SheetPage): Boolean {
    var ready by remember { mutableStateOf(!page.byItself) }
    val finger = LocalFinger.current
    if (!ready) {
        LaunchedEffect(Unit) {
            settle()
            ready = true
        }
        DisposableEffect(finger) {
            finger.opening++
            onDispose { finger.opening-- }
        }
    }
    return ready
}

/** Where a button that hands over to Google Maps was drawn last, and what it does. */
class HandOver {
    var place = androidx.compose.ui.geometry.Rect.Zero
    var tap = {}
}

/** The [Finger] of the whole screen. */
val LocalFinger = androidx.compose.runtime.staticCompositionLocalOf { Finger() }

/**
 * For a button that hands over to Google Maps, and for no other. A sheet that opens by itself can take it away in the moment of the tap,
 * and then the tap still does [tap], see [Finger.watch].
 */
@Composable
fun Modifier.handsOver(tap: () -> Unit): Modifier {
    val finger = LocalFinger.current
    val aim = remember { HandOver() }
    SideEffect { aim.tap = tap }
    DisposableEffect(finger) { onDispose { finger.gone(aim) } }
    return onGloballyPositioned { aim.place = it.boundsInRoot() }
}

/**
 * Whether a finger is on the screen or has just left it. [watch] goes on the whole screen and takes nothing away, but for one case: a sheet
 * has just opened by itself and takes no tap yet, and the finger comes down and up where a button of [handsOver] was until then. That tap
 * is for the button (F15). Not where the new page has a button of its own, which [control] tells: a tap must never answer a question that
 * the driver did not aim at.
 */
class Finger(private val log: (String) -> Unit = {}, private val control: (Offset) -> Boolean = { false }) {
    /** How many sheets take no tap yet. */
    internal var opening = 0
    private val gone = mutableListOf<HandOver>()
    var leaves by mutableIntStateOf(0)
        private set

    internal fun gone(aim: HandOver) {
        gone += aim
        leaves++
    }

    internal fun forget() = gone.clear()

    private fun aimed(at: Offset) = gone.lastOrNull { at in it.place }?.takeIf { opening > 0 && !control(at) }

    var down by mutableStateOf(false)
        private set

    /** Set at once when a finger leaves, so that no frame comes between. */
    var settling by mutableStateOf(false)
        private set
    var ups by mutableIntStateOf(0)
        private set
    val watch = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            var aim: HandOver? = null
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val now = event.changes.any { it.pressed }
                    val at = event.changes.first().position
                    if (now && !down) aim = aimed(at)
                    // A second finger is no tap.
                    if (event.changes.size > 1) aim = null
                    aim?.let { button ->
                        // Compose tells a touch that Android took away as one that lifts and is used up already.
                        val lost = event.changes.any { it.isConsumed }
                        event.changes.forEach { it.consume() }
                        if (now && !lost) return@let
                        aim = null
                        if (lost || at !in button.place || control(at)) return@let
                        log("finger ${event.changes.first().uptimeMillis} tap for the button that was here")
                        forget()
                        button.tap()
                    }
                    if (now == down) continue
                    // The time of Android, when the finger touched the glass, and not when yabrp heard of it.
                    event.changes.first().let { log("finger ${it.uptimeMillis} ${if (now) "down" else "up"} ${it.position.x.toInt()},${it.position.y.toInt()}") }
                    if (!now) left()
                    down = now
                }
            } finally {
                // Android took the touch away, for a notification shade, a gesture or another window: it counts as a finger that left.
                if (down) {
                    log("finger ${SystemClock.uptimeMillis()} taken away by Android")
                    left()
                    down = false
                }
            }
        }
    }

    private fun left() {
        settling = true
        ups++
    }

    fun settled() { settling = false }
}

/**
 * A question opens only when no finger is on the screen, and half a second after the last one, so that a tap goes where the driver
 * aimed (F15). One that is open stays. A finger that stays down holds it back for [HELD_MS] at most. The voice and the notification do not
 * wait for it.
 */
@Composable
fun DriveState.afterFinger(finger: Finger): DriveState {
    LaunchedEffect(finger.ups) {
        if (!finger.settling) return@LaunchedEffect
        settle()
        finger.settled()
    }
    // Longer than the sheet takes no tap, which is the limit that counts.
    LaunchedEffect(finger.leaves) {
        settle(2 * SETTLE_MS)
        finger.forget()
    }
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(finger.down, asks) {
        held = false
        if (!finger.down || !asks) return@LaunchedEffect
        settle(HELD_MS)
        held = true
    }
    var open by remember { mutableStateOf(false) }
    val shows = asks && (open || held || !finger.down && !finger.settling)
    SideEffect { open = shows }
    val context = LocalContext.current
    LaunchedEffect(asks, shows) { if (asks) context.walkLog { "question ${SystemClock.uptimeMillis()} ${if (shows) "shows" else "waits for the finger"}" } }
    return if (asks && !shows) copy(notice = null, offer = null) else this
}

private val EDGE = 16.dp

/** The column at the left during a drive on a wide screen: the turn on top, the sheet at the bottom, and the map has all the rest. */
class DriveColumn(val start: Dp, val width: Dp)

/** The height that the sheet of a drive has beside the map, below the turn card. Null for a sheet over the map. */
val LocalColumnRoom = androidx.compose.runtime.compositionLocalOf<Dp?> { null }

/** The sheet beside the map needs so much for its handle, the row of the charger and the two buttons, and for the row with the time too. */
val ONE_ROW = 156.dp
val TWO_ROWS = 196.dp

/** What the two buttons take of that. */
val BUTTONS = 60.dp

/** About a third of the screen, as a turn card needs it, and more with large letters. */
fun driveColumnWidth(screen: Dp, fontScale: Float) = (screen / 3 * fontScale.coerceIn(1f, 1.3f)).coerceIn(240.dp, 360.dp)

/**
 * The map over the whole screen, and the panel on it: a sheet from the bottom, or a card at the left on a wide screen.
 * With a [strip] above it, the status bar lies on that one. A [drive] on a wide screen has a column at the left instead, with the sheet
 * at its bottom, below the [card] with the turn.
 * [map] gets how much of the map is covered on each side, and the column of a drive.
 */
@Composable
fun MapWithSheet(page: SheetPage, modifier: Modifier = Modifier, strip: Boolean = false, drive: Boolean = false, card: @Composable () -> Unit = {}, buttons: @Composable ColumnScope.() -> Unit, map: @Composable (Rect, DriveColumn?) -> Unit) = BoxWithConstraints(modifier.fillMaxSize()) {
    val density = LocalDensity.current
    val top = if (strip) 0 else WindowInsets.statusBars.union(WindowInsets.displayCutout).getTop(density)
    val bottom = WindowInsets.navigationBars.union(WindowInsets.ime).getBottom(density)
    val whole = constraints.maxHeight
    val corner = @Composable { Column(Modifier.align(Alignment.TopEnd).padding(top = with(density) { top.toDp() } + 12.dp, end = EDGE), Arrangement.spacedBy(8.dp), content = buttons) }
    if (drive && (maxWidth > 800.dp || maxWidth > maxHeight)) {
        // A camera hole or the buttons of Android can be at either side.
        val sides = WindowInsets.displayCutout.union(WindowInsets.navigationBars)
        val (start, end) = sides.getLeft(density, LayoutDirection.Ltr) to sides.getRight(density, LayoutDirection.Ltr)
        val column = DriveColumn(with(density) { start.toDp() } + 8.dp, driveColumnWidth(maxWidth, density.fontScale))
        map(Rect(with(density) { (column.start + column.width + 8.dp).roundToPx() }, top, end, bottom), column)
        // The card and the sheet in one pass, or the sheet lies on a card that grows for one frame.
        SubcomposeLayout(Modifier.fillMaxSize()) { space ->
            val high = subcompose("card") { Box { card() } }.single().measure(Constraints(maxWidth = column.width.roundToPx()))
            // Low it has when, how far and the battery. Pulled up it has the rest, and never covers the turn.
            val room = (whole - top - bottom - high.height - 32.dp.roundToPx()).coerceAtLeast(0)
            val sheet = subcompose("sheet") {
                CompositionLocalProvider(LocalColumnRoom provides room.toDp()) { key(page.key) {
                    MovingSheet(
                        page, room, whole, 0, {},
                        Modifier.padding(start = column.start, bottom = with(density) { bottom.toDp() } + 8.dp).width(column.width), RoundedCornerShape(24.dp),
                        // Beside the map it covers none of it, so even low it shows all of the question.
                        share = 1f,
                    )
                } }
            }.map { it.measure(space) }
            layout(space.maxWidth, space.maxHeight) {
                high.placeRelative(column.start.roundToPx(), top + 8.dp.roundToPx())
                sheet.forEach { it.placeRelative(0, 0) }
            }
        }
        corner()
    } else if (maxWidth > 800.dp || maxWidth > maxHeight) {
        val edge = with(density) { EDGE.roundToPx() }
        val wide = minOf(420.dp, maxWidth * 0.5f)
        map(remember(wide, top) { Rect(edge + with(density) { wide.roundToPx() }, top, 0, bottom) }, null)
        // While somebody types on a low screen the search takes all of the width, between a camera hole and the buttons of Android.
        val strip = page.full && keyboardLeavesStrip()
        val sides = WindowInsets.displayCutout.union(WindowInsets.navigationBars)
        val (left, right) = with(density) { sides.getLeft(density, LayoutDirection.Ltr).toDp() to sides.getRight(density, LayoutDirection.Ltr).toDp() }
        val air = if (strip) 2.dp else 8.dp
        key(page.key) {
            Panel(
                page, Modifier.padding(start = if (strip) left + 8.dp else EDGE, top = with(density) { top.toDp() } + air, bottom = with(density) { bottom.toDp() } + air)
                    .width(if (strip) this@BoxWithConstraints.maxWidth - left - right - 16.dp else wide), RoundedCornerShape(24.dp),
            )
        }
        if (!strip) corner()
    } else {
        var settled by remember { mutableIntStateOf(0) }
        // The map moves only when the sheet stands still, and at HIGH it stays as it was at MIDDLE.
        map(remember(settled, top) { Rect(0, top, 0, settled) }, null)
        // Under the sheet, or they would lie on its own buttons when it is high.
        corner()
        key(page.key) { MovingSheet(page, whole - top - with(density) { 56.dp.roundToPx() }, whole, bottom, { settled = it }) }
    }
}

@Composable
private fun ColumnScope.Contents(page: SheetPage, scroll: ScrollState, fill: Boolean, sized: (summary: Int, body: Int) -> Unit = { _, _ -> }) {
    val sizes = remember { IntArray(2) }
    Column(Modifier.weight(1f, fill).verticalScroll(scroll)) {
        Column(Modifier.fillMaxWidth().onSizeChanged { sizes[0] = it.height; sized(sizes[0], sizes[1]) }.padding(horizontal = EDGE).padding(bottom = 12.dp), Arrangement.spacedBy(12.dp), content = page.summary)
        Column(Modifier.fillMaxWidth().onSizeChanged { sizes[1] = it.height; sized(sizes[0], sizes[1]) }.padding(horizontal = EDGE).padding(bottom = 16.dp), Arrangement.spacedBy(12.dp), content = page.body)
    }
}

@Composable
private fun Foot(page: SheetPage, modifier: Modifier = Modifier) = page.foot?.let { foot ->
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(LocalColours.current.line))
        Column(Modifier.padding(EDGE, 12.dp), Arrangement.spacedBy(8.dp), content = foot)
    }
}

@Composable
private fun Panel(page: SheetPage, modifier: Modifier, shape: RoundedCornerShape) =
    SearchFrame(
        page.full && keyboardLeavesStrip(), modifier = modifier.shadow(12.dp, shape).clip(shape).background(LocalColours.current.panel), fills = false, title = {},
        search = { val air = if (LocalStrip.current) 4.dp else 16.dp; Box(Modifier.padding(EDGE, air, EDGE, 12.dp)) { page.head() } },
        list = { Column {
            Contents(page, remember { ScrollState(0) }, fill = false)
            Foot(page)
        } },
    )

@Composable
private fun MovingSheet(page: SheetPage, room: Int, whole: Int, below: Int, settled: (Int) -> Unit, modifier: Modifier = Modifier.fillMaxWidth(), shape: RoundedCornerShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), share: Float = 0.6f) = Box(Modifier.fillMaxSize()) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var stand by rememberSaveable { mutableStateOf(page.first) }
    var head by remember { mutableIntStateOf(0) }
    var foot by remember { mutableIntStateOf(0) }
    var summary by remember { mutableIntStateOf(0) }
    var body by remember { mutableIntStateOf(0) }
    val measured = head > 0 && summary + body > 0

    // The sheet is never higher than its content, so a short page has fewer different heights.
    val all = (head + summary + body + foot + below).coerceAtMost(room)
    // The main button comes on top of the share, so it does not cover the content when it appears.
    val middle = ((room * share).toInt() + foot).coerceAtMost(all)
    val low = (head + summary + foot + below).coerceAtMost(middle)
    val heights = mapOf(Stand.LOW to low, Stand.MIDDLE to middle, Stand.HIGH to all)
    val target = if (page.full) room else heights.getValue(stand)
    val now by rememberUpdatedState(heights)
    val height = remember { Animatable(whole.toFloat()) }
    var placed by remember { mutableStateOf(false) }
    // A new height from the finger glides there. One from new content is there at once, so the map always knows what the sheet covers.
    var shownStand by remember { mutableStateOf(stand) }
    LaunchedEffect(target, measured) {
        if (!measured) return@LaunchedEffect
        if (page.full || stand != Stand.HIGH) settled(if (page.full) middle else target) else settled(middle)
        if (placed && stand != shownStand) height.animateTo(target.toFloat()) else height.snapTo(target.toFloat())
        shownStand = stand
        placed = true
    }

    fun move(by: Float): Float {
        val before = height.value
        val after = (before - by).coerceIn(now.getValue(Stand.LOW).toFloat(), now.getValue(Stand.HIGH).toFloat())
        scope.launch { height.snapTo(after) }
        return before - after
    }

    /** Goes to the nearest height, or to the next one in the direction of a fast finger. */
    suspend fun settle(speed: Float) {
        val at = height.value
        val fast = with(density) { 500.dp.toPx() }
        val to = when {
            speed < -fast -> now.entries.filter { it.value > at + 1 }.minByOrNull { it.value } ?: now.entries.last()
            speed > fast -> now.entries.filter { it.value < at - 1 }.maxByOrNull { it.value } ?: now.entries.first()
            else -> now.entries.minBy { abs(it.value - at) }
        }
        // Another height starts the animation above.
        if (to.value == now.getValue(stand)) height.animateTo(to.value.toFloat(), initialVelocity = -speed) else stand = to.key
    }

    val drag = rememberDraggableState { move(it) }
    // Compose says "UserInput" too when it only brings something into view, and then the sheet would take that way for itself.
    val finger = remember { booleanArrayOf(false) }
    // For the walks of tools/walks: in a debug build with log.tag.yabrpArrow on, each scroll that reaches the sheet, and what the guard did with it.
    val context = androidx.compose.ui.platform.LocalContext.current
    val logs = remember { context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 && android.util.Log.isLoggable("yabrpArrow", android.util.Log.VERBOSE) }
    fun log(what: String, available: Offset, source: NestedScrollSource, took: Float) {
        if (logs) android.util.Log.v("yabrpArrow", "sheet ${android.os.SystemClock.uptimeMillis()} $what finger=${finger[0]} source=$source y=${available.y} took=$took height=${height.value} stand=$stand")
    }
    LaunchedEffect(stand) { if (logs) android.util.Log.v("yabrpArrow", "sheet ${android.os.SystemClock.uptimeMillis()} stand=$stand height=${height.value}") }
    val ready = takesTaps(page)
    // A finger on the list first opens the sheet, and at the top of the list it closes it again.
    val nested = remember {
        object : NestedScrollConnection {
            private var moved = false
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!finger[0] || source != NestedScrollSource.UserInput || available.y >= 0 || height.value >= now.getValue(Stand.HIGH) - 1) return Offset.Zero.also { if (available.y != 0f) log("pre-left", available, source, 0f) }
                moved = true
                return Offset(0f, move(available.y)).also { log("pre-took", available, source, it.y) }
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (!finger[0] || source != NestedScrollSource.UserInput || available.y <= 0) return Offset.Zero.also { if (available.y != 0f) log("post-left", available, source, 0f) }
                moved = true
                return Offset(0f, move(available.y)).also { log("post-took", available, source, it.y) }
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (!moved) return Velocity.Zero
                moved = false
                settle(available.y)
                return available
            }
        }
    }
    Column(
        Modifier.align(Alignment.BottomStart).then(modifier).alpha(if (placed) 1f else 0f).height(with(density) { minOf(height.value, room.toFloat()).toDp() }).shadow(16.dp, shape).clip(shape)
            .background(LocalColours.current.panel).then(if (page.full) Modifier else Modifier.nestedScroll(nested).pointerInput(Unit) {
                awaitPointerEventScope { while (true) finger[0] = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed } }
            }).then(if (ready) Modifier else noTaps()),
    ) {
        Column(
            Modifier.onSizeChanged { head = it.height }.then(
                if (page.full) Modifier else Modifier.draggable(drag, Orientation.Vertical, onDragStopped = { settle(it) }),
            ),
        ) {
            if (page.full) Box(Modifier.height(16.dp)) else Box(
                Modifier.fillMaxWidth().heightIn(24.dp).clickable(role = Role.Button) {
                    // Up to the next height, and from the top down again.
                    stand = heights.entries.firstOrNull { it.value > heights.getValue(stand) }?.key ?: Stand.LOW
                }.semantics { contentDescription = "Height of the panel"; stateDescription = stand.name.lowercase() },
                Alignment.Center,
            ) { Box(Modifier.size(32.dp, 4.dp).background(LocalColours.current.muted, RoundedCornerShape(2.dp))) }
            Box(Modifier.padding(EDGE, 0.dp, EDGE, if ((LocalColumnRoom.current ?: ONE_ROW) < ONE_ROW) 4.dp else 12.dp)) { page.head() }
        }
        Contents(page, remember { ScrollState(0) }, fill = true) { a, b -> summary = a; body = b }
        Foot(page, Modifier.onSizeChanged { foot = it.height })
        Box(Modifier.height(with(density) { below.toDp() }))
    }
}

package yabrp.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.ui.graphics.toArgb
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import yabrp.android.drive.Fix

/** What webmap.js says about the page. Pixels are those of the page. [z], [x], [y] name the picture at [l], [t] that is [w] wide. */
@Serializable
private data class PageView(
    val ready: Boolean, val pictures: Boolean, val width: Double, val height: Double, val box: List<Double>,
    val z: Int, val x: Int, val y: Int, val l: Double, val t: Double, val w: Double,
)

/** Where the map should go: a place at a point of this view. [zoom] null keeps the zoom. */
private class Aim(val place: Pair<Double, Double>, val zoom: Int?)

/**
 * PROTOTYPE. Google's public maps website as any visitor gets it, without an account. webmap.js draws the route on it.
 * The page loads once. After that the map moves only by touch, the user's or ours, because each load brings back Google's
 * "open the app?" page. While Google asks something, the page gets all touches and nothing of it is covered or moved.
 */
@SuppressLint("ViewConstructor", "SetJavaScriptEnabled")
class WebMap(context: Context, private val density: Float) : FrameLayout(context), KeylessMap {
    override val view: View get() = this
    override var onNote: (String?) -> Unit = {}
    override var onMove: () -> Unit = {}
    // Google's website has north at the top in any case.
    override var northUp = false
    override var onDrag: ((Pair<Double, Double>, Pair<Double, Double>) -> Unit)? = null
    override var onTap: ((Int) -> Unit)? = null

    // Google's page keeps its long press for itself.
    override var onLongPress: ((Double, Double) -> Unit)? = null

    private val web = WebView(context)
    private var page: PageView? = null
    private var pageAt = 0L
    private var scene = Scene()
    private var dark = true
    private var sides = Rect()
    private var aim: Aim? = null
    private var car: Pair<Double, Double>? = null
    private var following = false
    private var fitted: List<Pair<Double, Double>>? = null
    private var userAt = 0L
    private var opened = 0L
    private var failed = false

    init {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(this, "yabrpApp")
        web.webViewClient = object : WebViewClient() {
            // Google's button for its own app is an intent: link.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.url.scheme != "https"

            override fun onPageCommitVisible(view: WebView, url: String) = draw(url)
            override fun onPageFinished(view: WebView, url: String) = draw(url)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) fail("The page of Google Maps did not load: ${error.description}")
            }
        }
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    // ---- The page

    private fun draw(url: String) {
        if (!url.startsWith("https://www.google.")) return onNote(ASKS)
        web.evaluateJavascript(context.assets.open("webmap.js").bufferedReader().readText(), null)
        sendScene()
        sendCar()
    }

    private fun fail(why: String) {
        Log.w(TAG, why)
        failed = true
        onNote(why)
    }

    /** From the page, on a thread of its own. Any page could call it, so it only takes numbers. */
    @JavascriptInterface
    fun view(json: String) {
        val now = runCatching { Json.decodeFromString<PageView>(json) }.getOrNull() ?: return
        post { seen(now) }
    }

    private fun seen(now: PageView) {
        val before = page
        page = now
        pageAt = SystemClock.uptimeMillis()
        if (before?.ready != now.ready || before.box != now.box || before.width != now.width || before.height != now.height) arrange()
        if (now.ready && before?.ready != true) {
            Log.i(TAG, "Google's page shows the map after ${pageAt - opened} ms")
            failed = false
            onNote(null)
            fitted?.let(::fit)
        }
        if (!now.ready && before?.ready != false) onNote(ASKS)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        open()
        arrange()
    }

    private fun open() {
        if (opened != 0L || width == 0 || height == 0) return
        opened = SystemClock.uptimeMillis()
        val (place, zoom) = fitted(scene.points.ifEmpty { listOf(58.5 to 6.0, 64.0 to 12.0) })
        web.loadUrl("https://www.google.com/maps/@?api=1&map_action=map&center=%.5f,%.5f&zoom=%d&layer=traffic".format(Locale.ROOT, place.first, place.second, zoom))
        postDelayed({ if (page?.pictures != true && !failed && web.url.orEmpty().startsWith("https://www.google.com/maps")) fail("The page of Google Maps shows no map. Google may have changed it.") }, 30_000)
    }

    private val free get() = Rect(sides.left, sides.top, width - sides.right, height - sides.bottom)

    /**
     * Slides Google's own bars and panels outside of our view, with its logo and credits at the lower edge of the free part.
     * The page keeps one size, because it changes its layout with its height.
     */
    private fun arrange() {
        if (width == 0 || height == 0) return
        val now = page
        val area = free
        val params = web.layoutParams as LayoutParams
        if (now == null || !now.ready) {
            params.leftMargin = area.left; params.topMargin = area.top; params.width = area.width(); params.height = area.height()
        } else {
            // From the covered left side to the right edge, so that the logo is in sight.
            val wide = width - area.left
            val beside = if (wide / density >= 600) PANEL else 0
            params.width = wide + (beside * density).toInt()
            params.height = height + ((if (beside > 0) BARS else BARS + SHEET) * density).toInt()
            params.leftMargin = width - (now.box[2] * density).toInt()
            params.topMargin = area.bottom - (now.box[3] * density).toInt() + (if (now.height - now.box[3] > 50) (6 * density).toInt() else 0)
        }
        web.clipBounds = if (now?.ready == true) Rect((now.box[0] * density).toInt(), 0, params.width, params.height) else null
        web.layoutParams = params
    }

    // ---- What we draw

    override fun show(scene: Scene, dark: Boolean) {
        this.scene = scene
        this.dark = dark
        setBackgroundColor(colours(dark).ground.toArgb())
        sendScene()
        open()
    }

    private fun call(js: String, answer: ((String) -> Unit)? = null) = web.evaluateJavascript("window.yabrp && yabrp.$js", answer)

    private fun sendScene() {
        val c = colours(dark)
        fun hex(color: androidx.compose.ui.graphics.Color) = "#%06x".format(color.toArgb() and 0xffffff)
        fun JsonObjectBuilder.points(points: List<Pair<Double, Double>>) = putJsonArray("points") { points.forEach { (lat, lon) -> addJsonArray { add(lat); add(lon) } } }
        val json = buildJsonObject {
            put("dark", dark)
            putJsonArray("lines") {
                fun line(points: List<Pair<Double, Double>>, color: String, wide: Int, dash: Int = 0) = addJsonObject {
                    points(points)
                    putJsonArray("strokes") {
                        addJsonObject { put("color", hex(c.routeEdge)); put("width", wide + 4) }
                        addJsonObject { put("color", color); put("width", wide); if (dash > 0) putJsonArray("dash") { add(1); add(dash) } }
                    }
                }
                scene.others.forEach { line(it, hex(c.muted), 4) }
                if (scene.rest.isNotEmpty()) line(scene.rest, hex(c.muted), 6)
                if (scene.parts.isNotEmpty()) for (odd in listOf(1, 0)) scene.parts.filterIndexed { i, _ -> i % 2 == odd }.forEach { line(it, hex(if (odd == 1) c.routeNext else c.route), if (odd == 1) 8 else 4) }
                else if (scene.road.isNotEmpty()) line(scene.road, hex(c.route), 6, if (scene.estimate) 11 else 0)
                scene.failed.forEach { line(it, hex(c.bad), 6) }
                scene.crossings.forEach { line(listOf(it.from, it.to), hex(c.route), 4, 9) }
            }
            putJsonArray("pins") {
                scene.flat().forEach { pin ->
                    val picture = pinBitmap(context, density, pin, c)
                    val png = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                    addJsonObject {
                        put("lat", pin.lat); put("lon", pin.lon); put("w", picture.width / density); put("h", picture.height / density)
                        put("png", Base64.encodeToString(png, Base64.NO_WRAP))
                    }
                }
            }
        }
        call("scene($json)")
    }

    override fun car(fix: Fix?, follow: Boolean) {
        val position = fix?.let { it.lat to it.lon }
        car = position
        if (following && !follow) aim = null
        following = follow
        sendCar()
        if (follow) fitted = null
        if (follow && position != null && SystemClock.uptimeMillis() - userAt > LEAVE_USER_MS) aim = Aim(position, FOLLOW_ZOOM)
    }

    private fun sendCar() {
        val c = colours(dark)
        call("car(" + (car?.let { (lat, lon) -> "{lat:$lat,lon:$lon,color:'#%06x',edge:'#%06x'}".format(c.charge.toArgb() and 0xffffff, c.panel.toArgb() and 0xffffff) } ?: "null") + ")")
    }

    // ---- Where the map is, and where it should be

    override fun cover(sides: Rect) {
        if (this.sides == sides) return
        this.sides = sides
        arrange()
    }

    private fun world(place: Pair<Double, Double>): Pair<Double, Double> {
        val s = sin(place.first / 180 * PI)
        return (place.second + 180) / 360 to 0.5 - ln((1 + s) / (1 - s)) / (4 * PI)
    }

    /** The middle of the places, and the closest whole zoom that shows them all. Google's page knows no other. */
    private fun fitted(points: List<Pair<Double, Double>>): Pair<Pair<Double, Double>, Int> {
        val (north, south) = points.maxOf { it.first } to points.minOf { it.first }
        val (east, west) = points.maxOf { it.second } to points.minOf { it.second }
        val (a, b) = world(north to west) to world(south to east)
        val wide = max(free.width() / density - 70, 100f)
        val high = max(free.height() / density - 60, 100f)
        val zoom = min(log2(wide / 256 / max(b.first - a.first, 1e-6)), log2(high / 256 / max(b.second - a.second, 1e-6)))
        return ((north + south) / 2 to (east + west) / 2) to floor(zoom).toInt().coerceIn(3, 11)
    }

    override fun fit(points: List<Pair<Double, Double>>) {
        if (points.isEmpty() || width == 0) return
        fitted = points
        val (place, zoom) = fitted(points)
        aim = Aim(place, zoom)
    }

    override fun pan(dx: Float, dy: Float) {
        if (page?.ready != true) return
        userAt = SystemClock.uptimeMillis()
        onMove()
        aim = null
        drag(dx, dy)
    }

    override fun zoom(factor: Float, x: Float, y: Float) {
        userAt = SystemClock.uptimeMillis()
        onMove()
        aim = null
        pinch(factor, if (x >= 0) PointF(x - web.left, y - web.top) else null)
    }

    override fun tap(x: Float, y: Float) {
        fingers = listOf(PointF(x - web.left, y - web.top))
        send(MotionEvent.ACTION_DOWN)
        postDelayed({ send(MotionEvent.ACTION_UP); fingers = emptyList() }, 60)
    }

    /** One step towards the aim, about 25 times a second. It looks where the map is and corrects, like a hand does. */
    private fun step() {
        val now = SystemClock.uptimeMillis()
        val page = page?.takeIf { it.ready && it.w > 0 } ?: return
        val still = now - max(pageAt, movedAt)
        if (zoomSteps != 0) {
            pinch(if (zoomSteps > 0) ZOOM_STEP else 1 / ZOOM_STEP, null)
            zoomSteps += if (zoomSteps > 0) -1 else 1
            return
        }
        val aim = aim
        // A finger that rests before it lifts throws nothing. While the map follows the car, one finger stays down.
        if (fingers.isNotEmpty() && now - movedAt > REST_MS && (fingers.size == 2 || aim == null || !following)) return lift()
        if (aim == null || touching) return
        // Pictures of another zoom, drawn larger or smaller, count as the zoom they stand for.
        val zoom = page.z + log2(page.w / 256)
        val level = zoom.roundToInt()
        if (fingers.isEmpty() && (still < SETTLE_MS || abs(zoom - level) > 0.02 && still < 1_500)) return // Now and then the page rests between two zooms.
        // Wait until the page has answered the last move.
        if (pageAt < movedAt && now - movedAt < 150) return
        val place = world(aim.place)
        val n = 2.0.pow(page.z)
        val x = (page.l + (place.first * n - page.x) * page.w) * density + web.left
        val y = (page.t + (place.second * n - page.y) * page.w) * density + web.top
        val dx = (free.exactCenterX() - x).toFloat()
        val dy = ((if (following) free.top + free.height() * 0.62f else free.exactCenterY()) - y).toFloat()
        val far = hypot(dx, dy)
        val levels = (aim.zoom ?: level) - level
        when {
            levels < 0 || far > 1.5f * max(width, height) && level > 3 -> pinchBy(if (levels < 0) levels else -1)
            far > (if (levels > 0) 30 else 3) * density -> {
                val part = if (far > 60 * density) 0.5f else 0.35f
                drag(dx * part, dy * part)
            }
            levels > 0 -> pinchBy(levels)
            !following -> this.aim = null
        }
    }

    /** One pinch does two zoom levels at most. */
    private fun pinchBy(levels: Int) {
        if (fingers.isNotEmpty()) { if (SystemClock.uptimeMillis() - movedAt > REST_MS) lift() }
        else zoomSteps = if (levels >= 2) 13 else if (levels <= -2) -12 else if (levels > 0) 8 else -8
    }

    private val steps = object : Runnable {
        override fun run() {
            step()
            postDelayed(this, 40)
        }
    }

    private var hidden = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!hidden) wake()
    }

    private fun wake() {
        web.onResume()
        post(steps)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(steps)
        web.onPause()
    }

    override fun seen(on: Boolean) {
        if (hidden != on) return
        hidden = !on
        removeCallbacks(steps)
        if (on && isAttachedToWindow) wake() else web.onPause()
    }

    // ---- Our own fingers. The car sends no touches, and only a touch moves the page without a new load.

    private var fingers = emptyList<PointF>()
    private var downAt = 0L
    private var movedAt = 0L
    private var zoomSteps = 0

    private fun send(action: Int) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downAt = now
        movedAt = now
        val ids = Array(fingers.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val places = Array(fingers.size) { i -> MotionEvent.PointerCoords().apply { x = fingers[i].x; y = fingers[i].y; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(downAt, now, action, fingers.size, ids, places, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        web.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun lift() {
        if (fingers.size == 2) {
            send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
            fingers = fingers.take(1)
        }
        if (fingers.isNotEmpty()) send(MotionEvent.ACTION_UP)
        fingers = emptyList()
    }

    /** The free part in pixels of the page, away from its edges. */
    private fun room() = free.apply { offset(-web.left, -web.top); inset(width() / 10, height() / 10) }

    private fun drag(dx: Float, dy: Float) {
        if (page?.ready != true) return
        val room = room()
        if (fingers.size == 2) lift()
        val next = fingers.firstOrNull()?.let { PointF(it.x + dx, it.y + dy) }
        if (next != null && !room.contains(next.x.toInt(), next.y.toInt())) {
            // At the edge the finger lifts, after a rest, and starts again on the other side.
            if (SystemClock.uptimeMillis() - movedAt > REST_MS) lift()
            return
        }
        if (next == null) {
            fingers = listOf(PointF(room.exactCenterX() - dx.coerceIn(-1f, 1f) * room.width() / 4, room.exactCenterY() - dy.coerceIn(-1f, 1f) * room.height() / 4))
            send(MotionEvent.ACTION_DOWN)
            // At once past the distance of a tap. A finger that rests here would be a long press, and Google opens a card for the place.
            val slop = START_DP * density / max(hypot(dx, dy), 1f)
            fingers = listOf(PointF(fingers[0].x + dx * slop, fingers[0].y + dy * slop))
            send(MotionEvent.ACTION_MOVE)
        } else {
            fingers = listOf(next)
            send(MotionEvent.ACTION_MOVE)
        }
    }

    private fun pinch(factor: Float, around: PointF?) {
        if (page?.ready != true) return
        if (fingers.size == 1) lift()
        if (fingers.isEmpty()) {
            val room = room()
            val middle = around ?: PointF(room.exactCenterX(), room.exactCenterY())
            val half = min(room.width(), room.height()) * if (factor > 1) 0.13f else 0.42f
            fingers = listOf(PointF(middle.x - half, middle.y))
            send(MotionEvent.ACTION_DOWN)
            fingers = fingers + PointF(middle.x + half, middle.y)
            send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
        }
        val middle = (fingers[0].x + fingers[1].x) / 2
        val half = (fingers[1].x - middle) * factor
        if (half < 20 * density / 2 || half > web.width) return
        fingers = listOf(PointF(middle - half, fingers[0].y), PointF(middle + half, fingers[0].y))
        send(MotionEvent.ACTION_MOVE)
    }

    // ---- The user's fingers. A tap goes to our labels and never to the page, or Google opens a card for a place.

    private var held: MotionEvent? = null
    private var touching = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (page?.ready != true && !touching) return super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lift()
                zoomSteps = 0
                aim = null
                touching = true
                held?.recycle()
                held = MotionEvent.obtain(event)
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                userAt = SystemClock.uptimeMillis()
                onMove()
                val down = held ?: return super.dispatchTouchEvent(event)
                held = null
                down.recycle()
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    call("hit(${(event.x - web.left) / density},${(event.y - web.top) / density})") { it.toIntOrNull()?.takeIf { i -> i >= 0 }?.let { i -> onTap?.invoke(i) } }
                }
                return true
            }
        }
        held?.let { down ->
            val slop = ViewConfiguration.get(context).scaledTouchSlop
            if (event.pointerCount < 2 && abs(event.x - down.x) < slop && abs(event.y - down.y) < slop) return true
            super.dispatchTouchEvent(down)
            down.recycle()
            held = null
        }
        return super.dispatchTouchEvent(event)
    }

    override fun close() {
        call("stats.moves !== undefined && JSON.stringify(yabrp.stats)") { Log.i(TAG, "Google's page: $it") }
        removeCallbacks(steps)
        web.destroy()
    }

    private companion object {
        /** Google's own parts, in pixels of the page, with some room: the bars at the top, the sheet at the bottom, the panel at the side. */
        const val BARS = 110
        const val SHEET = 240
        const val PANEL = 360
        const val ASKS = "Google asks something first. Answer it on the page."
        const val FOLLOW_ZOOM = 15
        const val REST_MS = 120L
        const val START_DP = 18f

        /** Two touches in a shorter time are a double tap. */
        const val SETTLE_MS = 350L

        /** After the user moved the map, it stays there for so long before it follows the car again. */
        const val LEAVE_USER_MS = 8_000L

        /** Google's page ignores the first 15 pixels of each finger, so a pinch is longer than its zoom. */
        const val ZOOM_STEP = 1.116f
    }
}

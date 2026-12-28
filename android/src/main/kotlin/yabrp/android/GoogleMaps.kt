package yabrp.android

import android.content.Context
import android.graphics.Rect
import androidx.compose.ui.graphics.toArgb
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.Dot
import com.google.android.gms.maps.model.Gap
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MapColorScheme
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.PolylineOptions

/** The route line and the labels of the stops. A tap gives the number of the stop. */
fun GoogleMap.show(context: Context, scene: Scene, density: Float, dark: Boolean, tap: ((Int) -> Unit)? = null) {
    clear()
    val c = colours(dark)
    setMapColorScheme(if (dark) MapColorScheme.DARK else MapColorScheme.LIGHT)
    uiSettings.isMapToolbarEnabled = false
    fun line(points: List<Pair<Double, Double>>, color: Int, width: Float, z: Float) =
        PolylineOptions().addAll(points.map { LatLng(it.first, it.second) }).color(color).width(width * density).zIndex(z)
    scene.others.forEach { addPolyline(line(it, c.muted.toArgb(), 5f, 0f)) }
    if (scene.later.isNotEmpty()) addPolyline(line(scene.later, (c.route.toArgb() and 0xFFFFFF) or (0x80 shl 24), 4f, 0.5f))
    if (scene.rest.isNotEmpty()) {
        addPolyline(line(scene.rest, c.routeEdge.toArgb(), 10f, 1f))
        addPolyline(line(scene.rest, c.muted.toArgb(), 6f, 2f))
    }
    if (scene.road.isNotEmpty()) {
        addPolyline(line(scene.road, c.routeEdge.toArgb(), 10f, 1f))
        if (scene.parts.isNotEmpty()) scene.parts.forEachIndexed { i, part -> addPolyline(if (i % 2 == 1) line(part, c.routeNext.toArgb(), 8f, 2f) else line(part, c.route.toArgb(), 4f, 2.5f)) }
        else addPolyline(line(scene.road, c.route.toArgb(), 6f, 2f).apply { if (scene.estimate) pattern(listOf(Dot(), Gap(8 * density))) })
        scene.failed.forEach { addPolyline(line(it, c.bad.toArgb(), 6f, 3f)) }
    }
    scene.crossings.forEach { sea ->
        val way = listOf(sea.from, sea.to)
        addPolyline(line(way, c.routeEdge.toArgb(), 8f, 4f))
        addPolyline(line(way, c.route.toArgb(), 4f, 5f).pattern(listOf(Dot(), Gap(6 * density))))
        addMarker(
            MarkerOptions().position(LatLng(sea.middle.first, sea.middle.second)).contentDescription("Ferry ${sea.name}").anchor(0.5f, 1f)
                .icon(BitmapDescriptorFactory.fromBitmap(pinBitmap(context, density, sea.pin, c))),
        )
    }
    scene.pins.forEachIndexed { i, pin ->
        addMarker(
            MarkerOptions().position(LatLng(pin.lat, pin.lon)).contentDescription("${pin.name}, ${pin.text}").anchor(0.5f, 1f).zIndex(if (pin.chosen) 1000f else i.toFloat())
                .icon(BitmapDescriptorFactory.fromBitmap(pinBitmap(context, density, pin, c))),
        )?.tag = i
    }
    setOnMarkerClickListener { marker -> (marker.tag as? Int)?.let { tap?.invoke(it) }; true }
}

/** Moves the camera so that everything fits into the part of the map that nothing covers. */
fun GoogleMap.fit(points: List<Pair<Double, Double>>, width: Int, height: Int, covered: Rect = Rect(), density: Float = 1f) {
    val wide = width - covered.left - covered.right
    val high = height - covered.top - covered.bottom
    if (points.isEmpty() || wide <= 0 || high <= 0) return
    setPadding(covered.left, covered.top, covered.right, covered.bottom)
    if (points.distinct().size == 1) return moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(points[0].first, points[0].second), 11f))
    val box = LatLngBounds.builder().apply { points.forEach { include(LatLng(it.first, it.second)) } }.build()
    moveCamera(CameraUpdateFactory.newLatLngBounds(box, wide, high, minOf((44 * density).toInt(), minOf(wide, high) / 4)))
}

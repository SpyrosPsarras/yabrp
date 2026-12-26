package yabrp.android

import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MapColorScheme
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.PolylineOptions
import yabrp.shared.plan.Plan

/** The route line and the numbered stops. */
fun GoogleMap.show(plan: Plan?, density: Float, dark: Boolean) {
    clear()
    setMapColorScheme(if (dark) MapColorScheme.DARK else MapColorScheme.LIGHT)
    uiSettings.isMapToolbarEnabled = false
    if (plan == null) return
    val line = decodePolyline(plan.polyline).map { LatLng(it.first, it.second) }
    addPolyline(PolylineOptions().addAll(line).color(ROUTE_COLOR).width(5 * density))
    stopLines(plan.stops).zip(plan.stops).forEach { (text, stop) ->
        addMarker(
            MarkerOptions().position(LatLng(stop.lat, stop.lon)).title(text.name).snippet(text.battery).anchor(0.5f, 0.5f)
                .icon(BitmapDescriptorFactory.fromBitmap(markerBitmap(density, text.marker, markerColor(stop)))),
        )
    }
}

/** Moves the camera so that the whole trip fits into a map of this size. */
fun GoogleMap.fit(plan: Plan?, width: Int, height: Int) {
    val points = decodePolyline(plan?.polyline.orEmpty()) + plan?.stops.orEmpty().map { it.lat to it.lon }
    if (points.isEmpty() || width <= 0 || height <= 0) return
    val box = LatLngBounds.builder().apply { points.forEach { include(LatLng(it.first, it.second)) } }.build()
    moveCamera(CameraUpdateFactory.newLatLngBounds(box, width, height, minOf(width, height) / 8))
}

package yabrp.server.planner

import yabrp.shared.geo.eastM
import yabrp.shared.geo.northM
import kotlin.math.atan2

/** 0 is north, 90 is east. */
internal fun headingDeg(from: LatLon, to: LatLon) = Math.toDegrees(atan2(eastM(from, to), northM(from, to)))

internal fun between(a: LatLon, b: LatLon, part: Double) = LatLon(a.lat + (b.lat - a.lat) * part, a.lon + (b.lon - a.lon) * part)

package yabrp.shared.api

import kotlinx.serialization.Serializable

/** A drive that the server followed: one plan and its replans. */
@Serializable
data class DriveSummary(
    /** The first plan of the drive. */
    val id: String,
    val from: String,
    val to: String,
    val startUtc: Double,
    val endUtc: Double,
    val metres: Double,
    val startPercent: Double,
    val endPercent: Double,
    /** What the plan in use expected at the end. */
    val endExpectedPercent: Double,
)

/** One point of a drive. [expectedPercent] is what the plan in use at that time expected there. */
@Serializable
data class DrivePoint(val utc: Double, val metres: Double, val percent: Double, val expectedPercent: Double, val live: Boolean)

@Serializable
data class DriveDetails(val drive: DriveSummary, val points: List<DrivePoint>)

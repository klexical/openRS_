package com.openrs.dash.data

import com.openrs.dash.can.CanDecoder
import androidx.compose.runtime.Immutable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

/** The two measurements accepted together for both the live chart and the session reach. */
@Immutable
@ConsistentCopyVisibility
data class GVector internal constructor(
    val lateral: Double, val longitudinal: Double,
    internal val receipt: FrameReceipt,
    internal val continuity: Any? = null,
) {
    internal val sampleMs: Long get() = (receipt.elapsedNanos ?: receipt.nanos)?.div(1_000_000L) ?: receipt.wallMs

    // A consumer can skip both a producer reset and intermediate valid vectors. Check both.
    internal fun follows(previous: GVector): Boolean =
        continuity === previous.continuity && receipt.pairsWith(previous.receipt)

    val magnitude: Double get() = hypot(lateral, longitudinal)
}

/** For real frames, each supplied clock must cover both axes. Awake time alone hides suspend. */
internal fun FrameReceipt.pairsWith(previous: FrameReceipt?): Boolean {
    if (previous == null) return false
    fun close(a: Long?, b: Long?) = if (a == null || b == null) a == b
        else a - b in 0L..BoostRule.LINK_FRESH_MS * 1_000_000L
    if (nanos == null && previous.nanos == null && elapsedNanos == null && previous.elapsedNanos == null)
        return wallMs - previous.wallMs in 0L..BoostRule.LINK_FRESH_MS
    return close(nanos, previous.nanos) && close(elapsedNanos, previous.elapsedNanos)
}

/**
 * How far a connection session has pushed the car in each direction of the G-force chart: the furthest combined g per
 * direction sector, the peak along each half-axis, the single largest combined reading, and the largest yaw rate and
 * steering angle each way. Part of [SessionMarks], so it is reset with the other peaks and survives a tab change.
 *
 * Signs follow the fields it reads, as the chart has always drawn them: lateral g and steering angle positive to the
 * right, longitudinal g positive under acceleration. The two g signs have no named source and are not confirmed on the
 * car (#689). Sector 0 is centred on "left"; sectors count anticlockwise as the chart is drawn (accel up), so
 * each axis runs through the middle of a sector and a straight-line reading does not flicker between two of them.
 */
@Immutable
data class GReach(
    val sectors: List<Float> = NO_REACH,
    val peakLeft: Float = 0f,
    val peakRight: Float = 0f,
    val peakAccel: Float = 0f,
    val peakBrake: Float = 0f,
    val peakCombined: Float = 0f,
    /** Where [peakCombined] was read. */
    val bestLat: Float = 0f,
    val bestLon: Float = 0f,
    val peakYaw: Float = 0f,
    val steerLeft: Float = 0f,
    val steerRight: Float = 0f,
) {
    internal fun afterFrame(vs: VehicleState, id: Int?): GReach {
        if (id == null) return updatedFrom(vs.lateralG, vs.longitudinalG, vs.yawRate, vs.steeringAngle)
        if (id == CanDecoder.ID_STEERING) return updatedFrom(0.0, 0.0, 0.0, vs.steeringAngle, false)
        val lateral = id == CanDecoder.ID_LAT_ACCEL
        if (!lateral && id != CanDecoder.ID_LONG_ACCEL) return this
        val paired = vs.controlReceipts.gVector != null
        return updatedFrom(if (lateral || paired) vs.lateralG else 0.0, if (!lateral || paired) vs.longitudinalG else 0.0,
            if (lateral) vs.yawRate else 0.0, 0.0, paired)
    }

    /** This reach after one reading; this same instance when nothing grew. */
    fun updatedFrom(lateralG: Double, longitudinalG: Double, yawRate: Double, steeringAngle: Double, paired: Boolean = true): GReach {
        val lat = lateralG.toFloat()
        val lon = longitudinalG.toFloat()
        if (!lat.isFinite() || !lon.isFinite()) return this
        val combined = if (paired) hypot(lat, lon) else 0f
        val yaw = abs(yawRate.toFloat()).takeIf { it.isFinite() } ?: 0f
        val steer = steeringAngle.toFloat().takeIf { it.isFinite() } ?: 0f
        val sector = sectorOf(lat, lon)
        val grows = combined >= REST_G && combined > sectors[sector]
        if (!grows && -lat <= peakLeft && lat <= peakRight && lon <= peakAccel && -lon <= peakBrake &&
            combined <= peakCombined && yaw <= peakYaw && -steer <= steerLeft && steer <= steerRight
        ) return this
        val best = combined > peakCombined
        return GReach(
            sectors = if (grows) sectors.toMutableList().also { it[sector] = combined } else sectors,
            peakLeft = max(peakLeft, -lat),
            peakRight = max(peakRight, lat),
            peakAccel = max(peakAccel, lon),
            peakBrake = max(peakBrake, -lon),
            peakCombined = max(peakCombined, combined),
            bestLat = if (best) lat else bestLat,
            bestLon = if (best) lon else bestLon,
            peakYaw = max(peakYaw, yaw),
            steerLeft = max(steerLeft, -steer),
            steerRight = max(steerRight, steer),
        )
    }

    companion object {
        const val SECTORS = 24

        /** Below this combined g a reading lights no sector: a parked car's sensor noise is not a direction. */
        const val REST_G = 0.03f

        private val NO_REACH: List<Float> = List(SECTORS) { 0f }

        /** The direction sector of a reading: 0 is centred on left, 6 on brake, 12 on right, 18 on accel. */
        fun sectorOf(lateralG: Float, longitudinalG: Float): Int {
            val turn = (atan2(longitudinalG, lateralG) + PI) / (2 * PI)       // 0 = left, anticlockwise, 0..1
            return floor(turn * SECTORS + 0.5).toInt().mod(SECTORS)
        }
    }
}

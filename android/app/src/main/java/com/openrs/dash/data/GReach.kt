package com.openrs.dash.data

import androidx.compose.runtime.Immutable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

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
    /** This reach after one reading; this same instance when nothing grew. */
    fun updatedFrom(lateralG: Double, longitudinalG: Double, yawRate: Double, steeringAngle: Double): GReach {
        val lat = lateralG.toFloat()
        val lon = longitudinalG.toFloat()
        if (!lat.isFinite() || !lon.isFinite()) return this
        val combined = hypot(lat, lon)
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

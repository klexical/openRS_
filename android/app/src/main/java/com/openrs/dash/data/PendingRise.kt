package com.openrs.dash.data

import androidx.compose.runtime.Immutable
import kotlin.math.round

/**
 * #251. The recording path waits for a second source report after a sudden rise from rest or idle.
 * Keep the preceding baseline through dissimilar jumps so one spike cannot legitimize the next.
 * Ordinary reports need no extra allocation. The live readings never change here.
 */
@Immutable
data class PendingRise(val baseline: Double, val report: ExtremeReceipt?) {
    /** A held value stays unconfirmed across a reset. Neither half of a pair may predate it. */
    fun reset() = PendingRise(baseline, null)

    companion object {
        internal fun speed(
            previous: VehicleState, kph: Double, ms: Long, nanos: Long?, elapsed: Long?, highSpeed: ExtremeReceipt?,
        ): PendingRise? {
            val r = previous.controlReceipts
            val old = r.speedRise
            val baseline = old?.baseline ?: previous.speedKph
            if (baseline >= PerformanceTimer.START_THRESHOLD_KPH || kph < 20.0) return null
            // Compare in the 0x130 wire unit. A difference of exactly 20.00 must qualify.
            if (round(kph * 100) - round(baseline * 100) < 2000) return null
            if (old == null && !within(200, r.speedReceiptMs, r.speedReceiptNanos, r.speedElapsedNanos, ms, nanos, elapsed)) return null
            // Crossing 320 can confirm the rise while the above-320 check still rejects the report.
            // Keep the rest reference until both checks accept the same speed.
            if (highSpeed?.confirmed == false) return PendingRise(baseline, highSpeed)
            return pending(old, baseline, kph, ms, nanos, elapsed, tolerance = 5.0)
        }

        internal fun rpm(previous: Double, r: ControlReceipts, rpm: Double, ms: Long, nanos: Long?, elapsed: Long?): PendingRise? {
            val old = r.rpmRise
            val baseline = old?.baseline ?: previous
            if (baseline !in 500.0..1200.0 || rpm - baseline < 1000.0) return null
            if (old == null && !within(100, r.baroReceiptMs, r.rpmReceiptNanos, r.rpmElapsedNanos, ms, nanos, elapsed)) return null
            return pending(old, baseline, rpm, ms, nanos, elapsed, tolerance = 200.0)
        }

        /** Prefer the suspend-aware receipt. Reports in the same buffer can trigger a check but cannot confirm it. */
        private fun within(
            limitMs: Long, lastMs: Long?, lastNanos: Long?, lastElapsed: Long?, ms: Long, nanos: Long?, elapsed: Long?,
        ): Boolean = when {
            lastMs == null -> false
            elapsed != null && lastElapsed != null -> elapsed - lastElapsed in 0L..limitMs * 1_000_000L
            nanos != null && lastNanos != null -> nanos - lastNanos in 0L..limitMs * 1_000_000L
            else -> ms - lastMs in 0L..limitMs
        }

        private fun pending(
            old: PendingRise?, baseline: Double, value: Double, ms: Long, nanos: Long?, elapsed: Long?, tolerance: Double,
        ): PendingRise? {
            val report = ExtremeReceipt.next(old?.report, value, ms, nanos, tolerance, elapsed)
            return if (report.confirmed) null else PendingRise(baseline, report)
        }
    }
}

package com.openrs.dash.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Live boost sweep window for the POWER tab chart (rc.6, #175) — the last [WINDOW_MS] of
 * fresh TIP decodes with the matching target and WGDC. In memory only; no recording needed.
 *
 * A sample is taken once per fresh `tipActualKpa` decode (own [FreshnessGate], so never a
 * held value and never from before the session). Target and WGDC ride along only if they
 * were themselves decoded within [PAIR_MAX_AGE_MS] — they are in the same fast PCM group,
 * so a stale one means its DID stopped answering. Fed by `LiveTelemetry.onObdReply`
 * OUTSIDE the state `update{}`, reset with the knock session log.
 */
object BoostSessionLog {

    const val WINDOW_MS = 90_000L
    const val PAIR_MAX_AGE_MS = 2_500L

    data class Sample(
        val tMs: Long,
        val rpm: Double,
        val actualKpa: Double,       // TIP actual, absolute
        val targetKpa: Double?,      // TIP desired, absolute; null = not fresh with this sample
        val wgdcPct: Double?,        // null = not fresh with this sample
        val baroKpa: Double? = null, // measured baro at the sample (#207); null = unknown → chart reads vs std atm
        val elapsedNanos: Long? = null,
    ) {
        /** The live marker includes the last permitted instant. The history window excludes it. */
        internal fun within(nowMs: Long, elapsedNow: Long?, limitMs: Long, inclusive: Boolean): Boolean {
            fun fits(age: Long, limit: Long) = age >= 0 && (age < limit || (inclusive && age == limit))
            if (!fits(nowMs - tMs, limitMs)) return false
            val received = elapsedNanos ?: return true
            val now = elapsedNow ?: android.os.SystemClock.elapsedRealtimeNanos()
            return fits(now - received, limitMs * 1_000_000)
        }
    }

    private var gate = FreshnessGate(0L)

    private val _samples = MutableStateFlow<List<Sample>>(emptyList())
    val samples: StateFlow<List<Sample>> = _samples.asStateFlow()

    @Synchronized
    fun reset(nowMs: Long = System.currentTimeMillis(), elapsedNanos: Long? = null) {
        gate = FreshnessGate(nowMs, elapsedNanos)
        _samples.value = emptyList()
    }

    /** Feed the immutable state captured with the TIP reply, before any queued merge. */
    @Synchronized
    fun onState(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null, merged: VehicleState = vs) {
        // Bound retained memory here. The chart also expires its window independently of OBD traffic.
        val kept = _samples.value.filter { it.within(nowMs, elapsedNow, WINDOW_MS, inclusive = false) }
        if (kept.size != _samples.value.size) _samples.value = kept
        val tipAt = BoostRule.tipSampleTime(vs, nowMs, elapsedNow) ?: return
        if (!gate.takeReceipt(BoostRule.TIP_TAG, vs, vs.controlReceipts.obdElapsedNanos)) return
        // < 50 kPa absolute can only be a bad decode (same gate as the POWER TIP cell)
        if (vs.tipActualKpa < 50.0) return
        // Several replies can be decoded against one snapshot while Main is busy. Take a
        // newly merged command only if it was decoded before this TIP, even in one buffer.
        val tipSeq = vs.decodeSeq[BoostRule.TIP_TAG]
        val elapsedAt = vs.controlReceipts.obdElapsedNanos
        fun paired(tag: String, read: (VehicleState) -> Double): Double? {
            val seq = merged.decodeSeq[tag]
            val earlier = seq != null && tipSeq != null && seq < tipSeq && seq > (vs.decodeSeq[tag] ?: 0L)
            val source = if (earlier) merged else vs
            val age = source.fieldAgeMs(tag, tipAt, elapsedAt) ?: return null
            return read(source).takeIf { age in 0L..PAIR_MAX_AGE_MS }
        }
        val sample = Sample(
            tMs = tipAt,
            rpm = vs.rpm,
            actualKpa = vs.tipActualKpa,
            targetKpa = paired("tipDesiredKpa") { it.tipDesiredKpa }?.takeIf { it >= 50.0 },
            wgdcPct = paired("wgdcDesired") { it.wgdcDesired }?.takeIf { it in 0.0..100.0 },
            baroKpa = BoostRule.baroKpa(vs, tipAt, elapsedAt),
            elapsedNanos = elapsedAt,
        )
        _samples.value = kept + sample
    }
}

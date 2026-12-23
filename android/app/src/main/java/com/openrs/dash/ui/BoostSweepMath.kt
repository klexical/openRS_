package com.openrs.dash.ui

import com.openrs.dash.data.BoostSessionLog

/**
 * Pure binning for [BoostSweepChart] (rc.6, #175) — the live window's samples averaged per
 * RPM bin, so a sweep reads as one line per channel across the rev range regardless of how
 * many pulls are in the window. Empty bins are null and draw as gaps.
 */
internal object BoostSweepMath {

    const val RPM_MIN = 1_500.0
    const val RPM_MAX = 7_000.0
    const val BIN_RPM = 250.0
    val BIN_COUNT = ((RPM_MAX - RPM_MIN) / BIN_RPM).toInt()

    /** Minimum Y span (kPa) so an idle-only window doesn't zoom into noise. */
    const val MIN_SPAN_KPA = 40.0

    data class Bin(
        val rpmMid: Double,
        val actualKpa: Double,
        val targetKpa: Double?,     // null = no fresh target in this bin
        val wgdcPct: Double?,       // null = no fresh WGDC in this bin
        val samples: Int
    )

    /** Bin index for [rpm], or null outside [RPM_MIN, RPM_MAX). */
    fun binIndex(rpm: Double): Int? =
        if (rpm < RPM_MIN || rpm >= RPM_MAX) null else ((rpm - RPM_MIN) / BIN_RPM).toInt()

    // Each sample carries its own reference. Applying the newest baro to the whole sweep
    // would move older points whenever pressure changes or 0x090 stops arriving.
    private fun reference(s: BoostSessionLog.Sample) = s.baroKpa ?: com.openrs.dash.data.BoostReading.STD_ATM_KPA
    fun actualGauge(s: BoostSessionLog.Sample) = s.actualKpa - reference(s)

    /** [BIN_COUNT] slots, ascending RPM; null where the window has no sample. */
    fun bins(samples: List<BoostSessionLog.Sample>): List<Bin?> {
        val grouped = samples.groupBy { binIndex(it.rpm) }
        return List(BIN_COUNT) { i ->
            val s = grouped[i] ?: return@List null
            Bin(
                rpmMid = RPM_MIN + (i + 0.5) * BIN_RPM,
                actualKpa = s.sumOf { actualGauge(it) } / s.size,
                targetKpa = s.mapNotNull { sample -> sample.targetKpa?.minus(reference(sample)) }.takeIf { it.isNotEmpty() }?.average(),
                wgdcPct = s.mapNotNull { it.wgdcPct }.takeIf { it.isNotEmpty() }?.average(),
                samples = s.size
            )
        }
    }

    /** Expire samples even when all OBD replies stop. Times refer to TIP receipt. */
    fun window(samples: List<BoostSessionLog.Sample>, nowMs: Long, elapsedNow: Long? = null) =
        samples.filter { it.within(nowMs, elapsedNow, BoostSessionLog.WINDOW_MS, inclusive = false) }

    fun marker(samples: List<BoostSessionLog.Sample>, nowMs: Long, elapsedNow: Long? = null) =
        samples.lastOrNull()?.takeIf {
            binIndex(it.rpm) != null && it.within(nowMs, elapsedNow, com.openrs.dash.data.BoostRule.TIP_FRESH_MS, inclusive = true)
        }

    /** Y range (gauge kPa) covering averages and the live dot, at least [MIN_SPAN_KPA] tall. */
    fun kpaRange(bins: List<Bin?>, latest: BoostSessionLog.Sample? = null): Pair<Double, Double> {
        val values = bins.filterNotNull().flatMap { listOfNotNull(it.actualKpa, it.targetKpa) } +
            listOfNotNull(latest?.let(::actualGauge))
        if (values.isEmpty()) return 0.0 to MIN_SPAN_KPA
        var lo = values.min()
        var hi = values.max()
        if (hi - lo < MIN_SPAN_KPA) {
            val mid = (hi + lo) / 2
            lo = mid - MIN_SPAN_KPA / 2
            hi = mid + MIN_SPAN_KPA / 2
        }
        return lo to hi
    }
}

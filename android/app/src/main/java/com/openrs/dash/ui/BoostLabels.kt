package com.openrs.dash.ui

import com.openrs.dash.data.BoostReading
import com.openrs.dash.data.BoostSession
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.DashCell

/**
 * The live pressure gauge's name (#207) — DRIVE, HUD, TRIP live readouts, Custom Dashboard: BOOST. They all show the one
 * reading [com.openrs.dash.data.BoostRule.gauge] gives (manifold boost / vacuum, [BoostSource.MANIFOLD]; "—" when CAN
 * 0x0F8 isn't fresh). Recorded views of older drives keep naming each source (TIP, or BOOST for CAN 0x0F8).
 */
object LiveBoostLabel {
    const val TITLE = "BOOST"
}

/**
 * The caption for a live gauge reading [r]: BOOST — also while it reads "—", so the caption never flips with freshness.
 * A TIP reading (only ever from an older rule) is captioned BOOST too.
 */
fun liveGaugeLabel(r: BoostReading): String =
    if (r.source == BoostSource.TIP_033E) LiveBoostLabel.TITLE else r.source.label

/**
 * A Custom Dashboard cell's caption, whatever label a saved layout carries: the pressure cell is the live gauge, BOOST ("TIP"
 * in rc.7); PCM 0x0304 is the charging target, CHG ("BATTERY" before #365).
 */
fun dashCellLabel(cell: DashCell): String = when (cell.fieldKey) {
    "boostKpa" -> LiveBoostLabel.TITLE
    "batteryVoltage" -> CHARGE_TARGET_LABEL   // a layout saved before #365 holds "BATTERY"
    else -> cell.label
}

/**
 * Peak caption for a boost hero (#207): the session peak of the source being shown — never another source's — in the
 * selected pressure unit. No reading → no peak claim. The hero's caption names the gauge ([liveGaugeLabel]).
 */
fun boostPeakCaption(r: BoostReading?, prefs: UserPrefs): String? {
    val src = r?.source?.takeIf { it != BoostSource.NONE } ?: return null
    val peak = BoostSession.peakKpa(src) ?: return null
    return "PEAK ${prefs.displayGauge(peak).first}"
}

/** The value alone, for the peak-hold flash. */
fun boostPeakValue(r: BoostReading?, prefs: UserPrefs): String? {
    val src = r?.source?.takeIf { it != BoostSource.NONE } ?: return null
    return BoostSession.peakKpa(src)?.let { prefs.displayGauge(it).first }
}

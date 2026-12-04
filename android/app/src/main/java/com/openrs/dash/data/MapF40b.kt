package com.openrs.dash.data

/**
 * Standard MAP, PCM DID 0xF40B (OBD PID 0x0B through the 22F4xx path), added for #271: TIP 0x033E's scale (/128 vs /131.07)
 * is settled by comparing TIP with an independent manifold pressure at wide-open throttle. One data byte, kPa absolute, so
 * the reading can't express more than 255 kPa: a value at the ceiling means "at least 255", not a measurement, and every
 * reader flags it ([isSaturated]). Held in [VehicleState.genericValues] under [TAG] with its own freshness stamp
 * (VehicleState is at the JVM slot ceiling, #199). The owner's car answers it (exports from nightly 20261120 on). It is the
 * vacuum side of boost ([BoostRule.manifoldGaugeKpa]); above outside air the boost comes from CAN 0x0F8 byte 5, because
 * this byte reaches its ceiling on a hard pull.
 */
object MapF40b {
    const val TAG = "mapKpa"
    /** The byte's ceiling: a reading here is saturated. */
    const val SATURATED_KPA = 255.0

    fun isSaturated(kpa: Double): Boolean = kpa >= SATURATED_KPA

    /** The current reading, or null before the first reply. Freshness is the caller's ([PolledFreshness] / [FreshnessGate]). */
    fun kpa(vs: VehicleState): Double? = vs.genericValues[TAG]

    /**
     * Whether the PCM poller sends MAP this batch: always (the boost rule's vacuum side needs it on DRIVE whether or not a
     * drive records; owner's decision "Boost and vacuum", which replaced #271's "only while recording"). MAP is in the fast
     * group whenever the engine runs (~1.5 s per cycle) and in the engine-off sweep.
     */
    fun pollActive(): Boolean = true

}

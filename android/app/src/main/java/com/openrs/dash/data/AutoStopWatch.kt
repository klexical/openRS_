package com.openrs.dash.data

/**
 * Watches for the engine stopping by itself at a standstill with start-stop switched on. The car's start-stop report
 * (0x2D8) is the switch only: on the one car checked, whose tune removes start-stop, the switch and its light still
 * flip with every press, so the report cannot show whether start-stop works. The engine can: it stops and runs again
 * while the car stands, with the ignition on.
 *
 * A **stop** is a standstill of at least [MIN_STAND_MS] (or any in which an auto-stop was read) that began with the engine running and kept the switch reported
 * on throughout; it is counted when it ends. An **auto-stop** is seen inside one when 0x090 reads the engine stopped for
 * at least [MIN_OFF_MS] and then running again, with 0x090 arriving all the while: the firmware's drive watch reads an
 * ignition-off the same way, as 0x090 silent for 10 s (`FRS_SS_OFF_GAP_MS`).
 *
 * Not checked on a car where start-stop runs: what an auto-stop looks like on CAN is the reading above, not a capture,
 * and a stall restarted in place would read the same. Each event goes to the logs with what was read, so an export shows
 * it. Many stops with no auto-stop are a count, never a verdict: the car has its own conditions for stopping the engine.
 * A standstill also ends when the switch's report goes unknown (0x2D8 no longer fresh): if a car pauses 0x2D8 while its
 * engine is auto-stopped, no auto-stop is seen there, and whether one does is not checked either (#799).
 *
 * Pure, clock passed in, one per connection, fed from the frame path.
 */
class AutoStopWatch {
    sealed class Event {
        /** A counted standstill of [standMs] with the switch on; [autoStops] seen inside it. */
        data class Stop(val standMs: Long, val autoStops: Int) : Event()
        /** The engine stopped for [offMs] and ran again, [intoStandMs] into the standstill; ignition readings seen meanwhile. */
        data class AutoStop(val offMs: Long, val intoStandMs: Long, val ignition: Set<Int>) : Event()
    }

    private var standSince = -1L
    private var offSince = -1L
    private var pendingSince = -1L
    private var autoStops = 0
    private val ignition = sortedSetOf<Int>()

    /** A new connection: a standstill under way is dropped, uncounted. */
    fun reset() {
        standSince = -1L
        offSince = -1L
        pendingSince = -1L
        autoStops = 0
        ignition.clear()
    }

    /**
     * One reading of the car at [nowMs]. [switchOn]: the car's fresh start-stop report, null = unknown. [speedKph] and
     * [rpm] with the age of their last frames; a null age = no frame on this connection.
     */
    fun onSample(nowMs: Long, switchOn: Boolean?, speedKph: Double, speedAgeMs: Long?, rpm: Double, rpmAgeMs: Long?,
                 ignitionStatus: Int, pendingSpeed: Boolean = false, pendingRpm: Boolean = false): List<Event> {
        val known = speedAgeMs != null && speedAgeMs in 0L..FRESH_MS && rpmAgeMs != null && rpmAgeMs in 0L..SILENT_MS
        // #251: neither a jump nor another frame carrying it can end a stand. A valid
        // departure still counts at its own time even when RPM is awaiting confirmation.
        if (pendingSince >= 0 && nowMs - pendingSince !in 0L..FRESH_MS) reset()
        val standing = known && speedKph < STAND_KPH
        if (known && switchOn == true && (pendingSpeed || (standing && pendingRpm))) {
            if (standSince >= 0 && pendingSince < 0) pendingSince = nowMs
            // A restart with uncertain speed does not prove an auto-stop in place. Close
            // that interval now so a later speed report cannot extend the engine-off time.
            if (!pendingRpm && rpmAgeMs!! <= FRESH_MS && rpm >= RUN_RPM) offSince = -1L
            return emptyList()
        }
        pendingSince = -1L
        if (standSince < 0) {
            if (standing && switchOn == true && rpm >= RUN_RPM && rpmAgeMs!! <= FRESH_MS) {
                standSince = nowMs; offSince = -1L; autoStops = 0; ignition.clear()
            }
            return emptyList()
        }
        // 0x090 silent or the speed unknown: the ignition went off or the link is failing, not a stop at a light
        if (!known) { reset(); return emptyList() }
        val out = ArrayList<Event>(2)
        if (standing && switchOn == true) {
            if (ignitionStatus >= 0) ignition += ignitionStatus
            val fresh = rpmAgeMs!! <= FRESH_MS
            if (fresh && rpm < STOPPED_RPM) { if (offSince < 0) offSince = nowMs }
            else if (fresh && rpm >= RUN_RPM && offSince >= 0) {
                if (nowMs - offSince >= MIN_OFF_MS) {
                    autoStops++
                    out += Event.AutoStop(nowMs - offSince, offSince - standSince, ignition.toSet())
                }
                offSince = -1L
            }
            return out
        }
        // Moving off, or the switch no longer reads on: the standstill ends here
        val stood = nowMs - standSince
        // A standstill in which the engine stopped and ran again is counted whatever its length: the totals stay one story
        if (stood >= MIN_STAND_MS || autoStops > 0) out += Event.Stop(stood, autoStops)
        reset()
        return out
    }

    companion object {
        const val STAND_KPH = 0.5
        /** Running: above cranking speed, the firmware's `FRS_SS_RUN_RPM`. */
        const val RUN_RPM = 400.0
        const val STOPPED_RPM = 50.0
        /** A chosen value: shorter standstills (a rolling stop, a parking move) are not counted. */
        const val MIN_STAND_MS = 5_000L
        /** A chosen value: one low reading between two running ones is not a stopped engine. */
        const val MIN_OFF_MS = 1_000L
        /** A reading is the car's while its frame is at most this old (stamps are written at most once a second). */
        const val FRESH_MS = 3_000L
        /** 0x090 silent this long = ignition off, the firmware's `FRS_SS_OFF_GAP_MS`. */
        const val SILENT_MS = 10_000L
    }
}

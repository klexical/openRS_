package com.openrs.dash.data

/**
 * Knock event capture (rc.5, #186 / #187) — pure so per-cylinder behaviour is testable.
 *
 * Legacy research events use the threshold [KnockEventEntity.KNOCK_MIN_DEG] after
 * ObdResponseParser divides the signed 0x03EC–EE word by −512. The sign, units and
 * cylinder assignments of all three are unverified on the Focus RS. PCM 0x03EF is
 * unidentified and never generates an event (#222, Pcm03EfUnidentifiedTest).
 */
object KnockCapture {

    /** Freshness tags for ignCorrCyl1..3, index 0 = cylinder 1. */
    val KR_TAGS = listOf("ignCorrCyl1", "ignCorrCyl2", "ignCorrCyl3")

    fun krFor(vs: VehicleState, cylinder: Int): Double = when (cylinder) {
        1 -> vs.ignCorrCyl1
        2 -> vs.ignCorrCyl2
        3 -> vs.ignCorrCyl3
        else -> 0.0
    }

    /**
     * Consumes fresh KR stamps from [gate] (each cylinder's stamp is consumed whether or
     * not it shows retard, so a clean reading isn't re-examined next sample).
     */
    fun eventsFrom(
        vs: VehicleState,
        gate: FreshnessGate,
        driveId: Long,
        now: Long,
        lat: Double?,
        lng: Double?,
        elapsedNow: Long? = null,
    ): List<KnockEventEntity> {
        var out: MutableList<KnockEventEntity>? = null
        val boost = BoostSession.read(vs, now, elapsedNow)   // #207: the reading and its source, or none
        // The research event survives a gap in motion data. Its context uses the fix's two clocks.
        val rpm = vs.rpmForHistory(now, elapsedNow)
        val speed = DriveState.freshSpeedKph(vs, now, elapsedNow)
        for (cyl in 1..KR_TAGS.size) {
            if (!gate.takeIfCurrent(KR_TAGS[cyl - 1], vs, now, elapsedNow)) continue     // N1: a decode older than its budget is no event
            val kr = krFor(vs, cyl)
            if (kr < KnockEventEntity.KNOCK_MIN_DEG) continue
            val list = out ?: ArrayList<KnockEventEntity>(4).also { out = it }
            list += KnockEventEntity(
                driveId     = driveId,
                timestamp   = now,
                krDeg       = kr,
                rpm         = rpm?.toInt() ?: -1,
                boostPsi    = boost.psi ?: 0.0,
                boostSource = boost.source.name,
                iatC        = vs.intakeTempC,
                throttlePct = vs.throttleOrPedalPct,
                gearEst     = if (rpm != null && speed != null) vs.derivedGear else 0,
                lat         = lat,
                lng         = lng,
                cylinder    = cyl
            )
        }
        return out ?: emptyList()
    }
}

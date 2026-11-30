package com.openrs.dash.data

/**
 * Knock event capture (rc.5, #186 / #187) — pure so per-cylinder behaviour is testable.
 *
 * One [KnockEventEntity] per cylinder whose KR value was freshly polled (per the drive's
 * [FreshnessGate]) and shows at least [KnockEventEntity.KNOCK_MIN_DEG] of retard.
 * Sign convention: retard is POSITIVE (ObdResponseParser 0x03EC–EE use raw / −512).
 *
 * KR cyl 2–3 DIDs (0x03ED–EE) are unverified on this car; if the PCM NRCs them the
 * poller suppresses them and their tags simply never turn fresh. PCM 0x03EF is not identified
 * and is never a knock cylinder (#222, Pcm03EfUnidentifiedTest).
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
        lng: Double?
    ): List<KnockEventEntity> {
        var out: MutableList<KnockEventEntity>? = null
        val boost = BoostSession.read(vs, now)   // #207: the reading and its source, or none
        for (cyl in KR_TAGS.indices.map { it + 1 }) {
            if (!gate.takeIfCurrent(KR_TAGS[cyl - 1], vs, now)) continue     // N1: a decode older than its budget is no event
            val kr = krFor(vs, cyl)
            if (kr < KnockEventEntity.KNOCK_MIN_DEG) continue
            val list = out ?: ArrayList<KnockEventEntity>(4).also { out = it }
            list += KnockEventEntity(
                driveId     = driveId,
                timestamp   = now,
                krDeg       = kr,
                rpm         = vs.rpm.toInt(),
                boostPsi    = boost.psi ?: 0.0,
                boostSource = boost.source.name,
                iatC        = vs.intakeTempC,
                throttlePct = vs.throttleOrPedalPct,
                gearEst     = vs.derivedGear,
                lat         = lat,
                lng         = lng,
                cylinder    = cyl
            )
        }
        return out ?: emptyList()
    }
}

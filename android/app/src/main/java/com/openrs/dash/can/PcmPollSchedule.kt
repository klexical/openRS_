package com.openrs.dash.can

/**
 * PCM Mode 22 poll schedule (rc.5, #184).
 *
 * Engine running: every cycle sends the whole fast group (TIP actual/desired, WGDC, KR1–3, 0x03EF)
 * followed by ONE slow DID, rotating through the slow list. At 150 ms gaps that is
 * ~1.2 s per cycle — fast DIDs refresh at ~0.8 Hz, each slow DID every ~24 s (before reply time).
 * MAP 0xF40B (#271) joins the fast group only while a drive is recording, not paused (~1.35 s per cycle, slow DIDs every
 * ~27 s); otherwise it isn't sent. The caller passes that state for every batch ([mapPoll]).
 *
 * Engine off: the pre-rc.5 behaviour — full sweep of every DID, then a 30 s idle.
 *
 * Pure so the ordering can be unit-tested; [SlcanConnection] stays the single PCM
 * sender because NRC attribution relies on `lastSentPcmDid`.
 */
object PcmPollSchedule {

    data class Batch(
        val queries: List<String>,
        val gapMs: Long,
        val idleAfterMs: Long,
        val nextSlowIndex: Int
    )

    /**
     * One batch while a drive records, engine running: the fast group with MAP (#271), then one slow DID, at the fast gap
     * (1.35 s). A missed reply makes a fast DID's interval two of these; [com.openrs.dash.data.BoostRule.TIP_FRESH_MS]
     * is stated from it (#357).
     */
    fun recordingBatchMs(): Long = nextBatch(slowIndex = 0, engineRunning = true, mapPoll = true).let { it.queries.size * it.gapMs }

    fun nextBatch(
        slowIndex: Int,
        engineRunning: Boolean,
        mapPoll: Boolean = false,
        fast: List<String> = ObdConstants.pcmFastQueries(mapPoll),
        slow: List<String> = ObdConstants.PCM_SLOW_QUERIES
    ): Batch {
        if (!engineRunning || slow.isEmpty()) {
            return Batch(
                queries = fast + slow,
                gapMs = ObdConstants.PCM_QUERY_GAP_MS,
                idleAfterMs = ObdConstants.PCM_POLL_INTERVAL_MS,
                nextSlowIndex = slowIndex
            )
        }
        val i = Math.floorMod(slowIndex, slow.size)
        return Batch(
            queries = fast + slow[i],
            gapMs = ObdConstants.PCM_FAST_GAP_MS,
            idleAfterMs = 0L,
            nextSlowIndex = (i + 1) % slow.size
        )
    }
}

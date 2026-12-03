package com.openrs.dash.can

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay

/**
 * PCM Mode 22 poll schedule (rc.5, #184).
 *
 * Engine running: every cycle sends the whole fast group (TIP actual/desired, WGDC, KR1–4), TIP a second time (below)
 * and ONE slow DID, rotating through the slow list. At 150 ms gaps that is ~1.35 s per cycle — fast DIDs refresh at
 * ~0.74 Hz, each slow DID every ~27 s (before reply time). MAP 0xF40B (#271) joins the fast group only while a drive is
 * recording, not paused (~1.5 s per cycle, slow DIDs every ~30 s); otherwise it isn't sent. The caller passes that state
 * for every batch ([mapPoll]).
 *
 * Engine running, TIP actual 0x033E is sent twice per batch (#736): first, and again before the middle of the batch
 * ([tipTwice]). Over Bluetooth about 29 % of TIP requests went unanswered, in runs of two or three, and with TIP once per
 * batch a run of two made a 4 s gap; twice per batch, three missed TIP replies in a row still fit inside
 * [com.openrs.dash.data.BoostRule.TIP_FRESH_MS]. It costs one 150 ms slot per batch (1.35 s, 1.5 s while recording).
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
     * One batch while a drive records, engine running: the fast group with MAP (#271) and TIP's second request (#736),
     * then one slow DID, at the fast gap (1.5 s). [com.openrs.dash.data.BoostRule.TIP_FRESH_MS] is stated from it (#357):
     * two batches hold four TIP intervals, so three missed TIP replies in a row.
     */
    fun recordingBatchMs(): Long = nextBatch(slowIndex = 0, engineRunning = true, mapPoll = true).let { it.queries.size * it.gapMs }

    /**
     * Waits before the first batch on a new connection (#358). A fixed [ObdConstants.PCM_INITIAL_DELAY_MS] (20 s) meant a
     * drive resuming after a lost link, engine running, had no TIP, TIP desired, wastegate, knock or MAP replies for 20 s.
     * Now: at least [ObdConstants.PCM_RUNNING_START_MS], then the first batch as soon as [engineRunning] is true and the
     * firmware probe has settled ([probeSettled]: an `OPENRS:` reply recognized, or the 13 s give-up verdict), checked
     * every [START_CHECK_MS]; at the latest [ObdConstants.PCM_INITIAL_DELAY_MS] (the engine-off sweep, as before). Waiting
     * for the probe keeps the fast group's 150 ms traffic out of the probe windows, so it can't delay a reply past the
     * give-up and leave openRS_ firmware read as stock (car controls view-only) — no PCM request was written during the
     * probe before #358 either. Stock firmware never replies, so the fast group then starts at the give-up (13 s).
     */
    suspend fun awaitFirstBatch(probeSettled: Deferred<*>, engineRunning: () -> Boolean) {
        delay(ObdConstants.PCM_RUNNING_START_MS)
        var waited = ObdConstants.PCM_RUNNING_START_MS
        while (waited < ObdConstants.PCM_INITIAL_DELAY_MS && !(engineRunning() && probeSettled.isCompleted)) {
            val step = minOf(START_CHECK_MS, ObdConstants.PCM_INITIAL_DELAY_MS - waited)
            delay(step)
            waited += step
        }
    }

    private const val START_CHECK_MS = 250L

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
            queries = tipTwice(fast) + slow[i],
            gapMs = ObdConstants.PCM_FAST_GAP_MS,
            idleAfterMs = 0L,
            nextSlowIndex = (i + 1) % slow.size
        )
    }

    /**
     * [fast] with TIP actual asked a second time (#736), at index (size + 2) / 2: before KR2 in both fast groups, so TIP's
     * two intervals in a batch are 4 and 5 slots (0.6 / 0.75 s), or 5 and 5 while recording (0.75 / 0.75 s). The DID set
     * is unchanged; a group without TIP is returned as it is.
     */
    fun tipTwice(fast: List<String>): List<String> {
        if (ObdConstants.PCM_QUERY_TIP_ACTUAL !in fast || fast.size < 2) return fast
        val at = (fast.size + 2) / 2
        return fast.subList(0, at) + ObdConstants.PCM_QUERY_TIP_ACTUAL + fast.subList(at, fast.size)
    }
}

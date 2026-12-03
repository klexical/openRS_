package com.openrs.dash.diagnostics

import com.openrs.dash.can.RawReply
import com.openrs.dash.data.DtcScanResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * The research run (#708): a fault-code scan, read-only questions to every module of a plan ([ResearchPlan]), and a
 * fault-code scan again, so a code that appeared during the run is named. The owner's rules: Mode 22 reads only, one
 * at a time, only while the car stands still (it does not start unless the speed is a current zero, and ends when the
 * car moves or its speed is no longer known), a stop that takes effect before the next question, and everything asked and answered in the export (each
 * module's reads are a DID-prober session, [DiagnosticLogger.recordProbeSession]; each request a `# TX` line).
 *
 * It owns no connection and no UI: [Io] is the service's read, scan and speed. One instance per process ([shared]),
 * so a run outlives the screen that started it.
 */
class ResearchRun(private val clock: () -> Long = System::currentTimeMillis) {

    enum class Phase { IDLE, SCAN_BEFORE, MODULES, SCAN_AFTER, DONE }

    /**
     * How a run ended. MOVED: the car moved; SPEED_UNKNOWN: no current speed reading any more. After either nothing
     * more was asked, the closing scan included.
     */
    enum class End { COMPLETE, STOPPED, MOVED, SPEED_UNKNOWN, FAILED }

    enum class Status { WAITING, READING, DONE, NO_ANSWER }

    /** Why a run did not start. */
    enum class Refusal(val text: String) {
        RUNNING("A research run is already running"),
        NO_LINK("Connect to the car first"),
        DEMO("Not available in demo mode"),
        SCANNING("Wait for the fault-code scan to finish"),
        SPEED_UNKNOWN("The car's speed is not known yet"),
        MOVING("Only while the car is parked"),
    }

    data class TargetState(
        val target: ResearchTarget,
        val status: Status = Status.WAITING,
        val asked: Int = 0,
        /** Positive replies. */
        val found: Int = 0,
        /** Negative replies (the module is there and said no). */
        val refused: Int = 0,
        val silent: Int = 0,
    )

    data class State(
        val phase: Phase = Phase.IDLE,
        val depth: ResearchDepth = ResearchDepth.QUICK,
        val targets: List<TargetState> = emptyList(),
        val end: End? = null,
        /** The failure's reason, sanitized ([LogText]); null otherwise. */
        val detail: String? = null,
        /** Codes the closing scan found that the opening scan did not; null when either scan gave no result. */
        val newCodes: List<String>? = null,
        val startedAtMs: Long = 0L,
        /** The diagnostic session the run's records belong to: a later session's export no longer holds them. */
        val sessionStartMs: Long = 0L,
    ) {
        val running: Boolean get() = phase != Phase.IDLE && phase != Phase.DONE
        val asked: Int get() = targets.sumOf { it.asked }
        /** Reads still planned: a module waiting or being read counts in full, one that gave no answer not at all. */
        val remaining: Int get() = targets.sumOf {
            when (it.status) {
                Status.WAITING, Status.READING -> (it.target.dids.size - it.asked).coerceAtLeast(0)
                else -> 0
            }
        }
    }

    class Io(
        val sendRawQuery: suspend (responseId: Int, frame: String, timeoutMs: Long) -> RawReply?,
        /** One fault-code scan, published as the session's record; null when it gave no result. */
        val scanFaultCodes: suspend () -> DtcScanResult?,
        /** True = a current speed of zero, false = moving, null = no current speed. */
        val stationary: () -> Boolean?,
        val sessionStartMs: () -> Long = { DiagnosticLogger.sessionStartMs },
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    @Volatile private var stopRequested = false

    /** Takes effect before the next question; the closing fault-code scan still runs. */
    fun requestStop() { stopRequested = true }

    /**
     * Claims the run, or says why not. A claimed run must be followed by [run]. Checked here and not only on the
     * screen: the service is the one that starts it.
     */
    @Synchronized fun claim(depth: ResearchDepth, targets: List<ResearchTarget>, connected: Boolean, demo: Boolean,
                            scanning: Boolean, stationary: Boolean?): Refusal? {
        val refusal = refusal(_state.value.running, connected, demo, scanning, stationary)
        if (refusal != null) return refusal
        stopRequested = false
        _state.value = State(Phase.SCAN_BEFORE, depth, targets.map { TargetState(it) }, startedAtMs = clock())
        return null
    }

    /** Runs a claimed run to its end. Never throws except for cancellation, which ends it as a failure first. */
    suspend fun run(io: Io) {
        _state.update { it.copy(sessionStartMs = io.sessionStartMs()) }
        DiagnosticLogger.event("RESEARCH", "run started: ${_state.value.depth}, ${_state.value.targets.size} module addresses, " +
            "${_state.value.targets.sumOf { it.target.dids.size }} reads planned")
        var end = End.COMPLETE
        var detail: String? = null
        var before: DtcScanResult? = null
        try {
            before = scan(io)
            _state.update { it.copy(phase = Phase.MODULES) }
            for (index in _state.value.targets.indices) {
                val stop = stopReason(io)
                if (stop != null) { end = stop; break }
                when (val result = ask(index, io)) {
                    is DidProbeEnd.Failed -> { end = End.FAILED; detail = result.reason }
                    DidProbeEnd.Stopped -> end = stopReason(io) ?: End.STOPPED
                    DidProbeEnd.Complete -> {}
                }
                if (end != End.COMPLETE) break
            }
            // The closing scan is the run's check on itself, so a stop still gets it; a car that moved, a speed that is
            // no longer known, or a link that failed, gets no further request. The speed is read once more here: the
            // last read's check is one read old
            if (end == End.COMPLETE || end == End.STOPPED) speedEnd(io)?.let { end = it }
            var newCodes: List<String>? = null
            if (end == End.COMPLETE || end == End.STOPPED) {
                _state.update { it.copy(phase = Phase.SCAN_AFTER) }
                val after = scan(io)
                newCodes = newCodes(before, after)
            }
            finish(end, detail, newCodes)
        } catch (e: CancellationException) {
            finish(End.FAILED, "cancelled", null)
            throw e
        } catch (e: Exception) {
            finish(End.FAILED, LogText.sanitizeReason(e), null)
        }
    }

    private suspend fun scan(io: Io): DtcScanResult? = try {
        io.scanFaultCodes()
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun stopReason(io: Io): End? = speedEnd(io) ?: if (stopRequested) End.STOPPED else null

    /** Anything but a current zero ends the run: the start's own condition, held for every read. */
    private fun speedEnd(io: Io): End? = when (io.stationary()) {
        true -> null
        false -> End.MOVED
        null -> End.SPEED_UNKNOWN
    }

    /** One module: its identification read, and the rest only if it is known to answer or just did. */
    private suspend fun ask(index: Int, io: Io): DidProbeEnd {
        val target = _state.value.targets[index].target
        update(index) { it.copy(status = Status.READING) }
        var identAnswered = false
        val ident = probe(index, target, "${target.exportLabel}_ident", target.dids.take(1), io) { identAnswered = identAnswered || it }
        if (ident != DidProbeEnd.Complete) return ident
        if (target.firstContact && !identAnswered) {
            update(index) { it.copy(status = Status.NO_ANSWER) }
            return DidProbeEnd.Complete
        }
        val rest = target.dids.drop(1)
        val end = if (rest.isEmpty()) DidProbeEnd.Complete else probe(index, target, target.exportLabel, rest, io) {}
        if (end == DidProbeEnd.Complete) update(index) { it.copy(status = Status.DONE) }
        return end
    }

    private suspend fun probe(index: Int, target: ResearchTarget, label: String, dids: List<Int>, io: Io,
                              answered: (Boolean) -> Unit): DidProbeEnd =
        runDidProbeScan(label, target.requestId, target.responseId, dids, io.sendRawQuery,
            stopRequested = { stopReason(io) != null },
            onResult = { r ->
                val positive = r.status == "FOUND"
                val negative = r.status == "NRC" || r.status == PROBE_NRC_AMBIGUOUS
                answered(positive || negative)
                update(index) {
                    it.copy(asked = it.asked + 1, found = it.found + if (positive) 1 else 0,
                        refused = it.refused + if (negative) 1 else 0, silent = it.silent + if (!positive && !negative) 1 else 0)
                }
            })

    private fun update(index: Int, change: (TargetState) -> TargetState) = _state.update { s ->
        s.copy(targets = s.targets.mapIndexed { i, t -> if (i == index) change(t) else t })
    }

    private fun finish(end: End, detail: String?, newCodes: List<String>?) {
        _state.update { it.copy(phase = Phase.DONE, end = end, detail = detail, newCodes = newCodes) }
        val s = _state.value
        DiagnosticLogger.event("RESEARCH", "run ended: $end, ${s.asked} reads, ${s.targets.sumOf { it.found }} answered, " +
            "${s.targets.sumOf { it.refused }} refused, ${s.targets.sumOf { it.silent }} silent" +
            (newCodes?.let { ", ${it.size} new fault codes" } ?: ", fault codes not compared"))
    }

    companion object {
        /** The process's one run. */
        val shared = ResearchRun()

        fun refusal(running: Boolean, connected: Boolean, demo: Boolean, scanning: Boolean, stationary: Boolean?): Refusal? = when {
            running -> Refusal.RUNNING
            demo -> Refusal.DEMO
            !connected -> Refusal.NO_LINK
            scanning -> Refusal.SCANNING
            stationary == null -> Refusal.SPEED_UNKNOWN
            stationary == false -> Refusal.MOVING
            else -> null
        }

        /** Codes in [after] that [before] did not hold, as "MODULE CODE"; null when either scan gave no result. */
        fun newCodes(before: DtcScanResult?, after: DtcScanResult?): List<String>? {
            if (before == null || after == null) return null
            val had = before.codes.map { it.module to it.code }.toSet()
            return after.codes.filter { (it.module to it.code) !in had }.map { "${it.module} ${it.code}" }.distinct()
        }
    }
}

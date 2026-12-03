package com.openrs.dash.data

import com.openrs.dash.demo.DemoMode
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.EventLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * What [AutoStopWatch] has seen, kept across sessions: the stops counted with start-stop switched on and the engine
 * auto-stops seen in them. GARAGE's start-stop tile shows the two totals. Every event is written to the event log
 * (`ss.stop`, `ss.autostop`) and to the session events with the totals after it, so an export shows each one and the
 * count the tile showed. Nothing is counted or written in demo mode.
 * The totals are the car's history, not a log: nothing resets them, "Clear saved logs" included.
 */
object AutoStopRecord {
    data class Totals(val stops: Int = 0, val autoStops: Int = 0)

    private val state = MutableStateFlow(Totals())
    private var loaded = false

    /** The totals; read from where they are kept on first use (never at launch: no disk read on the opening path). */
    val totals: StateFlow<Totals> get() { ensureLoaded(); return state }

    /** Where the totals are kept across launches; set once by the application. */
    @Volatile var load: () -> Totals = { Totals() }
    @Volatile var save: (Totals) -> Unit = {}

    @Synchronized private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        state.value = runCatching(load).getOrDefault(Totals())
    }

    /** Tests: forget what was loaded and counted. */
    @Synchronized internal fun resetForTest() { loaded = false; state.value = Totals(); load = { Totals() }; save = {} }

    fun onEvent(e: AutoStopWatch.Event) {
        if (DemoMode.isActive) return
        ensureLoaded()
        val now = when (e) {
            is AutoStopWatch.Event.Stop -> state.value.copy(stops = state.value.stops + 1)
            is AutoStopWatch.Event.AutoStop -> state.value.copy(autoStops = state.value.autoStops + 1)
        }
        state.value = now
        save(now)
        when (e) {
            is AutoStopWatch.Event.Stop -> {
                EventLog.emit("ss.stop") {
                    put("standMs", e.standMs).put("autoStops", e.autoStops.toLong()).put("stops", now.stops.toLong()).put("autoStopsTotal", now.autoStops.toLong())
                }
                DiagnosticLogger.event("SS_STOP", "stood ${seconds(e.standMs)} s with the start-stop switch on, " +
                    "engine auto-stops in it: ${e.autoStops}. Totals: ${now.stops} stops, ${now.autoStops} auto-stops")
            }
            is AutoStopWatch.Event.AutoStop -> {
                EventLog.emit("ss.autostop") {
                    put("offMs", e.offMs).put("intoStandMs", e.intoStandMs).put("ignition", e.ignition.joinToString(","))
                        .put("autoStopsTotal", now.autoStops.toLong())
                }
                DiagnosticLogger.event("SS_AUTOSTOP", "engine stopped ${seconds(e.offMs)} s and ran again, " +
                    "${seconds(e.intoStandMs)} s into a standstill with the switch on (ignition readings: " +
                    "${e.ignition.joinToString(",").ifEmpty { "none" }}). Totals: ${now.stops} stops, ${now.autoStops} auto-stops")
            }
        }
    }

    private fun seconds(ms: Long) = String.format(Locale.US, "%.1f", ms / 1000.0)
}

package com.openrs.dash

import com.openrs.dash.demo.DemoMode
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.EventLog
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/**
 * A diagnostic session with its event log (#252) in a temporary folder, on a session clock the test moves. Made-up times
 * only: [START] is no real moment of any drive.
 */
internal class EventLogHarness(
    /** The diagnostics folder: the app's `filesDir/diagnostics`, which an export reads. */
    val dir: File = Files.createTempDirectory("event-log").toFile(),
) {
    /** The session clock, which is the wall clock in production. */
    var nowMs = START

    fun start(header: EventLog.Header? = HEADER) {
        DiagnosticLogger.sessionClock = { nowMs }
        DiagnosticLogger.sessionStart("test", 0, prefs = null, logDir = dir, eventHeader = header)
    }

    fun file(n: Int) = File(dir, "${EventLog.DIR}/session_$n.jsonl")

    /** Session [n]'s lines as written so far. */
    fun lines(n: Int = 1): List<String> {
        check(EventLog.flush()) { "the event log's writer did not flush" }
        return file(n).takeIf { it.exists() }?.readLines().orEmpty()
    }

    /** The lines after the header, without the session's own start and end, as objects. */
    fun events(n: Int = 1): List<JSONObject> = lines(n).drop(1).map { JSONObject(it) }

    fun close() {
        DiagnosticLogger.sessionEnd()
        EventLog.flush()
        DiagnosticLogger.sessionClock = System::currentTimeMillis
        EventLog.position = { null }
        EventLog.beforeWrite = {}
        DiagnosticLogger.isOpenRsFirmware = false
        DiagnosticLogger.firmwareVersion = "WiCAN stock"
        dir.deleteRecursively()
    }

    companion object {
        const val START = 1_000_000_000L
        val HEADER = EventLog.Header(utcOffsetMin = 0, app = "0.0.0-test (1)", adapter = "MeatPi USB", link = "WebSocket", android = 35,
            phone = "Maker Model")
        const val HEADER_LINE = "{\"k\":\"session\",\"schema\":\"openrs.events/1\",\"n\":1,\"startedAtMs\":1000000000,\"utcOffsetMin\":0," +
            "\"app\":\"0.0.0-test (1)\",\"adapter\":\"MeatPi USB\",\"link\":\"WebSocket\",\"android\":35,\"phone\":\"Maker Model\"}"

        /** Runs [block] with demo mode's flag set, as DemoModeEnteredTest does (DemoMode.start returns early in release builds). */
        fun inDemoMode(block: () -> Unit) {
            @Suppress("UNCHECKED_CAST")
            val status = DemoMode::class.java.getDeclaredField("_status").apply { isAccessible = true }
                .get(DemoMode) as MutableStateFlow<DemoMode.Status>
            status.value = DemoMode.Status(active = true)
            try { block() } finally { status.value = DemoMode.Status() }
        }
    }
}

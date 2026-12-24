package com.openrs.dash

import com.openrs.dash.data.CarPosition
import com.openrs.dash.can.BusyException
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.executeDriveModeChange
import com.openrs.dash.data.DriveMode
import kotlinx.coroutines.test.runTest
import com.openrs.dash.can.DriveCommandResult
import com.openrs.dash.can.EscCommand
import com.openrs.dash.can.FirmwareCommandException
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.FirmwareFailure
import com.openrs.dash.can.LoggedCommandSender
import com.openrs.dash.can.SlcanParser
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.data.FuelEconomy
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.CarControl
import com.openrs.dash.diagnostics.CommandLog
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.EventLog
import com.openrs.dash.service.LinkOwnership
import com.openrs.dash.service.LinkSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * #252: the event log's lines about the car's controls and the app's commands. Frames go through the production
 * [LinkSession.onCanFrame] (real decode, real state update), commands through the production [LoggedCommandSender]; the
 * file is read back as an export would hold it. Synthetic frames on a made-up clock.
 */
class CommandLogTest {
    private class Rec : LinkSession.Recorder { override val activeDriveId: Long? = null }

    /** The adapter: answers after [answerMs] on the session clock with [answer]. */
    private inner class Adapter(var answer: () -> Result<Unit> = { Result.success(Unit) }, var answerMs: Long = 120) : FirmwareCommandSender {
        private fun reply(): Result<Unit> { h.nowMs += answerMs; return answer() }
        override suspend fun setDriveMode(mode: Int) = reply()
        override suspend fun setEscMode(mode: Int) = reply()
        override suspend fun setStartStop(on: Boolean) = reply()
        /** The wait for an earlier command's late answer, on the session clock. */
        var lateAnswerWaitMs = 0L
        override suspend fun readyToSend() { h.nowMs += lateAnswerWaitMs }
    }

    private val h = EventLogHarness()
    private val state = MutableStateFlow(VehicleState(isConnected = true))
    private val own = LinkOwnership()
    private val gen = own.transition { own.begin() }
    private val link = LinkSession(own, gen, LiveTelemetry(state), Rec(), onFrameCounted = {}, perfRunSink = {})
    private val adapter = Adapter()
    private val sender = LoggedCommandSender(adapter)

    @Before fun start() {
        h.start()
        FuelEconomy.reset(); PerformanceTimer.resetSession(); CanDecoder.resetSessionState()
    }
    @After fun end() = h.close()

    /** One SLCAN line at [atMs] on the session clock, through the production parser and frame path. */
    private fun rx(atMs: Long, line: String) {
        h.nowMs = EventLogHarness.START + atMs
        val (id, data) = requireNotNull(SlcanParser.parse(line)) { line }
        link.onCanFrame(id, data, 0.0)
    }
    private fun at(atMs: Long) { h.nowMs = EventLogHarness.START + atMs }

    private val NORMAL_DETAIL = "t42080000000000001000"
    private val SPORT_DETAIL = "t420800000000000011CC"
    private val MODE_NORMAL = "t1B080000000000000000"
    private val MODE_SPORT = "t1B080000000000001000"
    private fun esc(raw: Int) = "t1C080${raw}000000000000000".let { "t1C08" + "00" + "%X0".format(raw) + "000000000000" }
    private fun startStop(off: Boolean) = "t2D88" + (if (off) "80" else "00") + "00000000000000"

    @Test fun `one request reads tap, sent, reply, change, verdict - and a later change with no request reads as a guess`() = runBlocking {
        rx(1_000, NORMAL_DETAIL)
        rx(1_100, MODE_NORMAL)                                   // the first report on this connection
        at(5_000)
        val tap = CommandLog.tap(CarControl.DRIVE_MODE, "Sport")
        sender.setDriveMode(1)                                   // the adapter answers 120 ms later
        rx(7_200, SPORT_DETAIL)
        rx(7_300, MODE_SPORT)
        at(7_400)
        CommandLog.result(tap, DriveCommandResult.Success)
        rx(40_000, NORMAL_DETAIL)
        rx(40_100, MODE_NORMAL)                                  // 35 s after the command: nobody in the app asked
        assertEquals(listOf(
            """{"t":1.100,"seq":1,"k":"change","what":"driveMode","from":null,"to":"Normal","frame":"0x1B0","data":"0000000000000000","with":"0x420=1000"}""",
            """{"t":5.000,"seq":2,"k":"ui","what":"driveMode","target":"Sport","tap":1}""",
            """{"t":5.000,"seq":3,"k":"cmd.sent","id":1,"what":"driveMode","target":"Sport","tap":1}""",
            """{"t":5.120,"seq":4,"k":"cmd.reply","id":1,"what":"driveMode","ok":true,"ms":120}""",
            """{"t":7.300,"seq":5,"k":"change","what":"driveMode","from":"Normal","to":"Sport","frame":"0x1B0","data":"0000000000001000","with":"0x420=11CC","req":1,"onTarget":true}""",
            """{"t":7.400,"seq":6,"k":"cmd.result","what":"driveMode","tap":1,"id":1,"ms":2400,"outcome":"confirmed","detail":"Vehicle state observed, origin unknown"}""",
            """{"t":40.100,"seq":7,"k":"change","what":"driveMode","from":"Sport","to":"Normal","frame":"0x1B0","data":"0000000000000000","with":"0x420=1000","likely":"console-or-adapter"}""",
        ), h.lines().drop(1))
    }

    @Test fun `a change inside the request window that is not the target says so - onTarget false`() = runBlocking {
        rx(1_000, esc(0))
        at(2_000)
        sender.setEscMode(2)                                     // Off asked
        rx(4_000, esc(2))                                        // the car reports Sport
        val change = h.events().last()
        assertEquals("esc", change.getString("what")); assertEquals("Normal", change.getString("from")); assertEquals("Sport", change.getString("to"))
        assertEquals(1, change.getInt("req")); assertFalse(change.getBoolean("onTarget"))
        assertFalse("a requested change carries no guess", change.has("likely"))
        assertEquals("0x1C0", change.getString("frame"))
    }

    @Test fun `the request window is the 20 s rule - at its end a change is the request's, 1 ms later it is not`() = runBlocking {
        rx(1_000, esc(0))
        at(2_000)
        sender.setEscMode(1)                                     // cmd.sent at t = 2.000
        rx(2_000 + CommandLog.REQUEST_WINDOW_MS, esc(2))
        assertEquals(1, h.events().last().getInt("req"))
        rx(2_000 + CommandLog.REQUEST_WINDOW_MS + 1_001, esc(0))  // the next frame, past the window from the same command
        val late = h.events().last()
        assertFalse(late.has("req")); assertEquals("console-or-adapter", late.getString("likely"))
    }

    @Test fun `who else could have done it - console only on firmware known to send nothing by itself`() {
        rx(1_000, esc(0))
        rx(2_000, esc(2))
        assertEquals("the adapter is not identified", "console-or-adapter", h.events().last().getString("likely"))
        DiagnosticLogger.isOpenRsFirmware = true
        DiagnosticLogger.firmwareVersion = "openRS_ USB v1.61"
        rx(3_000, esc(0))
        assertEquals("firmware that restored modes at start-up (#628)", "console-or-adapter", h.events().last().getString("likely"))
        DiagnosticLogger.firmwareVersion = "openRS_ USB v1.63-rc.1+42.g1a2b3c4"
        rx(4_000, esc(1))
        assertEquals("console", h.events().last().getString("likely"))
        // Start-stop: the adapter's drive watch presses the button by itself on any firmware that has the command (#642)
        rx(5_000, startStop(off = false))
        rx(6_000, startStop(off = true))
        val ss = h.events().last()
        assertEquals("startStop", ss.getString("what")); assertEquals("on", ss.getString("from")); assertEquals("off", ss.getString("to"))
        assertEquals("console-or-adapter", ss.getString("likely"))
        assertEquals("0x2D8", ss.getString("frame")); assertEquals("8000000000000000", ss.getString("data"))
    }

    @Test fun `the first report on a connection is the state found - no request, no guess - and ESC raw 3 is a report`() {
        rx(1_000, esc(3))
        val first = h.events().single()
        assertTrue(first.isNull("from")); assertEquals("unrecognized", first.getString("to"))
        assertFalse(first.has("likely")); assertFalse(first.has("req"))
        rx(2_000, esc(3))
        assertEquals("an unchanged report writes nothing", 1, h.events().size)
    }

    @Test fun `a failed send reads its fixed text - never the exception's own message`() = runBlocking {
        val planted = "reply from AA:BB:CC:DD:EE:FF WiC_plantedname 0123456789ABCDEF"
        adapter.answer = { Result.failure(IllegalStateException(planted)) }
        sender.setDriveMode(3)
        adapter.answer = { Result.failure(FirmwareCommandException(FirmwareFailure.NO_REPLY)) }; adapter.answerMs = 5_000
        sender.setEscMode(0)
        adapter.answer = { Result.failure(BusyException()) }; adapter.answerMs = 10
        sender.setStartStop(false)
        val replies = h.events().filter { it.getString("k") == "cmd.reply" }
        assertEquals(listOf(FirmwareFailure.FAILED, FirmwareFailure.NO_REPLY, LoggedCommandSender.BUSY), replies.map { it.getString("err") })
        assertEquals(listOf(false, false, false), replies.map { it.getBoolean("ok") })
        assertEquals(listOf(120, 5_000, 10), replies.map { it.getInt("ms") })
        assertEquals(listOf("Track", "Normal", "off"), h.events().filter { it.getString("k") == "cmd.sent" }.map { it.getString("target") })
        val text = h.lines().joinToString("\n")
        listOf("AA:BB", "WiC_", "0123456789").forEach { assertFalse("$it in the event log", text.contains(it)) }
    }

    @Test fun `a send the caller abandons is marked, and the cancellation still reaches the caller`() = runBlocking {
        adapter.answer = { throw CancellationException("stage closed") }
        try { sender.setDriveMode(0); fail("the cancellation was swallowed") } catch (_: CancellationException) { }
        val reply = h.events().last()
        assertEquals("cmd.reply", reply.getString("k")); assertEquals(LoggedCommandSender.CANCELLED, reply.getString("err"))
    }

    /**
     * Bluetooth holds a command back while an earlier one's late answer may still arrive (up to 10 s). `cmd.sent` is the
     * write's time, not the hand-over's: the 20 s request window and the reply's `ms` are counted from it.
     */
    @Test fun `the wait for an earlier command's late answer comes before the sent line, for a caller that did not take it`() = runBlocking {
        adapter.lateAnswerWaitMs = 4_000
        sender.setEscMode(1)
        val (sent, reply) = h.events()
        assertEquals("cmd.sent", sent.getString("k")); assertEquals(4.0, sent.getDouble("t"), 0.0)
        assertEquals(120, reply.getInt("ms"))
    }

    @Test fun `a verdict names its command only when one went out for that tap`() = runBlocking {
        val refused = CommandLog.tap(CarControl.ESC, "Off")
        CommandLog.result(refused, EscCommand.Outcome.Refused)            // nothing sent
        val sent = CommandLog.tap(CarControl.ESC, "Sport")
        sender.setEscMode(1)
        at(3_000)
        CommandLog.result(sent, EscCommand.Outcome.NotConfirmed(com.openrs.dash.data.EscStatus.ON, 3_000))
        val again = CommandLog.tap(CarControl.ESC, "Sport")
        CommandLog.result(again, EscCommand.Outcome.Busy)                 // the earlier command is not this tap's
        CommandLog.result(CarControl.START_STOP, CommandLog.tap(CarControl.START_STOP, "off"), CommandLog.ABANDONED)
        CommandLog.result(CommandLog.tap(CarControl.START_STOP, "off"), StartStopCommand.Outcome.Already)
        val results = h.events().filter { it.getString("k") == "cmd.result" }
        assertEquals(listOf("refused", "not-confirmed", "busy", "abandoned", "already"), results.map { it.getString("outcome") })
        assertEquals(listOf(false, true, false, false, false), results.map { it.has("id") })
        assertEquals("Normal", results[1].getString("detail"))
        assertEquals("counted from the send, at t = 0", 3_000, results[1].getInt("ms"))
    }

    @Test fun `a start-stop change confirmed after a lost answer names that answer, as ESC's verdict does (#748)`() = runBlocking {
        val lost = com.openrs.dash.can.FirmwareFailure.NO_REPLY
        CommandLog.result(CommandLog.tap(CarControl.START_STOP, "off"), StartStopCommand.Outcome.Confirmed(1_200, unanswered = lost))
        CommandLog.result(CommandLog.tap(CarControl.START_STOP, "on"), StartStopCommand.Outcome.Confirmed(1_200))
        val results = h.events().filter { it.getString("k") == "cmd.result" }
        assertEquals(listOf("confirmed", "confirmed"), results.map { it.getString("outcome") })
        assertEquals(lost, results[0].optString("detail"))
        assertEquals("an answered request has no detail", false, results[1].has("detail"))
    }

    @Test fun `a new session starts its ids again and forgets the last session's command`() = runBlocking {
        sender.setEscMode(1)
        h.start()                                                         // a new connection
        CanDecoder.resetSessionState()
        rx(1_000, esc(0)); rx(2_000, esc(2))
        assertFalse("a command of the session before can't be this change's request", h.events(2).last().has("req"))
        sender.setEscMode(0)
        assertEquals(1, h.events(2).last { it.getString("k") == "cmd.sent" }.getInt("id"))
    }

    /**
     * Every field a phase 1 line may carry. A new field is added here on purpose, with a look at what it can hold: the
     * event log leaves the phone inside an export, and no line may carry a VIN, a MAC, a device name or a sensor ID.
     */
    @Test fun `every line holds only the fields its kind is allowed`() = runBlocking {
        val allowed = mapOf(
            "ui" to setOf("what", "target", "tap"),
            "cmd.sent" to setOf("id", "what", "target", "tap"),
            "cmd.reply" to setOf("id", "what", "ok", "ms", "err"),
            "change" to setOf("what", "from", "to", "frame", "data", "with", "req", "onTarget", "likely"),
            "cmd.result" to setOf("what", "tap", "id", "ms", "outcome", "detail"),
            "ss.stop" to setOf("standMs", "autoStops", "stops", "autoStopsTotal"),
            "ss.autostop" to setOf("offMs", "intoStandMs", "ignition", "autoStopsTotal"),
            "session.end" to emptySet(),
        )
        EventLog.position = { CarPosition.LoggedFix(CarPosition.Owner(7, h.nowMs), 1.0, 2.0) }
        // #799: the auto-stop record's two lines hold durations, counts and ignition status numbers only
        com.openrs.dash.data.AutoStopRecord.resetForTest()
        com.openrs.dash.data.AutoStopRecord.onEvent(com.openrs.dash.data.AutoStopWatch.Event.AutoStop(8_000, 3_000, setOf(6, 7)))
        com.openrs.dash.data.AutoStopRecord.onEvent(com.openrs.dash.data.AutoStopWatch.Event.Stop(12_000, 1))
        com.openrs.dash.data.AutoStopRecord.resetForTest()
        rx(1_000, NORMAL_DETAIL); rx(1_100, MODE_NORMAL); rx(1_200, esc(0)); rx(1_300, startStop(off = true))
        val tap = CommandLog.tap(CarControl.DRIVE_MODE, "Sport")
        adapter.answer = { Result.failure(FirmwareCommandException(FirmwareFailure.NOT_REACHED)) }
        sender.setDriveMode(1)
        CommandLog.result(tap, DriveCommandResult.Failed(FirmwareFailure.driveModeFailed(FirmwareFailure.NOT_REACHED)))
        rx(2_000, esc(2)); rx(3_000, SPORT_DETAIL); rx(3_100, MODE_SPORT)
        DiagnosticLogger.sessionEnd()
        val events = h.events()
        assertEquals(allowed.keys, events.map { it.getString("k") }.toSet())
        for (e in events) {
            if (e.has("pos")) assertTrue(e.remove("_drive").toString().matches(Regex("7:[0-9]+")))
            val extra = e.keySet() - setOf("t", "seq", "k", "pos") - allowed.getValue(e.getString("k"))
            assertEquals("${e.getString("k")} carries $extra", emptySet<String>(), extra)
        }
        assertEquals(setOf("k", "schema", "n", "startedAtMs", "utcOffsetMin", "app", "adapter", "link", "android", "phone"),
            JSONObject(h.lines().first()).keySet())
    }

    @Test fun `ambiguous delivery is not a definite mode failure`() {
        val tap = CommandLog.tap(CarControl.DRIVE_MODE, "Track")
        CommandLog.result(tap, DriveCommandResult.Failed(
            FirmwareFailure.driveModeFailed(FirmwareFailure.UNEXPECTED_REPLY), uncertain = true))
        assertEquals("not-confirmed", h.events().last().getString("outcome"))
    }

    @Test fun `a late result and reply stay out of the next session even if it reused the tap number`() {
        val old = CommandLog.tap(CarControl.DRIVE_MODE, "Sport")
        val sent = CommandLog.sent(CarControl.DRIVE_MODE, "Sport")
        DiagnosticLogger.sessionEnd()
        h.start()
        val new = CommandLog.tap(CarControl.DRIVE_MODE, "Normal")
        CommandLog.reply(sent, null)
        CommandLog.result(old, DriveCommandResult.Success)
        CommandLog.result(new, DriveCommandResult.NoConfirmation)
        assertEquals(listOf("ui", "cmd.sent", "cmd.result", "session.end"), h.events().map { it.getString("k") })
        assertEquals("connection-lost", h.events()[2].getString("outcome"))
        assertEquals(listOf("ui", "cmd.result"), h.events(2).map { it.getString("k") })
        assertEquals("not-confirmed", h.events(2).last().getString("outcome"))
    }

    @Test fun `a local refusal cannot attribute a manual change to an unwritten request`() = runBlocking {
        rx(1_000, NORMAL_DETAIL); rx(1_100, MODE_NORMAL)
        val tap = CommandLog.tap(CarControl.DRIVE_MODE, "Sport")
        val expired = LoggedCommandSender(adapter, com.openrs.dash.can.CommandPermit { false })
        val lastWrite = com.openrs.dash.can.DriveModeRequests.lastSentAtMs
        val result = com.openrs.dash.can.executeDriveModeChange(expired, com.openrs.dash.data.DriveMode.SPORT,
            com.openrs.dash.data.DriveMode.NORMAL, state = { state.value }, clock = { h.nowMs }, firmwareLabel = { "test" })
        CommandLog.result(tap, result)
        rx(2_000, SPORT_DETAIL); rx(2_100, MODE_SPORT)
        assertFalse(h.events().last().has("req"))
        assertFalse(h.events().any { it.getString("k") == "cmd.sent" })
        assertEquals(lastWrite, com.openrs.dash.can.DriveModeRequests.lastSentAtMs)
    }

    @Test fun `a newly composed mode control cannot take a pending tap from the old screen`() {
        val first = requireNotNull(CommandLog.tryTap(CarControl.DRIVE_MODE, "Track"))
        assertTrue(CommandLog.tryTap(CarControl.DRIVE_MODE, "Normal") == null)
        assertTrue(CommandLog.tryTap(CarControl.ESC, "Normal") == null)
        CommandLog.result(first, DriveCommandResult.ConnectionLost)
        val next = requireNotNull(CommandLog.tryTap(CarControl.ESC, "Normal"))
        CommandLog.result(next, EscCommand.Outcome.Refused)
        assertEquals(listOf("ui", "cmd.result", "ui", "cmd.result"), h.events().map { it.getString("k") })
    }

    @Test fun `a buffered manual report read before a request never gets its id`() = runBlocking {
        rx(1_000, NORMAL_DETAIL); rx(1_100, MODE_NORMAL)
        at(2_000)
        sender.setDriveMode(1)
        for (line in listOf(SPORT_DETAIL, MODE_SPORT)) {
            val (id, data) = requireNotNull(SlcanParser.parse(line))
            link.onCanFrame(id, data, 0.0, atRelMs = 1_900)
        }
        assertEquals("change", h.events().last().getString("k"))
        assertFalse(h.events().last().has("req"))
    }

    @Test fun `a same-session retry releases attribution but preserves the interrupted tap id`() = runBlocking {
        link.onConnectionBack()
        val tap = CommandLog.tap(CarControl.DRIVE_MODE, "Sport")
        sender.setDriveMode(1)
        link.onConnectionBack()
        rx(1_000, SPORT_DETAIL); rx(1_100, MODE_SPORT)
        assertEquals("change", h.events().last().getString("k"))
        assertFalse(h.events().last().has("req"))
        CommandLog.result(tap, DriveCommandResult.ConnectionLost)
        assertEquals(1, h.events().last().getInt("id"))
    }

    @Test fun `closing the session refuses a tap even while its final event is being formatted`() {
        var admitted = false
        EventLog.position = {
            EventLog.position = { null }
            admitted = CommandLog.tryTap(CarControl.DRIVE_MODE, "Normal") != null
            null
        }
        DiagnosticLogger.sessionEnd()
        assertFalse(admitted)
        assertEquals(listOf("session.end"), h.events().map { it.getString("k") })
    }

    @Test fun `a change stamped in the same millisecond is not guessed to be a console press`() = runBlocking {
        rx(1_000, NORMAL_DETAIL); rx(1_100, MODE_NORMAL)
        at(2_000)
        sender.setDriveMode(1)
        rx(2_000, SPORT_DETAIL); rx(2_000, MODE_SPORT)
        val change = h.events().last()
        assertEquals("change", change.getString("k"))
        assertFalse(change.has("req"))
        assertFalse(change.has("likely"))
    }

    @Test fun `a wall clock rollback cannot turn a later request observation into a console guess`() = runBlocking {
        rx(1_000, NORMAL_DETAIL); rx(1_100, MODE_NORMAL)
        at(-2_000)
        val sent = CommandLog.sent(CarControl.DRIVE_MODE, "Sport")
        at(-1_000)
        for (line in listOf(SPORT_DETAIL, MODE_SPORT)) {
            val (id, data) = requireNotNull(SlcanParser.parse(line))
            link.onCanFrame(id, data, 0.0, atRelMs = 0, receivedMs = h.nowMs,
                receivedNanos = sent.nanos + 1_000_000_000L)
        }
        val change = h.events().last()
        assertEquals("change", change.getString("k"))
        assertEquals(sent.id, change.getLong("req"))
        assertFalse(change.has("likely"))
        assertFalse(DiagnosticLogger.sessionEvents.any { it.type == "DM_CHANGE" })
    }

    private fun received(line: String, wall: Long, nanos: Long) {
        val (id, data) = requireNotNull(SlcanParser.parse(line))
        link.onCanFrame(id, data, 0.0, receivedMs = wall, receivedNanos = nanos)
    }

    @Test fun earlierModeReportsCannotConfirmAfterClockRollback() = runTest {
        rx(1_000, SPORT_DETAIL); rx(1_100, MODE_SPORT)
        val queued = System.nanoTime() - 1_000_000L
        adapter.answer = {
            repeat(2) { received(MODE_NORMAL, 120_000L + it, queued) }
            Result.success(Unit)
        }
        val result = executeDriveModeChange(sender, DriveMode.NORMAL, DriveMode.SPORT, { state.value },
            { gen }, { 60_000L }, { "test" })
        assertEquals(DriveMode.NORMAL, state.value.driveMode)
        assertEquals(DriveCommandResult.NoConfirmation, result)
    }

    @Test fun freshSportPairCanConfirmAcrossClockRollback() = runTest {
        rx(1_000, NORMAL_DETAIL); rx(1_100, MODE_NORMAL)
        adapter.answer = {
            val after = System.nanoTime() + 1_000_000L
            repeat(2) { received(SPORT_DETAIL, 60_000L + it, after) }
            repeat(2) { received(MODE_SPORT, 60_010L + it, after) }
            Result.success(Unit)
        }
        val result = executeDriveModeChange(sender, DriveMode.SPORT, DriveMode.NORMAL, { state.value },
            { gen }, { 120_000L }, { "test" })
        assertEquals(DriveCommandResult.Success, result)
    }

    @Test fun earlierEscReportsCannotConfirmAcrossClockRollback() = runTest {
        rx(1_000, esc(0))
        val queued = System.nanoTime() - 1_000_000L
        adapter.answer = {
            repeat(2) { received(esc(2), 120_000L + it, queued) }
            Result.success(Unit)
        }
        val result = EscCommand.execute(sender, com.openrs.dash.data.EscStatus.PARTIAL, { state.value },
            { gen }, { 60_000L + testScheduler.currentTime })
        assertTrue("$result", result is EscCommand.Outcome.NotConfirmed)
    }

    @Test fun staleDetailPairBeforeRollbackCannotAuthorizeNewSportReports() = runTest {
        rx(1_000, NORMAL_DETAIL); rx(1_100, MODE_NORMAL)
        val old = System.nanoTime() - 1_000_000L
        adapter.answer = {
            repeat(2) { received(SPORT_DETAIL, 130_000L + it, old) }
            val after = System.nanoTime() + 1_000_000L
            repeat(2) { received(MODE_SPORT, 135_010L + it, after) }
            Result.success(Unit)
        }
        val result = executeDriveModeChange(sender, DriveMode.SPORT, DriveMode.NORMAL, { state.value },
            { gen }, { 120_000L }, { "test" })
        assertEquals(DriveMode.SPORT, state.value.driveMode)
        assertEquals(DriveCommandResult.NoConfirmation, result)
    }

    @Test fun offerExpiresEvenWhenAnotherRunHasIdenticalWallTime() = runTest {
        rx(1_000, NORMAL_DETAIL); rx(1_100, MODE_NORMAL)
        adapter.answer = {
            val after = System.nanoTime() + 1_000_000L
            repeat(2) { received(SPORT_DETAIL, 60_000L, after) }
            repeat(2) { received(MODE_SPORT, 60_010L, after) }
            Result.success(Unit)
        }
        val result = executeDriveModeChange(sender, DriveMode.TRACK, DriveMode.NORMAL, { state.value },
            { gen }, { 120_000L }, { "test" })
        val offer = (result as DriveCommandResult.LandedElsewhere).offer
        assertTrue(offer.stands(state.value, gen))
        val later = System.nanoTime() + 5_000_000L
        received(MODE_NORMAL, 60_010L, later)
        received(MODE_SPORT, 60_010L, later)
        assertEquals(DriveMode.SPORT, state.value.driveMode)
        assertFalse(offer.stands(state.value, gen))
    }
}

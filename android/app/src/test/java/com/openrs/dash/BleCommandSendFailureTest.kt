package com.openrs.dash

import com.openrs.dash.can.BleAdapterProfile
import com.openrs.dash.can.BleFirmwareApi
import com.openrs.dash.can.BleGattCore
import com.openrs.dash.can.BleSetupPolicy
import com.openrs.dash.can.DriveCommandResult
import com.openrs.dash.can.EscCommand
import com.openrs.dash.can.GattLink
import com.openrs.dash.can.SlcanConnection
import com.openrs.dash.can.SlcanTransport
import com.openrs.dash.can.executeDriveModeChange
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.DidProbeEnd
import com.openrs.dash.diagnostics.runDidProbeScan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/**
 * #238 review finding 1 — a failed `AT+FRS` send over BLE. [BleGattCore.writeLine] throws IOException when a write is
 * refused, fails its callback or is never acknowledged (#218: the link is then closed). [BleFirmwareApi] must turn that
 * into a `Result.failure` for both commands — the UI launches (the Mode stage) have no catch, so an
 * escaped exception reaches the thread's uncaught handler. Production path: SlcanConnection over the same core
 * BleSlcanTransport uses (fake GATT, JVM, virtual time) → BleFirmwareApi → executeDriveModeChange / EscCommand.execute.
 * Cancellation of the caller must still propagate. No adapter or phone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BleCommandSendFailureTest {
    private val pro = BleAdapterProfile.WICAN_PRO

    private enum class FrsWrite { OK, NO_CALLBACK, CALLBACK_FAILS, REFUSED }

    /** Fake GATT: poll / init writes succeed; `AT+FRS` writes behave per [frs]; OK answers `+FRS:OK`. */
    private inner class FakeGatt(val core: BleGattCore, val scope: CoroutineScope) : GattLink {
        var beforeStackSubmission: () -> Unit = {}
        var duringSubmission: () -> Unit = {}
        var queueOnceMs = 0L
        var periodicCan = true
        var frs = FrsWrite.OK
        var reply = "+FRS:OK"                                   // the adapter's answer to an acknowledged AT+FRS
        var replyAfterMs: Long? = 50L                            // how long after the write's acknowledgement; null = never
        val frsWrites = mutableListOf<String>()
        var slcanWriteStatus: (String) -> Int = { BleSetupPolicy.GATT_SUCCESS }
        var closed = false
        override fun discoverServices() = true
        override fun setNotify(service: UUID, characteristic: UUID, enable: Boolean) = true
        override fun writeCccd(service: UUID, characteristic: UUID, value: ByteArray): Boolean {
            scope.launch { delay(30); core.onDescriptorWrite(true, BleSetupPolicy.GATT_SUCCESS) }; return true
        }
        override fun write(service: UUID, characteristic: UUID, value: ByteArray, writeType: Int): Boolean =
            writeWithBoundary(service, characteristic, value, writeType) {}
        override fun writeWithBoundary(service: UUID, characteristic: UUID, value: ByteArray, writeType: Int,
                                       beforeSubmit: () -> Unit): Boolean {
            val text = String(value, Charsets.ISO_8859_1)
            if (!text.startsWith("AT+FRS")) {
                beforeSubmit()
                val status = slcanWriteStatus(text)
                scope.launch { delay(10); core.onWrite(status) }
                return true
            }
            beforeStackSubmission()
            beforeSubmit()
            duringSubmission()
            frsWrites += text
            when (frs) {
                FrsWrite.OK -> { val answer = reply; val after = replyAfterMs; scope.launch {
                    delay(10); core.onWrite(BleSetupPolicy.GATT_SUCCESS)
                    if (after != null) { delay(after); core.onNotify(pro.notify, "$answer\r".toByteArray()) }
                } }
                FrsWrite.NO_CALLBACK -> Unit
                FrsWrite.CALLBACK_FAILS -> scope.launch { delay(10); core.onWrite(BleSetupPolicy.GATT_INSUFFICIENT_AUTHENTICATION) }
                FrsWrite.REFUSED -> return false
            }
            return true
        }
        override fun requestMtu(mtu: Int): Boolean { scope.launch { delay(10); core.onMtuChanged(mtu, 0) }; return true }
        override fun bondState() = BleGattCore.BOND_BONDED
        override fun createBond() = true
        override fun disconnect() = Unit
        override fun close() { closed = true }
    }

    private class Link(val conn: SlcanConnection, val gatts: List<FakeGatt>) {
        val first get() = gatts.first()
        val frsWrites get() = gatts.sumOf { it.frsWrites.size }
    }

    /** A connected SlcanConnection (handshake done, transport published) over the fake BLE core. */
    private fun TestScope.connected(frs: FrsWrite, received: (com.openrs.dash.can.ReceivedFrame) -> Unit = {}): Link {
        val gatts = mutableListOf<FakeGatt>()
        val factory = {
            object : SlcanTransport {
                val core = BleGattCore("MEATPI_PRO", writeTimeoutMs = 2_000L)
                val g = FakeGatt(core, backgroundScope).also { it.frs = frs; gatts += it }
                override suspend fun open() {
                    backgroundScope.launch {
                        delay(50); core.onConnected(g); delay(50)
                        core.onServicesDiscovered(0, mapOf(pro.service to mapOf(
                            pro.write to (BleGattCore.PROPERTY_WRITE or BleGattCore.PROPERTY_WRITE_NO_RESPONSE),
                            pro.notify to BleGattCore.PROPERTY_NOTIFY)))
                    }
                    core.setup()
                    backgroundScope.launch {                            // CAN traffic while the link is open
                        while (isActive && !g.closed) {
                            if (g.periodicCan) core.onNotify(pro.notify, "t09080000C1FF617D0000\r".toByteArray())
                            delay(20)
                        }
                    }
                }
                override suspend fun readLine() = core.readLine()
                override suspend fun readReceivedLine() = core.readReceivedLine()
                override suspend fun writeLine(frame: String) = core.writeLine(frame)
                override suspend fun writeDiagnostic(frame: String, beforeSubmit: () -> Unit): com.openrs.dash.can.WriteOutcome {
                    if (frame.startsWith("AT+FRS=")) {
                        val queued = g.queueOnceMs
                        g.queueOnceMs = 0L
                        delay(queued)
                    }
                    return core.write(frame, beforeSubmit)
                }
                override fun close() = core.close()
                override val label = "BLE fake"
                override val stockFirmwareLabel = "fake"
            }
        }
        val conn = SlcanConnection(
            transportFactory = factory, maxRetries = 3, rpmProvider = { 1_500.0 },
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {}, clock = { testScheduler.currentTime },
        )
        backgroundScope.launch { conn.connectHybrid({}, { VehicleState() }).collect { received(it) } }
        var waited = 0L
        while (conn.transport == null && waited < 10_000L) { advanceTimeBy(100L); waited += 100L }
        assertTrue("connected", conn.transport != null)
        advanceTimeBy(500L)
        return Link(conn, gatts)
    }

    private var car = VehicleState(isConnected = true, driveMode = DriveMode.NORMAL, escStatus = EscStatus.ON)  // synthetic: the car has reported ESC Normal (a command needs a known starting state)
    private fun dmEvents() = DiagnosticLogger.sessionEvents.filter { it.type == "DM_CMD" }.map { it.message }

    private suspend fun TestScope.driveMode(api: BleFirmwareApi, target: DriveMode = DriveMode.SPORT) =
        executeDriveModeChange(api, target, DriveMode.NORMAL, state = { car }, connectionId = { 1 },
            clock = { testScheduler.currentTime }, firmwareLabel = { "openRS_ test" })

    private suspend fun TestScope.esc(api: BleFirmwareApi, target: EscStatus = EscStatus.PARTIAL) =
        EscCommand.execute(api, target, { car }, connectionId = { 1 }, clock = { testScheduler.currentTime })

    @Before fun session() { DiagnosticLogger.sessionStart("test", 0, prefs = null) }

    // rc.8 reliability pass (#248): GATT 13 is now "possibly delivered" and no longer ends a scan (BleWriteOutcomeTest).
    // These two containment tests used 13 as their failing status; they now use 133 (GATT_ERROR after sending), which is
    // still a write failure — same assertions otherwise. Their passing runs with 13 are kept in the kickoff evidence.
    @Test fun `DID prober - a write failure after sending (GATT 133) produces no result or completed session`() = runTest {
        val link = connected(FrsWrite.OK)
        val frames = listOf("t7E080322ABCD00000000\r", "t7E080322ABCE00000000\r")
        val sent = mutableListOf<String>()
        link.first.slcanWriteStatus = { frame ->
            if (frame in frames) { sent.add(frame); 133 } else BleSetupPolicy.GATT_SUCCESS
        }
        val end = runDidProbeScan("PCM", 0x7E0, 0x7E8, listOf(0xABCD, 0xABCE),
            link.conn::sendRawQuery, { false }) { error("unacknowledged write produced a DID result") }
        assertEquals(DidProbeEnd.Failed(0xABCD, "IOException: Delivery unknown: BLE write failed (GATT 133)"), end)
        assertEquals(frames.take(1), sent)
        assertTrue(DiagnosticLogger.probeSessions.isEmpty())
        val event = DiagnosticLogger.sessionEvents.single { it.type == "PROBE" }
        assertTrue(event.message.contains("0/2 probed"))
    }

    @Test fun `DID prober - GATT 133 stops after one failed write and a fresh scan can complete`() = runTest {
        val link = connected(FrsWrite.OK)
        val dids = (0xABCD..0xABCF).toList() // outside the ordinary poll set
        val frames = dids.map { "t7E080322%04X00000000\r".format(it) }
        val sent = mutableListOf<String>()
        val shown = mutableListOf<DiagnosticLogger.ProbeResult>()
        link.first.slcanWriteStatus = { frame ->
            if (frame in frames) sent.add(frame)
            if (frame == frames[0]) backgroundScope.launch {
                delay(30)
                link.first.core.onNotify(pro.notify, "t7E880462ABCDBA000000\r".toByteArray())
            }
            if (frame == frames[1]) 133 else BleSetupPolicy.GATT_SUCCESS
        }

        val end = runDidProbeScan("PCM", 0x7E0, 0x7E8, dids, link.conn::sendRawQuery, { false }) { shown.add(it) }
        val first = DiagnosticLogger.ProbeResult(dids.first(), "FOUND", "BA 00 00 00")
        assertEquals(DidProbeEnd.Failed(dids[1], "IOException: Delivery unknown: BLE write failed (GATT 133)"), end)
        assertEquals(frames.take(2), sent) // no retry and no third DID
        assertEquals(listOf(first), shown)
        // the result it has is kept, labelled FAILED with the planned count — never a whole scan
        val failed = DiagnosticLogger.probeSessions.single()
        assertEquals(DiagnosticLogger.PROBE_FAILED, failed.outcome)
        assertEquals(3, failed.planned)
        assertEquals(listOf(first), failed.results)
        val events = DiagnosticLogger.sessionEvents.filter { it.type == "PROBE" }
        assertEquals(1, events.size)
        assertTrue(events.single().message.contains("GATT 133"))
        assertFalse(events.single().message.contains("scan complete"))

        shown.clear()
        val next = runDidProbeScan("PCM", 0x7E0, 0x7E8, dids.take(1), link.conn::sendRawQuery, { false }) { shown.add(it) }
        assertEquals(DidProbeEnd.Complete, next)
        assertEquals(listOf(first), shown)
        val fresh = DiagnosticLogger.probeSessions.last()
        assertEquals(2, DiagnosticLogger.probeSessions.size)
        assertEquals(DiagnosticLogger.PROBE_COMPLETE, fresh.outcome)
        assertEquals(listOf(first), fresh.results)
        assertEquals(listOf(frames[0], frames[1], frames[0]), sent)
    }

    @Test fun `harness - an acknowledged AT+FRS with a CAN report after it confirms the drive mode`() = runTest {
        val link = connected(FrsWrite.OK)
        backgroundScope.launch {
            delay(3_000L)
            // a corroborated resolved Sport report and the detail pair it rests on, all after the request (#252)
            val d = com.openrs.dash.can.CanDecoder
            car = car.copy(driveMode = DriveMode.SPORT, fieldLastUpdateMs = car.fieldLastUpdateMs +
                (d.modeRunTag(DriveMode.SPORT) to testScheduler.currentTime)).markFresh("driveMode", d.MODE_RUN_PREV_TAG,
                d.MODE_DETAIL_TAG, d.MODE_DETAIL_PAIR_TAG, d.MODE_RESOLVED_DETAIL_TAG, d.MODE_RESOLVED_PAIR_TAG,
                now = testScheduler.currentTime)
        }
        val r = driveMode(BleFirmwareApi(link.conn))
        assertEquals(DriveCommandResult.Success, r)
        assertEquals(1, link.frsWrites)
    }

    @Test fun `drive mode - an unacknowledged AT+FRS write is Failed, sent once, never accepted or corrected`() = runTest {
        val link = connected(FrsWrite.NO_CALLBACK)
        val r = runCatching { driveMode(BleFirmwareApi(link.conn)) }
        assertTrue("returns a result, not an exception: $r", r.isSuccess)
        val res = r.getOrThrow()
        assertTrue("$res", res is DriveCommandResult.Failed && res.message == com.openrs.dash.can.FirmwareFailure.driveModeFailed(com.openrs.dash.can.FirmwareFailure.MAYBE_NOT_DELIVERED))
        assertEquals("one AT+FRS, no correction", 1, link.frsWrites)
        assertTrue("link closed (#218)", link.first.closed)
        assertFalse(dmEvents().any { it.startsWith("ACCEPTED") || it.startsWith("CONFIRMED") || it.startsWith("Overshoot") })
        assertTrue(dmEvents().any { it.startsWith("NOT CONFIRMED:") })
    }

    @Test fun `drive mode - a refused or failed AT+FRS write is Failed`() = runTest {
        for (mode in listOf(FrsWrite.REFUSED, FrsWrite.CALLBACK_FAILS)) {
            val link = connected(mode)
            val r = runCatching { driveMode(BleFirmwareApi(link.conn)) }
            assertTrue("$mode returns a result, not an exception: $r", r.isSuccess && r.getOrThrow() is DriveCommandResult.Failed)
            assertEquals(1, link.frsWrites)
        }
    }

    @Test fun `ESC - an unacknowledged AT+FRS write is Failed and releases the in-flight slot`() = runTest {
        val link = connected(FrsWrite.NO_CALLBACK)
        val api = BleFirmwareApi(link.conn)
        val o = runCatching { esc(api) }
        assertTrue("returns an outcome, not an exception: $o", o.isSuccess)
        assertTrue("${o.getOrNull()}", o.getOrThrow() is EscCommand.Outcome.Failed)
        assertEquals(1, link.frsWrites)
        // the next request is not Busy (in-flight released) and never confirms from the held state
        val again = runCatching { esc(api) }.getOrNull()
        assertTrue("$again", again != null && again !is EscCommand.Outcome.Busy && again !is EscCommand.Outcome.Confirmed)
    }

    @Test fun `ESC - a refused AT+FRS write is Failed`() = runTest {
        val link = connected(FrsWrite.REFUSED)
        val o = runCatching { esc(BleFirmwareApi(link.conn)) }
        assertTrue("returns an outcome, not an exception: $o", o.isSuccess && o.getOrThrow() is EscCommand.Outcome.Failed)
    }

    @Test fun `cancelling the caller during the AT+FRS write still cancels - both commands`() = runTest {
        // A fix that caught every exception would turn this cancellation into a returned Failed — [returned] would be set
        val link = connected(FrsWrite.NO_CALLBACK)
        val api = BleFirmwareApi(link.conn)
        var returned: Any? = null
        var cancelled = false
        val dm = launch { try { returned = driveMode(api) } catch (e: CancellationException) { cancelled = true; throw e } }
        advanceTimeBy(500L)                                             // inside the 2 s write wait
        dm.cancel()
        runCurrent()
        assertTrue("drive-mode caller saw the cancellation", cancelled)
        assertEquals("no result returned", null, returned)

        val link2 = connected(FrsWrite.NO_CALLBACK)
        val api2 = BleFirmwareApi(link2.conn)
        returned = null; cancelled = false
        val e = launch { try { returned = esc(api2) } catch (e: CancellationException) { cancelled = true; throw e } }
        advanceTimeBy(500L)
        e.cancel()
        runCurrent()
        assertTrue("ESC caller saw the cancellation", cancelled)
        assertEquals(null, returned)
        assertEquals(1, link2.frsWrites)
        // the in-flight slot was released by the cancellation
        link2.first.frs = FrsWrite.REFUSED
        val next = runCatching { esc(api2) }.getOrNull()
        assertTrue("$next", next !is EscCommand.Outcome.Busy)        // null (an escaped exception) is finding 1, not this check
    }

    // #607: a reply is read by its status word after "+FRS:", never by "OK" anywhere in its text
    private suspend fun TestScope.replyTo(reply: String): Result<Unit> {
        val link = connected(FrsWrite.OK)
        link.first.reply = reply
        return BleFirmwareApi(link.conn).setDriveMode(1)
    }

    private fun failureText(r: Result<Unit>) = (r.exceptionOrNull() as? com.openrs.dash.can.FirmwareCommandException)?.message

    @Test fun `an ERROR reply whose reason text holds OK is an adapter error, not accepted`() = runTest {
        for (reply in listOf("+FRS:ERROR,TOKEN", "+FRS:ERROR,bad token OK", "+FRS:ERROR,OK")) {
            assertEquals(reply, com.openrs.dash.can.FirmwareFailure.ADAPTER_ERROR, failureText(replyTo(reply)))
        }
    }

    @Test fun `a BUSY reply whose text holds OK is busy, not accepted`() = runTest {
        val r = replyTo("+FRS:BUSY,OK")
        assertTrue("$r", r.exceptionOrNull() is com.openrs.dash.can.BusyException)
    }

    @Test fun `a reply whose status word only starts or ends with OK is unexpected`() = runTest {
        for (reply in listOf("+FRS:OKAY", "+FRS:NOTOK", "+FRS:driveMode=1,escMode=0,lcEnabled=OK")) {
            assertEquals(reply, com.openrs.dash.can.FirmwareFailure.UNEXPECTED_REPLY, failureText(replyTo(reply)))
        }
    }

    @Test fun `the firmware's own replies keep their meaning`() = runTest {
        assertTrue(replyTo("+FRS:OK").isSuccess)
        assertTrue(replyTo("+FRS:BUSY").exceptionOrNull() is com.openrs.dash.can.BusyException)
        for (reply in listOf("+FRS:ERROR,invalid mode", "+FRS:ERROR,bad syntax", "+FRS:ERROR")) {
            assertEquals(reply, com.openrs.dash.can.FirmwareFailure.ADAPTER_ERROR, failureText(replyTo(reply)))
        }
        // An ERROR word with something other than a comma after it is not an error the firmware writes
        assertEquals(com.openrs.dash.can.FirmwareFailure.UNEXPECTED_REPLY, failureText(replyTo("+FRS:ERRORS")))
    }

    // ── #720: a reply does not name its command ──────────────────────────────────────────────────────────────────

    @Test fun `a late OK for one command is not the next command's acceptance`() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        link.first.replyAfterMs = 7_000L                                    // after the 5 s wait has ended
        assertEquals(com.openrs.dash.can.FirmwareFailure.NO_REPLY, api.setDriveMode(1).exceptionOrNull()?.message)

        link.first.reply = "+FRS:BUSY"; link.first.replyAfterMs = 3_000L    // the adapter refuses the second one
        val second = api.setDriveMode(2)
        assertTrue("the second command's own answer was BUSY, got $second", second.exceptionOrNull() is com.openrs.dash.can.BusyException)
        assertEquals(2, link.frsWrites)
    }

    @Test fun `a command cancelled while it waits leaves its answer outstanding - the late OK is not the next one's acceptance (#747)`() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        link.first.replyAfterMs = 3_000L                                    // the adapter answers the first command after 3 s
        val first = backgroundScope.launch { api.setDriveMode(1) }
        advanceTimeBy(1_000L)
        assertEquals("the first command is written and waiting", 1, link.frsWrites)
        first.cancel(); runCurrent()                                        // the Mode stage closed 1 s into the wait

        link.first.reply = "+FRS:BUSY"; link.first.replyAfterMs = 3_000L    // the adapter refuses the second one
        val second = api.setDriveMode(2)
        assertTrue("the second command's own answer was BUSY, got $second", second.exceptionOrNull() is com.openrs.dash.can.BusyException)
        assertEquals(2, link.frsWrites)
    }

    @Test fun `after an unanswered command the next one goes out once the late window has passed, and is answered`() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        link.first.replyAfterMs = null
        val firstWrite = testScheduler.currentTime
        assertEquals(com.openrs.dash.can.FirmwareFailure.NO_REPLY, api.setDriveMode(1).exceptionOrNull()?.message)

        link.first.replyAfterMs = 50L
        assertTrue(api.setEscMode(1).isSuccess)
        assertTrue("held to the end of the first command's window", testScheduler.currentTime - firstWrite >= BleFirmwareApi.LATE_ANSWER_MS)
        assertTrue("and no longer than that plus its own answer", testScheduler.currentTime - firstWrite < BleFirmwareApi.LATE_ANSWER_MS + 1_000L)
    }

    @Test fun `an answered command does not hold the next one`() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        assertTrue(api.setDriveMode(1).isSuccess)
        val t = testScheduler.currentTime
        assertTrue(api.setEscMode(1).isSuccess)
        assertTrue(testScheduler.currentTime - t < 1_000L)
    }

    /** Runs [then] at [afterMs] after the adapter's [n]th AT+FRS write. */
    private fun TestScope.afterWrite(link: Link, n: Int, afterMs: Long, then: () -> Unit) = backgroundScope.launch {
        while (link.frsWrites < n) delay(10L)
        delay(afterMs); then()
    }

    @Test fun `ESC asked right after an unanswered command - its window starts at its own write and the car confirms`() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        link.first.replyAfterMs = null
        assertEquals(com.openrs.dash.can.FirmwareFailure.NO_REPLY, api.setDriveMode(1).exceptionOrNull()?.message)

        link.first.replyAfterMs = 50L
        afterWrite(link, 2, 1_500L) {                      // the car reports ESC Sport 1.5 s after the ESC command's write
            val t = testScheduler.currentTime
            car = car.copy(escStatus = EscStatus.PARTIAL, fieldLastUpdateMs = car.fieldLastUpdateMs +
                mapOf(com.openrs.dash.can.CanDecoder.ESC_FRAME_TAG to t, com.openrs.dash.can.CanDecoder.ESC_FRAME_PREV_TAG to t - 20))
        }
        val outcome = esc(api, EscStatus.PARTIAL)
        assertTrue("$outcome", outcome is EscCommand.Outcome.Confirmed)
        assertTrue("timed from its own write: $outcome", (outcome as EscCommand.Outcome.Confirmed).afterMs < 2_500L)
    }

    @Test fun `drive mode asked right after an unanswered command - the request time is its own write's`() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        link.first.replyAfterMs = null
        assertEquals(com.openrs.dash.can.FirmwareFailure.NO_REPLY, api.setEscMode(1).exceptionOrNull()?.message)

        link.first.replyAfterMs = 50L
        var secondWriteAt = -1L
        afterWrite(link, 2, 0L) { secondWriteAt = testScheduler.currentTime }
        afterWrite(link, 2, 3_000L) {
            val d = com.openrs.dash.can.CanDecoder
            car = car.copy(driveMode = DriveMode.SPORT, fieldLastUpdateMs = car.fieldLastUpdateMs +
                (d.modeRunTag(DriveMode.SPORT) to testScheduler.currentTime)).markFresh("driveMode", d.MODE_RUN_PREV_TAG,
                d.MODE_DETAIL_TAG, d.MODE_DETAIL_PAIR_TAG, d.MODE_RESOLVED_DETAIL_TAG, d.MODE_RESOLVED_PAIR_TAG,
                now = testScheduler.currentTime)
        }
        assertEquals(DriveCommandResult.Success, driveMode(api))
        val stamped = com.openrs.dash.can.DriveModeRequests.lastSentAtMs
        assertTrue("the #628 request time ($stamped) is the held command's own write ($secondWriteAt), not the call",
            secondWriteAt - stamped in 0L..100L)
    }

    @Test fun `start-stop asked right after an unanswered command - its window starts at its own write and 0x2D8 confirms`() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        car = car.copy(startStop = com.openrs.dash.data.StartStop(latched = false))    // synthetic: 0x2D8 reads start-stop on
        link.first.replyAfterMs = null
        assertEquals(com.openrs.dash.can.FirmwareFailure.NO_REPLY, api.setDriveMode(1).exceptionOrNull()?.message)

        link.first.replyAfterMs = 50L
        afterWrite(link, 2, 1_500L) { car = car.copy(startStop = car.startStop.copy(latched = true)) }   // the car flips 1.5 s after the write
        // The car is heard throughout: a 0x2D8 state counts only while its frame is fresh (#748), so each read carries the stamp
        val heard = { car.copy(fieldLastUpdateMs = mapOf(com.openrs.dash.data.StartStop.TAG to testScheduler.currentTime)) }
        val outcome = com.openrs.dash.can.StartStopCommand.execute(api, on = false, state = heard, connectionId = { 1 },
            clock = { testScheduler.currentTime }, supported = { true })
        assertTrue("$outcome", outcome is com.openrs.dash.can.StartStopCommand.Outcome.Confirmed)
        assertTrue("timed from its own write: $outcome", (outcome as com.openrs.dash.can.StartStopCommand.Outcome.Confirmed).afterMs < 2_500L)
    }

    @Test fun `control permission is checked again inside the BLE write lock`() = runTest {
        val link = connected(FrsWrite.OK)
        var checks = 0
        val api = com.openrs.dash.can.LoggedCommandSender(BleFirmwareApi(link.conn),
            com.openrs.dash.can.CommandPermit { ++checks == 1 })
        assertTrue(api.setDriveMode(1).isFailure)
        assertEquals(0, link.frsWrites)
        assertEquals(2, checks)
    }

    private fun guarded(link: Link, valid: () -> Boolean = { true }) =
        com.openrs.dash.can.LoggedCommandSender(BleFirmwareApi(link.conn), com.openrs.dash.can.CommandPermit(valid = valid))

    @Test fun `a report during another GATT write cannot confirm a queued mode request`() = runTest {
        val link = connected(FrsWrite.OK)
        // The poll holds the actual GATT write mutex for 10 ms, outside the command queue.
        backgroundScope.launch { link.conn.transport!!.writeLine("OPENRS?\r") }
        advanceTimeBy(1)
        backgroundScope.launch {
            delay(2)
            val d = com.openrs.dash.can.CanDecoder
            car = car.copy(driveMode = DriveMode.DRIFT).markFresh("driveMode", d.MODE_RUN_PREV_TAG,
                d.modeRunTag(DriveMode.DRIFT), now = testScheduler.currentTime)
        }
        val outcome = executeDriveModeChange(guarded(link), DriveMode.DRIFT, DriveMode.NORMAL, state = { car },
            connectionId = { 1 }, clock = { testScheduler.currentTime }, firmwareLabel = { "test" })
        assertEquals(1, link.frsWrites)
        assertEquals(DriveCommandResult.NoConfirmation, outcome)
    }

    @Test fun `permission lost behind a GATT poll prevents the control write`() = runTest {
        val link = connected(FrsWrite.OK)
        var current = true
        backgroundScope.launch { link.conn.transport!!.writeLine("OPENRS?\r") }
        advanceTimeBy(1)
        backgroundScope.launch { delay(2); current = false }
        val result = guarded(link) { current }.setDriveMode(2)
        assertEquals(0, link.frsWrites)
        assertTrue(result.isFailure)
    }

    @Test fun `a GATT stack refusal does not open a mode attribution window`() = runTest {
        val link = connected(FrsWrite.REFUSED)
        val before = com.openrs.dash.can.DriveModeRequests.lastSentAtMs
        val outcome = executeDriveModeChange(guarded(link), DriveMode.DRIFT, DriveMode.NORMAL, state = { car },
            connectionId = { 1 }, clock = { testScheduler.currentTime }, firmwareLabel = { "test" })
        assertTrue(outcome is DriveCommandResult.Failed)
        assertEquals(before, com.openrs.dash.can.DriveModeRequests.lastSentAtMs)
    }

    @Test fun `losing the ESC state behind a poll prevents the queued write`() = runTest {
        val link = connected(FrsWrite.OK)
        backgroundScope.launch { link.conn.transport!!.writeLine("OPENRS?\r") }
        advanceTimeBy(1)
        backgroundScope.launch { delay(2); car = car.copy(escStatus = EscStatus.UNKNOWN) }
        val result = EscCommand.execute(guarded(link), EscStatus.PARTIAL, { car },
            connectionId = { 1 }, clock = { testScheduler.currentTime })
        assertEquals(0, link.frsWrites)
        assertEquals(EscCommand.Outcome.Refused, result)
    }

    @Test fun `dismissal between GATT submission and callback cannot feed the next command an old OK`() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        link.first.replyAfterMs = 3_000
        val pending = launch { api.setDriveMode(1) }
        advanceTimeBy(5)
        assertEquals(1, link.frsWrites)
        pending.cancel(); runCurrent()
        advanceTimeBy(95)
        link.first.reply = "+FRS:BUSY"
        val result = api.setEscMode(1)
        assertTrue(result.isFailure)
        assertTrue(link.first.closed || result.exceptionOrNull() is com.openrs.dash.can.BusyException)
    }

    @Test fun `two mode reports buffered in BLE before the write cannot confirm that write`() = runTest {
        val before = DiagnosticLogger.sessionClock
        try {
            var wall = 1_000_000L
            DiagnosticLogger.sessionClock = { wall }
            DiagnosticLogger.sessionStart("test", 0, prefs = null)
            val times = mutableListOf<Long>()
            val link = connected(FrsWrite.OK) { frame ->
                if (frame.id == 0x1B0) {
                    times += frame.atRelMs
                    val decoder = com.openrs.dash.can.CanDecoder
                    val decoded = requireNotNull(decoder.decode(frame.id, frame.data, car))
                    car = decoder.stampFresh(frame.id, car, decoded, frame.receivedMs, frame.receivedNanos)
                }
            }
            car = car.copy(driveMode = DriveMode.SPORT)
            wall += 100
            link.first.core.onNotify(pro.notify, "t1B080000000000000000\r".toByteArray())
            wall += 50
            link.first.core.onNotify(pro.notify, "t1B080000000000000000\r".toByteArray())
            wall += 50
            val submitted = wall
            wall += 100 // the queued notifications will drain while the request is awaiting its ACK
            val result = executeDriveModeChange(guarded(link), DriveMode.NORMAL, DriveMode.SPORT, state = { car },
                connectionId = { 1 }, clock = { submitted }, firmwareLabel = { "test" })
            assertEquals(1, link.frsWrites)
            assertEquals(DriveMode.NORMAL, car.driveMode)
            assertEquals(listOf(100L, 150L), times)
            assertEquals(DriveCommandResult.NoConfirmation, result)
        } finally { DiagnosticLogger.sessionClock = before }
    }

    @Test fun bufferedFrsReplyBeforeSubmissionCannotAnswerNewCommand() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        link.first.reply = "+FRS:BUSY"
        // The callback enqueues the old response without giving the reader a turn.
        link.first.core.onNotify(pro.notify, "+FRS:OK\r".toByteArray())
        val result = api.setEscMode(1)
        assertTrue("new command must receive its own BUSY: $result", result.exceptionOrNull() is com.openrs.dash.can.BusyException)
        assertEquals(1, link.frsWrites)
    }

    @Test fun uncertainFrsWriteCannotAnswerNextRequest() = runTest {
        val link = connected(FrsWrite.CALLBACK_FAILS)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        assertTrue(api.setDriveMode(1).isFailure)
        link.first.core.onNotify(pro.notify, "+FRS:OK\r".toByteArray())
        link.first.frs = FrsWrite.OK
        link.first.reply = "+FRS:BUSY"
        val next = api.setEscMode(1)
        assertTrue("uncertain old request must not acknowledge the next: $next", next.isFailure)
    }

    @Test fun oldAttemptFrsReplyCannotAnswerNewCommand() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn)
        link.first.reply = "+FRS:BUSY"
        // A delayed dispatch belonging to a different attempt, even with a newer timestamp.
        link.first.duringSubmission = {
            link.conn.commandResponseChannel.trySend(SlcanConnection.FirmwareReply(
                "+FRS:OK", System.nanoTime(), requireNotNull(link.conn.transport), link.conn.frameAttempt - 1,
                android.os.SystemClock.elapsedRealtimeNanos()))
        }
        val result = api.setDriveMode(1)
        assertTrue("the old attempt must not answer this command: $result", result.exceptionOrNull() is com.openrs.dash.can.BusyException)
    }

    @Test fun queuedFirmwareCommandGetsItsFullLateReplyWindow() = runTest {
        val link = connected(FrsWrite.OK)
        val api = BleFirmwareApi(link.conn, clock = { testScheduler.currentTime })
        link.first.queueOnceMs = 1_500L
        link.first.replyAfterMs = null
        val expectedSubmission = testScheduler.currentTime + 1_500L
        assertEquals(com.openrs.dash.can.FirmwareFailure.NO_REPLY, api.setDriveMode(1).exceptionOrNull()?.message)
        link.first.replyAfterMs = 50L
        assertTrue(api.setEscMode(1).isSuccess)
        assertTrue(testScheduler.currentTime - expectedSubmission >= BleFirmwareApi.LATE_ANSWER_MS)
    }

    @Test fun switchFlipBufferedInsideGattBeforeAcceptanceCannotConfirm() = runTest {
        val before = DiagnosticLogger.sessionClock
        try {
            DiagnosticLogger.sessionClock = { 1_000_000L + testScheduler.currentTime }
            val link = connected(FrsWrite.OK) { frame ->
                if (frame.id == 0x2D8) {
                    val decoder = com.openrs.dash.can.CanDecoder
                    val decoded = requireNotNull(decoder.decode(frame.id, frame.data, car))
                    car = decoder.stampFresh(frame.id, car, decoded, frame.receivedMs, frame.receivedNanos)
                }
            }
            car = car.copy(startStop = com.openrs.dash.data.StartStop(latched = false),
                fieldLastUpdateMs = mapOf(com.openrs.dash.data.StartStop.TAG to DiagnosticLogger.sessionClock()))
            link.first.duringSubmission = {
                link.first.core.onNotify(pro.notify, "t2D888000000000000000\r".toByteArray())
            }
            val result = com.openrs.dash.can.StartStopCommand.execute(guarded(link), false, { car },
                connectionId = { 1 }, clock = { DiagnosticLogger.sessionClock() }, supported = { true })
            assertEquals(1, link.frsWrites)
            assertEquals(true, car.startStop.latched)
            assertTrue("$result", result is com.openrs.dash.can.StartStopCommand.Outcome.NotConfirmed)
        } finally { DiagnosticLogger.sessionClock = before }
    }
    @Test fun preStackReplyCannotOwnFirmwareCommand() = runTest {
        val link = connected(FrsWrite.OK)
        link.first.reply = "+FRS:BUSY"
        link.first.beforeStackSubmission = {
            link.first.core.onNotify(pro.notify, "+FRS:OK\r".toByteArray())
        }
        val reply = BleFirmwareApi(link.conn).setEscMode(1)
        assertTrue("$reply", reply.exceptionOrNull() is com.openrs.dash.can.BusyException)
        assertEquals(1, link.frsWrites)
    }

    @Test fun bookkeepingClockCannotMoveReplyOwnershipAheadOfSubmission() = runTest {
        val link = connected(FrsWrite.OK)
        link.first.reply = "+FRS:BUSY"
        var injected = false
        val reply = BleFirmwareApi(link.conn, clock = {
            if (!injected) {
                injected = true
                link.first.core.onNotify(pro.notify, "+FRS:OK\r".toByteArray())
            }
            testScheduler.currentTime
        }).setEscMode(1)
        assertTrue("$reply", reply.exceptionOrNull() is com.openrs.dash.can.BusyException)
        assertEquals(1, link.frsWrites)
    }

    @Test fun genuineReplyInsideStackSubmissionBeforeAcknowledgmentIsAccepted() = runTest {
        val link = connected(FrsWrite.OK)
        link.first.replyAfterMs = null
        link.first.duringSubmission = {
            link.first.core.onNotify(pro.notify, "+FRS:OK\r".toByteArray())
        }
        assertTrue(BleFirmwareApi(link.conn).setEscMode(1).isSuccess)
        assertEquals(1, link.frsWrites)
    }

    @Test fun incompleteOldReplyCannotOwnNewCommand() = runTest {
        val link = connected(FrsWrite.OK)
        link.first.reply = "+FRS:BUSY"
        link.first.periodicCan = false // Do not interleave another CAN line between two fragments of this one.
        link.first.core.onNotify(pro.notify, "+FRS:OK".toByteArray())
        link.first.duringSubmission = { link.first.core.onNotify(pro.notify, "\r".toByteArray()) }
        val reply = BleFirmwareApi(link.conn).setEscMode(1)
        assertTrue("$reply", reply.exceptionOrNull() is com.openrs.dash.can.BusyException)
        assertEquals(1, link.frsWrites)
    }

    @Test fun splitSwitchFrameBeginningBeforeCommandCannotConfirm() = runTest {
        val before = DiagnosticLogger.sessionClock
        try {
            DiagnosticLogger.sessionClock = { 1_000_000L + testScheduler.currentTime }
            val link = connected(FrsWrite.OK) { frame ->
                if (frame.id == 0x2D8) {
                    val decoder = com.openrs.dash.can.CanDecoder
                    val decoded = requireNotNull(decoder.decode(frame.id, frame.data, car))
                    car = decoder.stampFresh(frame.id, car, decoded, frame.receivedMs, frame.receivedNanos)
                }
            }
            car = car.copy(startStop = com.openrs.dash.data.StartStop(latched = false),
                fieldLastUpdateMs = mapOf(com.openrs.dash.data.StartStop.TAG to DiagnosticLogger.sessionClock()))
            link.first.periodicCan = false
            val frame = "t2D888000000000000000\r"
            link.first.core.onNotify(pro.notify, frame.take(20).toByteArray())
            link.first.duringSubmission = {
                // Finish after the stack returned accepted, but before the command ACK.
                backgroundScope.launch { delay(1); link.first.core.onNotify(pro.notify, frame.drop(20).toByteArray()) }
            }
            val result = com.openrs.dash.can.StartStopCommand.execute(guarded(link), false, { car },
                connectionId = { 1 }, clock = { DiagnosticLogger.sessionClock() }, supported = { true })
            assertEquals(1, link.frsWrites)
            assertEquals(true, car.startStop.latched)
            assertTrue("$result", result is com.openrs.dash.can.StartStopCommand.Outcome.NotConfirmed)
        } finally { DiagnosticLogger.sessionClock = before }
    }


    @Test fun losingEscDuringCharacteristicPreparationRefusesTheWrite() = runTest {
        val link = connected(FrsWrite.OK)
        assertEquals(EscStatus.ON, car.escStatus)
        link.first.beforeStackSubmission = { car = car.copy(escStatus = EscStatus.UNKNOWN) }
        val outcome = EscCommand.execute(guarded(link), EscStatus.PARTIAL, { car },
            connectionId = { 1 }, clock = { testScheduler.currentTime })
        assertEquals(EscStatus.UNKNOWN, car.escStatus)
        assertEquals(0, link.frsWrites)
        assertEquals(EscCommand.Outcome.Refused, outcome)
    }

    @Test fun cancellationDuringCharacteristicPreparationPreventsSubmission() = runTest {
        val link = connected(FrsWrite.OK)
        lateinit var request: kotlinx.coroutines.Job
        request = launch { guarded(link).setDriveMode(1) }
        link.first.beforeStackSubmission = { request.cancel() }
        request.join()
        assertTrue(request.isCancelled)
        assertEquals(0, link.frsWrites)
    }

    @Test fun validThroughPreparationStillAcceptsOneSynchronousReply() = runTest {
        val link = connected(FrsWrite.OK)
        link.first.replyAfterMs = null
        link.first.duringSubmission = { link.first.core.onNotify(pro.notify, "+FRS:OK\r".toByteArray()) }
        assertTrue(guarded(link).setDriveMode(1).isSuccess)
        assertEquals(1, link.frsWrites)
    }

    /** Invoked with the tile's controlled Android elapsed clock and this fake GATT writer. */
    internal fun expireQueuedSwitch(
        beforeQueue: VehicleState, wall: () -> Long, atStack: Boolean = false, expire: () -> Unit,
    ) = runTest {
        session()
        val link = connected(FrsWrite.OK)
        if (atStack) {
            link.first.beforeStackSubmission = expire
        } else {
            backgroundScope.launch { link.conn.transport!!.writeLine("OPENRS?\r") }
            advanceTimeBy(1)
            backgroundScope.launch { delay(2); expire() }
        }
        val requestAt = testScheduler.currentTime
        val outcome = com.openrs.dash.can.StartStopCommand.execute(guarded(link), false, { beforeQueue },
            connectionId = { 1 }, clock = { wall() + (testScheduler.currentTime - requestAt) }, supported = { true })
        assertEquals(0, link.frsWrites)
        assertEquals(com.openrs.dash.can.StartStopCommand.Outcome.Refused, outcome)
    }

    /** A real notification and a later GATT completion. Only the fake stack and the two clocks are controlled. */
    internal fun watchDelayedAnswer(
        mode: Boolean, sleepBeforeOk: Boolean, sleepMs: Long, shouldConfirm: Boolean,
        matchAfterMs: Long = 0, logged: Boolean = true, fragmented: Boolean = false,
    ) = runTest {
        session()
        val link = connected(FrsWrite.OK)
        link.first.replyAfterMs = null
        val at = testScheduler.currentTime
        val start = android.os.SystemClock.elapsedRealtimeNanos()
        var delivered = false
        fun suspendPhone() = org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(java.time.Duration.ofMillis(sleepMs))
        link.first.duringSubmission = {
            // The core's write callback is scheduled for +10 ms. Both actions precede that callback.
            backgroundScope.launch {
                delay(1)
                if (sleepBeforeOk) suspendPhone()
                fun notify(text: String) = link.first.core.onNotify(pro.notify, text.toByteArray())
                notify(if (fragmented) "+FR" else "+FRS:OK\r")
                delay(1)
                if (!sleepBeforeOk) suspendPhone()
                if (fragmented) notify("S:OK\r")
                delivered = true
            }
        }
        val api: com.openrs.dash.can.FirmwareCommandSender = if (logged) guarded(link) else BleFirmwareApi(link.conn)
        val decoder = com.openrs.dash.can.CanDecoder
        fun wall() = 100_000L + testScheduler.currentTime - at
        fun current(): VehicleState {
            val match = delivered && testScheduler.currentTime - at >= 10L + matchAfterMs
            val frame = checkNotNull(decoder.decode(0x2D8, byteArrayOf(if (match) 0x80.toByte() else 0, 0), car))
            val live = decoder.stampFresh(0x2D8, car, frame, wall(), System.nanoTime(),
                android.os.SystemClock.elapsedRealtimeNanos())
            if (!mode || !match) return live
            val pair = System.nanoTime()
            return live.copy(driveMode = DriveMode.SPORT, controlReceipts = live.controlReceipts.copy(
                mode = pair + 2, previousMode = pair + 1, resolvedPair = pair))
                .markFresh(decoder.modeRunTag(DriveMode.SPORT), "driveMode", decoder.MODE_RUN_PREV_TAG,
                    decoder.MODE_RESOLVED_PAIR_TAG, now = wall())
        }
        val outcome: Any = if (mode) executeDriveModeChange(api, DriveMode.SPORT, DriveMode.NORMAL,
            ::current, { 1 }, ::wall, { "test" })
        else com.openrs.dash.can.StartStopCommand.execute(api, false, ::current, { 1 }, ::wall, supported = { true })
        assertTrue(delivered)
        assertEquals(1, link.frsWrites)
        assertTrue(android.os.SystemClock.elapsedRealtimeNanos() - start >= sleepMs * 1_000_000L)
        if (mode && !sleepBeforeOk && shouldConfirm)
            assertTrue("the settle period has already elapsed", testScheduler.currentTime - at < 500L)
        if (mode) assertEquals(if (shouldConfirm) DriveCommandResult.Success else DriveCommandResult.NoConfirmation, outcome)
        else if (shouldConfirm) assertTrue("$outcome", outcome is com.openrs.dash.can.StartStopCommand.Outcome.Confirmed)
        else assertTrue("$outcome", outcome is com.openrs.dash.can.StartStopCommand.Outcome.NotConfirmed)
    }
}

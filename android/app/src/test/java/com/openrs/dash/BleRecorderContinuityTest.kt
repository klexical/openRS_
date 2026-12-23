package com.openrs.dash

import android.location.Location
import com.openrs.dash.can.BleAdapterProfile
import com.openrs.dash.can.BleGattCore
import com.openrs.dash.can.SlcanParser
import com.openrs.dash.data.DrivePhase
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.PauseReason
import com.openrs.dash.data.PointGap
import com.openrs.dash.data.rpmReading
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.LinkOwnership
import com.openrs.dash.service.LinkSession
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** #510 / #316. Fake notifications and GPS, production line queue, parser, session and Room recorder.
 * Direct delivery isolates these paths from the Android Bluetooth stack and the reconnect scheduler.
 */
@RunWith(RobolectricTestRunner::class)
class BleRecorderContinuityTest {
    private val h = RecorderHarness()
    private val previousClock = DiagnosticLogger.sessionClock
    @After fun close() {
        DiagnosticLogger.sessionClock = previousClock
        h.close()
    }

    @Test fun repeatedDropsKeepOneDriveAndRequireNewRpm() {
        DiagnosticLogger.sessionClock = { h.now }
        val rec = with(h) { recorder(autoRecord = true).recording() }
        val id = rec.driveState.value.driveId
        check(h.waitUntil { h.gps.opened.get() > 0 })
        val owner = LinkOwnership()
        val live = LiveTelemetry(h.vs, wallClock = { h.now })
        val adapter = object : LinkSession.Recorder {
            override val activeDriveId get() = rec.driveState.value.let { if (it.isRecording) it.driveId else null }
            override fun motionAdmission() = rec.motionAdmission()
            override fun onRpmFrame(frame: com.openrs.dash.data.VehicleState) = rec.onRpmFrame(frame)
            override fun onConnectionLost(atMs: Long) = rec.onConnectionLost(atMs)
            override fun onConnectionBack() = rec.onConnectionBack()
            override fun onEngineRunning(sessionId: Long) = rec.onEngineRunning(sessionId)
        }
        var applied = 0
        val session = LinkSession(owner, owner.begin(), live, adapter, { applied++ }, {}, clock = { h.now })
        val pro = BleAdapterProfile.WICAN_PRO
        val rpm = "t09080000C1FF617D0000\r".toByteArray()
        val batch = "t076180\rt252300002A\r".toByteArray()
        val attempts = 4
        val seconds = 5
        val perSecond = 128
        var fixes = 0
        runBlocking {
            withTimeout(60_000L) {
                repeat(attempts) { attempt ->
                    val core = BleGattCore("MEATPI_PRO")
                    core.onServicesDiscovered(0, mapOf(pro.service to mapOf(
                        pro.write to BleGattCore.PROPERTY_WRITE, pro.notify to BleGattCore.PROPERTY_NOTIFY)))
                    suspend fun deliver() {
                        val line = requireNotNull(core.readReceivedLine())
                        val (canId, data) = requireNotNull(SlcanParser.parse(line.text))
                        session.onCanFrame(canId, data, 256.0, line.wallMs - 1_000_000L, line.wallMs, line.nanos, line.elapsedNanos)
                    }
                    try {
                        live.setLink(connected = true, reconnecting = false)
                        session.onConnectionBack()
                        if (attempt > 0) {
                            session.onVehicleState(h.vs.value) { 0L }
                            assertEquals(PauseReason.LINK, rec.driveState.value.pauseReason)
                            assertNull(PointGap.liveRpm(h.vs.value, h.now))
                            assertNull(PointGap.liveBrake(h.vs.value, h.now))
                            assertNull(PointGap.liveThrottle(h.vs.value, h.now))
                        }
                        repeat(seconds) { second ->
                            h.now += 1000
                            core.onNotify(pro.notify, rpm.copyOfRange(0, 7))
                            core.onNotify(pro.notify, rpm.copyOfRange(7, rpm.size))
                            deliver()
                            session.onVehicleState(h.vs.value) { 0L }
                            assertEquals(DrivePhase.RECORDING, rec.driveState.value.phase)
                            assertEquals(id, rec.driveState.value.driveId)
                            val burst = if (second == 0) perSecond + 22 else perSecond
                            repeat(burst) { core.onNotify(pro.notify, batch) }
                            repeat(perSecond * 2) { deliver() }
                            val before = rec.driveState.value.totalPointCount
                            val fix = Location("synthetic").apply {
                                latitude = 51.5 + fixes * 0.0001
                                longitude = -0.1
                                speed = 20f
                                time = System.currentTimeMillis()
                            }
                            check(h.gps.current!!.trySend(fix).isSuccess)
                            check(h.waitUntil { rec.driveState.value.totalPointCount == before + 1 })
                            fixes++
                        }
                        assertEquals(seconds * (1 + 2 * perSecond) + 44L, core.delivery.read().lines)
                        core.onNotify(pro.notify, rpm.copyOfRange(0, 7))
                        core.onDisconnected(8)
                        assertNull(core.readLine())
                        if (attempt + 1 < attempts) {
                            session.onConnectionLost(h.now)
                            live.setLink(connected = false, reconnecting = true)
                            assertEquals(PauseReason.LINK, rec.driveState.value.pauseReason)
                            h.now += 500
                        }
                    } finally {
                        core.close()
                    }
                }
            }
        }
        h.join(rec.stopDrive())
        assertEquals(attempts * 44, DiagnosticLogger.linkIntegrity.linesDropped)
        assertEquals(attempts * seconds * (1 + 2 * perSecond), applied)
        assertEquals(1, h.dao.getDriveCount())
        val points = h.dao.getPoints(id)
        assertEquals(attempts * seconds, points.size)
        // The first post-drop 0x090 triggers RESUME while the trip is still link-paused.
        // Only the next notification belongs to the reopened interval, even for identical RPM.
        val expected = List(attempts * seconds) { i -> if (i > 0 && i % seconds == 0) null else 762 }
        assertEquals(expected, points.map { it.rpmReading() })
        assertEquals(762, h.dao.getDrive(id)!!.peakRpm)
    }
}

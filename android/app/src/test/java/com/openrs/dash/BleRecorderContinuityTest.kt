package com.openrs.dash

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothProfile
import android.os.SystemClock
import com.openrs.dash.can.AdapterState
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.BleSlcanTransport
import com.openrs.dash.can.DriveCommandResult
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.SlcanConnection
import com.openrs.dash.can.SlcanTransport
import com.openrs.dash.can.WriteOutcome
import com.openrs.dash.can.executeDriveModeChange
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DriveExportBuilder
import com.openrs.dash.service.CanDataService
import com.openrs.dash.service.DriveRecorder
import com.openrs.dash.service.LinkStopReason
import com.openrs.dash.service.WeatherRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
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
@org.robolectric.annotation.Config(application = OpenRSDashApp::class)
@OptIn(ExperimentalCoroutinesApi::class)
class BleRecorderContinuityTest {
    private val h = RecorderHarness()
    private val previousClock = DiagnosticLogger.sessionClock
    private var activeAttempts: Attempts? = null

    // A failed assertion or a partial start still has to destroy the service before closing its recorder/DB.
    private fun prepareAttemptShutdown() = runCatching { activeAttempts?.stop() }

    @After fun close() {
        val prepared = prepareAttemptShutdown()
        try {
            TestServices.destroyAll()
            prepared.getOrThrow()
        } finally {
            try {
                CanDataService.link.clearManualConnect()
                activeAttempts?.recorder?.cancel()
            } finally {
                DiagnosticLogger.sessionClock = previousClock
                h.close()
            }
        }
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

    // Only the Android radio and the outbound adapter writes are fake. The production
    // callback, buffered line reader, retry loop, service collectors and recorder all run.
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private inner class Radio(
        val transport: BleSlcanTransport = BleSlcanTransport(h.app, TEST_ADDRESS, adapterType = "MEATPI_PRO"),
    ) : SlcanTransport by transport {
        val core = field(transport, "core").get(transport) as BleGattCore
        private val pro = BleAdapterProfile.WICAN_PRO
        private val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(TEST_ADDRESS)
        private val gatt = ShadowBluetoothGatt.newInstance(device)
        private val callback = transport.javaClass.getDeclaredMethod("callback", android.bluetooth.BluetoothDevice::class.java)
            .apply { isAccessible = true }.invoke(transport, device) as BluetoothGattCallback

        override suspend fun open() {
            core.onServicesDiscovered(0, mapOf(pro.service to mapOf(
                pro.write to BleGattCore.PROPERTY_WRITE, pro.notify to BleGattCore.PROPERTY_NOTIFY)))
            core.onNotify(pro.notify, "OPENRS:1.0.0\r".toByteArray())
        }
        override suspend fun writeLine(frame: String) {}
        override suspend fun write(frame: String) = WriteOutcome.SENT
        override suspend fun writeDiagnostic(frame: String, beforeSubmit: () -> Unit): WriteOutcome {
            beforeSubmit()
            return WriteOutcome.SENT
        }
        fun rpm() = core.onNotify(pro.notify, "t09080000C1FF617D0000\r".toByteArray())
        fun drop() = callback.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
    }

    private val TEST_ADDRESS = "02:00:00:00:00:01"

    @OptIn(ExperimentalCoroutinesApi::class)
    private inner class Attempts {
        val serviceQueue = TestCoroutineScheduler()
        val reader = TestCoroutineScheduler()
        val first = Radio()
        val next = Radio()
        val live get() = OpenRSDashApp.instance.liveTelemetry
        val recorder = DriveRecorder(h.app, live.readings, WeatherRepository(""), h.db, geocode = { _, _ -> null },
            locationSource = h.gps, clock = { h.now })
        lateinit var service: CanDataService
        lateinit var conn: SlcanConnection
        var id = 0L
        var epoch = 0
        private var opens = 0

        fun start() {
            shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(false)
            h.app.getSharedPreferences("openrs_settings", 0).edit()
                .putString("connection_method", "BLUETOOTH").putString("adapter_type", "MEATPI_PRO")
                .putString("ble_device_address", TEST_ADDRESS).putInt("reconnect_interval_sec", 1)
                .putBoolean("auto_record_drives", false).commit()
            CanDataService.link.requireManualConnect()
            CanDataService.recorderProvider = { recorder }
            service = TestServices.create()
            // Keep the service's own parent job. Suspend its launches before any transport can open.
            val scope = field(service, "scope")
            val original = scope.get(service) as CoroutineScope
            scope.set(service, CoroutineScope(original.coroutineContext + StandardTestDispatcher(serviceQueue)))
            shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
            check(service.startConnection() == null)
            conn = field(service, "connection").get(service) as SlcanConnection
            val radio: () -> SlcanTransport = { if (++opens == 1) first else next }
            field(conn, "transportFactory").set(conn, radio)
            field(conn, "ioDispatcher").set(conn, StandardTestDispatcher(reader))
            serviceQueue.runCurrent()
            reader.runCurrent()
            serviceQueue.runCurrent()
            check(conn.state.value == AdapterState.Connected && live.readings.value.isConnected)
            check(conn.frameAttempt == 1)
            epoch = CanDataService.link.connectionEpoch
            with(h) { recorder.recording() }
            id = recorder.driveState.value.driveId
            check(h.waitUntil { h.gps.current != null })
            fix(51.125)
            check(h.waitUntil { h.dao.getPointCount(id) == 1 })
        }

        fun fix(lat: Double) {
            h.now += 100
            ShadowSystemClock.advanceBy(Duration.ofMillis(100))
            check(h.gps.current!!.trySend(Location("test").apply {
                time = h.now
                latitude = lat
                longitude = -0.1
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            }).isSuccess)
            check(h.waitUntil { recorder.driveState.value.currentLocation?.latitude == lat })
        }

        fun disconnect() {
            repeat(4) { first.rpm() }
            first.drop() // real STATE_DISCONNECTED, with a suspended reader and lines still queued
            check(conn.frameAttempt == 1 && first.core.delivery.read().lines >= 5)
        }

        fun replace() {
            // Only the IO producer runs. The next phase the paused collector can read
            // is equal to its previous one, even though the transport changed.
            reader.runCurrent()
            check(conn.state.value == AdapterState.Reconnecting)
            reader.advanceTimeBy(1_000)
            reader.runCurrent()
            check(opens == 2 && conn.frameAttempt == 2 && conn.state.value == AdapterState.Connected)
            next.rpm()
            reader.runCurrent()
            serviceQueue.runCurrent()
            check(live.readings.value.rpm == 762.0)
        }

        fun stop() {
            if (::service.isInitialized) {
                val job = checkNotNull((field(service, "scope").get(service) as CoroutineScope).coroutineContext[kotlinx.coroutines.Job])
                try {
                    h.join(recorder.stopDrive())
                    service.stopConnection(LinkStopReason.USER_DISCONNECT)
                } finally {
                    // This scope is on the fixture's virtual scheduler: drain its cancellation before
                    // TestServices.destroyAll() waits for the parent job on the main looper.
                    job.cancel()
                    check(h.waitUntil {
                        reader.runCurrent()
                        serviceQueue.runCurrent()
                        shadowOf(android.os.Looper.getMainLooper()).idle()
                        job.isCompleted
                    })
                }
            }
        }
    }

    private fun attempts(block: Attempts.() -> Unit) {
        check(activeAttempts == null)
        val pair = Attempts().also { activeAttempts = it }
        pair.start()
        pair.block()
    }

    @Test fun gattDisconnectClosesGpsBeforeBufferedFramesDrain() = attempts {
        disconnect()
        fix(62.875)
        // Wait for the recorder loop to consume the first dot, independently of the BLE reader.
        fix(63.875)
        val active = runBlocking { checkNotNull(recorder.snapshotActiveDrive()) }
        h.join(recorder.stopDrive())
        val saved = h.dao.getPoints(id)
        val exported = listOf(DriveExportBuilder.buildCsv(active.points), DriveExportBuilder.buildCsv(saved),
            DriveExportBuilder.buildGpx(h.dao.getDrive(id)!!, saved, "test"))
        assertEquals(listOf(51.125), saved.map { it.lat })
        assertTrue(exported.all { "51.125" in it && "62.875" !in it && "63.875" !in it })
        assertTrue(CanDataService.link.connectionEpoch != epoch)
    }

    @Test fun aConflatedRetryRestoresGpsExactlyOnceAndIgnoresObsoleteGatt() = attempts {
        disconnect()
        replace()
        val replacement = CanDataService.link.connectionEpoch
        fix(51.25)
        first.drop()
        first.close()
        fix(51.375)
        fix(51.5)
        fix(51.625) // wait for the previous fix to finish before STOP
        h.join(recorder.stopDrive())
        assertEquals(listOf(51.125, 51.25, 51.375, 51.5), h.dao.getPoints(id).take(4).map { it.lat })
        assertTrue(replacement != epoch)
        assertEquals(replacement, CanDataService.link.connectionEpoch)
    }

    @Test fun commandWatchCannotFollowAConflatedPhysicalReconnect() = attempts {
        val attempt = this
        var writes = 0
        val sender = object : FirmwareCommandSender {
            override suspend fun setDriveMode(mode: Int): Result<Unit> {
                writes++
                attempt.disconnect()
                attempt.replace()
                return Result.success(Unit)
            }
            override suspend fun setEscMode(mode: Int) = error("wrong command")
        }
        runTest {
            val outcome = executeDriveModeChange(sender, DriveMode.SPORT, DriveMode.NORMAL,
                state = {
                    val vs = live.readings.value
                    if (writes == 0) vs else vs.copy(driveMode = DriveMode.SPORT)
                        .markFresh(CanDecoder.modeRunTag(DriveMode.SPORT), "driveMode", CanDecoder.MODE_RUN_PREV_TAG,
                            CanDecoder.MODE_RESOLVED_PAIR_TAG, now = testScheduler.currentTime)
                }, clock = { testScheduler.currentTime }, firmwareLabel = { "synthetic" })
            assertEquals(1, writes)
            assertEquals(DriveCommandResult.ConnectionLost, outcome)
        }
    }

    @Test fun aContinuousStreamPreservesBothGpsAndCommandIdentity() = attempts {
        first.rpm()
        reader.runCurrent()
        serviceQueue.runCurrent()
        fix(51.25)
        check(h.waitUntil { h.dao.getPointCount(id) == 2 })
        assertEquals(epoch, CanDataService.link.connectionEpoch)
        assertEquals(listOf(51.125, 51.25), h.dao.getPoints(id).map { it.lat })
        h.join(recorder.stopDrive())
    }
}

package com.openrs.dash

import android.database.sqlite.SQLiteFullException
import android.location.Location
import android.os.SystemClock
import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.DriveDao
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePhase
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.PeakType
import com.openrs.dash.data.PointGap
import com.openrs.dash.data.gearReading
import com.openrs.dash.data.rpmReading
import com.openrs.dash.data.speedReadingKph
import com.openrs.dash.diagnostics.DriveExportBuilder
import com.openrs.dash.service.CanDataService
import com.openrs.dash.service.DriveRecorder
import com.openrs.dash.service.LinkSession
import com.openrs.dash.service.WeatherRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Synthetic 0x090 frames through the service's LinkSession, the real recorder and in-memory Room. */
@RunWith(RobolectricTestRunner::class)
@Config(application = OpenRSDashApp::class)
class TripRpmPeakTest {
    private val h = RecorderHarness()
    private val live get() = OpenRSDashApp.instance.liveTelemetry
    private val rec = DriveRecorder(h.app, live.readings, WeatherRepository(""), h.db, geocode = { _, _ -> null },
        locationSource = h.gps, clock = { h.now })
    private lateinit var session: LinkSession

    @Before fun connect() {
        CanDataService.link.requireManualConnect()
        CanDataService.recorderProvider = { rec }
        session = TestServices.create().newLinkSession(CanDataService.link.begin())
        live.setLink(true, false)
        session.onConnectionBack()
    }

    @After fun close() {
        TestServices.destroyAll()
        CanDataService.link.clearManualConnect()
        rec.cancel()
        h.close()
    }

    private fun start(): Long {
        val opened = h.gps.opened.get()
        with(h) { rec.recording() }
        check(h.waitUntil { h.gps.opened.get() > opened })
        return rec.driveState.value.driveId
    }

    private fun rpm(value: Int, nanos: Long = System.nanoTime(), at: Long = h.now,
                    elapsed: Long = SystemClock.elapsedRealtimeNanos()) {
        val word = value / 2
        session.onCanFrame(0x090, byteArrayOf(0, 0, 0, 0, (word shr 8).toByte(), word.toByte(), 0, 0),
            75.0, receivedMs = at, receivedNanos = nanos, elapsedNanos = elapsed)
    }

    private fun fix() {
        val n = rec.driveState.value.totalPointCount
        check(h.gps.current!!.trySend(Location("test").apply { time = h.now }).isSuccess)
        check(h.waitUntil { rec.driveState.value.totalPointCount == n + 1 })
    }

    private fun speed(kph: Int, nanos: Long = System.nanoTime(), at: Long = h.now) {
        val word = kph * 100
        session.onCanFrame(0x130, byteArrayOf(0, 0, 0, 0, 0, 0, (word shr 8).toByte(), word.toByte()),
            75.0, receivedMs = at, receivedNanos = nanos, elapsedNanos = SystemClock.elapsedRealtimeNanos())
    }

    // Real PCM parser, OBD merge and fix. Only the software conversion of 0x03EC is under test.
    private fun researchFix() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        val vs = live.readings.value
        val snapshot = vs.copy(controlReceipts = vs.controlReceipts.copy(
            obdNanos = System.nanoTime(), obdElapsedNanos = SystemClock.elapsedRealtimeNanos()))
        ObdResponseParser.parsePcmResponseAt(byteArrayOf(5, 0x62, 3, 0xEC.toByte(), 0xFB.toByte(), 0), snapshot, h.now) {
            live.onObdReply(it)
        }
        fix()
    }

    private fun checkResearch(id: Long, vararg expected: Triple<Int?, Double?, Int?>) {
        val points = h.dao.getPoints(id)
        val events = h.dao.getKnockEvents(id)
        assertEquals(expected.size, points.size)
        assertEquals(points.map { it.timestamp }, events.map { it.timestamp })
        assertTrue(events.all { it.krDeg == 2.5 })
        val csv = DriveExportBuilder.buildKnockCsv(events).lines().drop(2)
        expected.forEachIndexed { i, (rpm, speed, gear) ->
            assertEquals("fix $i RPM", rpm, points[i].rpmReading())
            assertEquals("fix $i speed", speed, points[i].speedReadingKph())
            assertEquals("fix $i gear", gear?.toString(), points[i].gearReading())
            assertEquals("research $i RPM", rpm ?: -1, events[i].rpm)
            assertEquals("research $i gear", gear ?: 0, events[i].gearEst)
            assertEquals(rpm?.toString().orEmpty(), csv[i].split(',')[2])
            assertEquals(gear?.toString().orEmpty(), csv[i].split(',')[6])
        }
    }

    private fun reverse(engaged: Boolean, nanos: Long = System.nanoTime()) {
        session.onCanFrame(0x080, byteArrayOf(if (engaged) 0x20 else 0, 0), 75.0,
            receivedMs = h.now, receivedNanos = nanos, elapsedNanos = SystemClock.elapsedRealtimeNanos())
    }

    @Test fun expiredReverseDuringPauseCannotSupplyGearToTheFixOrResearch() {
        val id = start()
        rec.pauseDrive()
        reverse(true)
        assertEquals("R", PointGap.liveGear(live.readings.value, h.now))
        rec.resumeDrive()
        val resumed = h.now
        for (offset in listOf(100L, 1000L)) {
            h.now = resumed + offset
            rpm(3000)
            speed(60)
        }
        h.now = resumed + 2200
        assertEquals(null, PointGap.liveGear(live.readings.value, h.now))
        researchFix()
        stop(id)
        val point = h.dao.getPoints(id).single()
        val event = h.dao.getKnockEvents(id).single()
        assertEquals(3000, point.rpmReading())
        assertEquals(60.0, point.speedReadingKph())
        assertEquals(3000, event.rpm)
        assertEquals(2.5, event.krDeg, 0.0)
        assertEquals(null to 0, point.gearReading() to event.gearEst)
        assertTrue(point.noReading!! and PointGap.GEAR != 0)
        assertEquals("", DriveExportBuilder.buildCsv(listOf(point)).lines()[2].split(',')[5])
        assertEquals("", DriveExportBuilder.buildKnockCsv(listOf(event)).lines()[2].split(',')[6])
    }

    @Test fun onlyANewReverseReceiptCanCrossResumeEvenInsideThePedalStampThrottle() {
        val id = start()
        rec.pauseDrive()
        reverse(true)
        val queued = System.nanoTime()
        rec.resumeDrive()
        h.now += 100
        rpm(3000)
        speed(60)
        researchFix()
        h.now += 100
        reverse(true, queued)
        researchFix()
        h.now += 100
        reverse(true)
        researchFix()
        h.now += 100
        reverse(false)
        researchFix()
        h.now += 100
        rpm(0)
        speed(0)
        researchFix()
        stop(id)
        val points = h.dao.getPoints(id)
        assertEquals(listOf(null, null, "R", "3", "N"), points.map { it.gearReading() })
        val events = h.dao.getKnockEvents(id)
        assertEquals(listOf(0, 0, 7, 3, 0), events.map { it.gearEst })
        assertEquals(0, points.last().rpmReading())
        assertEquals(0.0, points.last().speedReadingKph())
        assertEquals(0, events.last().rpm)
    }

    @Test fun anIndependentGearReportHasItsOwnIntervalAndExpiry() {
        reverse(true)
        val id = start()
        h.now += 100
        rpm(3000)
        speed(60)
        researchFix() // reverse predates START
        h.now += 100
        session.onCanFrame(0x230, byteArrayOf(0x20), 75.0, receivedMs = h.now,
            receivedNanos = System.nanoTime(), elapsedNanos = SystemClock.elapsedRealtimeNanos())
        assertEquals("2", PointGap.liveGear(live.readings.value, h.now))
        researchFix()
        h.now += 2001
        rpm(3000)
        speed(60)
        assertEquals(null, PointGap.liveGear(live.readings.value, h.now))
        researchFix()
        stop(id)
        checkResearch(id, Triple(3000, 60.0, null), Triple(3000, 60.0, 2), Triple(3000, 60.0, null))
    }

    @Test fun rejectedMotionCannotReappearInTheResearchRowOrMarkWhenWallTimeCatchesUp() {
        val id = start()
        rpm(810)
        rpm(1550, at = h.now + 1)
        h.now++
        speed(60)
        researchFix()
        assertEquals(1550.0, PointGap.liveRpm(live.readings.value, h.now))
        rec.addBookmark()
        check(h.waitUntil { h.dao.getBookmarks(id).size == 1 })
        assertEquals(810, stop(id).peakRpm)
        val mark = h.dao.getBookmarks(id).single()
        assertEquals(h.now, mark.timestamp)
        assertEquals(60.0, mark.speedKph, 0.0)
        assertEquals(-1, mark.rpm)
        checkResearch(id, Triple(null, 60.0, null))
    }

    @Test fun driveResearchRequiresAnAdmittedPairAcrossStartPauseAndQueuedDelivery() {
        rpm(3000)
        val id = start()
        speed(60)
        researchFix()
        rec.pauseDrive()
        rpm(3000)
        val queued = System.nanoTime()
        rec.resumeDrive()
        speed(60)
        h.now++
        researchFix()
        rpm(3000, queued)
        h.now++
        researchFix()
        // The same values and wall millisecond with a new receipt are eligible.
        rpm(3000)
        h.now++
        researchFix()
        live.resetPeaks()
        speed(60)
        h.now++
        researchFix()
        assertEquals(3000, stop(id).peakRpm)
        val gap = Triple(null, 60.0, null)
        checkResearch(id, gap, gap, gap, Triple(3000, 60.0, 3), gap)
    }

    @Test fun pausedAndFutureSpeedCannotSupplyTheGearForAFreshRpm() {
        val id = start()
        speed(60)
        rec.pauseDrive()
        speed(60)
        val queued = System.nanoTime()
        rec.resumeDrive()
        rpm(3000)
        researchFix()
        speed(60, queued)
        h.now++
        researchFix()
        speed(60, at = h.now + 1)
        h.now++
        researchFix()
        speed(60)
        h.now++
        researchFix()
        h.now += 2001
        rpm(3000)
        researchFix()
        stop(id)
        val gap = Triple(3000, null, null)
        checkResearch(id, gap, gap, gap, Triple(3000, 60.0, 3), gap)
    }

    @Test fun aMarkKeepsItsOwnAdmissionEvenWhenEditedAfterResumeAndAnotherReset() {
        val id = start()
        rpm(0)
        speed(0)
        fix()
        val zero = checkNotNull(rec.markNow())
        rec.pauseDrive()
        h.now += 300
        ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        rpm(3000)
        speed(60)
        val paused = checkNotNull(rec.markNow())
        rec.resumeDrive()
        val held = checkNotNull(rec.markNow())
        rpm(3000)
        speed(60)
        val fresh = checkNotNull(rec.markNow())
        live.resetPeaks()
        val reset = checkNotNull(rec.markNow())
        for ((name, mark) in listOf("zero" to zero, "paused" to paused, "held" to held, "fresh" to fresh, "reset" to reset))
            rec.addBookmark(name, mark)
        check(h.waitUntil { h.dao.getBookmarks(id).size == 5 })
        stop(id)
        val marks = h.dao.getBookmarks(id).associateBy { it.label }
        fun readings(name: String) = marks.getValue(name).run { rpm to speedKph }
        assertEquals(0 to 0.0, readings("zero"))
        assertEquals(3000 to 60.0, readings("fresh"))
        for (name in listOf("paused", "held", "reset")) assertEquals(name, -1 to -1.0, readings(name))
    }

    @Test fun sleepingMotionExpiresAndFreshIdenticalReportsRestartGearContinuity() {
        rpm(6800)
        speed(90)
        val first = checkNotNull(PointGap.gearReading(live.readings.value, h.now))
        ShadowSystemClock.advanceBy(Duration.ofMillis(2000))
        h.now += 1000
        val held = live.readings.value
        assertEquals(6800.0, PointGap.liveRpm(held, h.now))
        assertEquals(90.0, PointGap.liveSpeed(held, h.now))
        ShadowSystemClock.advanceBy(Duration.ofMillis(1500))
        assertEquals(listOf(null, null, null),
            listOf(PointGap.liveSpeed(held, h.now), PointGap.liveRpm(held, h.now), PointGap.liveGear(held, h.now)))
        speed(90)
        assertEquals(null, PointGap.liveGear(live.readings.value, h.now))
        rpm(6800)
        val resumed = checkNotNull(PointGap.gearReading(live.readings.value, h.now))
        assertEquals(false, resumed.follows(first))
    }

    @Test fun repeatedDirectGearExpiresByElapsedAgeDespiteWallCorrectionAndFreshMotion() {
        fun direct(data: Byte) {
            session.onCanFrame(0x230, byteArrayOf(data), 75.0, receivedMs = h.now,
                receivedNanos = System.nanoTime(), elapsedNanos = SystemClock.elapsedRealtimeNanos())
        }
        val id = start()
        val first = h.now
        direct(0x40)
        h.now += 500
        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
        direct(0x40)
        assertEquals(first, live.readings.value.fieldLastUpdateMs["gear"])

        // Only the repeated receipt is current. The simulated RPM/speed pair would estimate third.
        h.now += 1700
        ShadowSystemClock.advanceBy(Duration.ofMillis(1700))
        rpm(3000)
        speed(60)
        assertEquals("4", PointGap.liveGear(live.readings.value, h.now))
        researchFix()

        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
        h.now += 100 // Wall clock corrected back 400 ms. The repeat looks 1.8 s old but is over 2 s old.
        rpm(3000)
        speed(60)
        assertEquals(null, PointGap.liveGear(live.readings.value, h.now))
        researchFix()
        h.now += 100
        direct(0x00)
        rpm(0)
        speed(0)
        researchFix()
        stop(id)

        val points = h.dao.getPoints(id)
        val events = h.dao.getKnockEvents(id)
        assertEquals(points.map { it.timestamp }, events.map { it.timestamp })
        assertEquals(listOf("4", null, "N"), points.map { it.gearReading() })
        assertEquals(listOf(4, 0, 0), events.map { it.gearEst })
        assertEquals(listOf(3000, 3000, 0), events.map { it.rpm })
        assertEquals(listOf(60.0, 60.0, 0.0), points.map { it.speedReadingKph() })
        assertEquals(0, points.last().rpmReading())
    }

    private fun stop(id: Long): DriveEntity {
        h.join(rec.stopDrive())
        return h.dao.getDrive(id)!!
    }

    /** The service has published the frame to DRIVE but has not yet called the recorder. */
    private fun <T> duringPeakDelivery(value: Int = 1678, at: Long = h.now, nanos: Long = System.nanoTime(),
                                       phase: DrivePhase = DrivePhase.RECORDING,
                                       command: () -> T): T = runBlocking {
        val hold = RecorderHarness.Hold("RPM callback")
        val delivery = async(Dispatchers.Default) {
            val worker = Thread.currentThread()
            val previous = live.readings.value
            CanDataService.recorderProvider = {
                // The recorder also supplies the interval before decode. Hold only the delivery
                // of this published report, including a second line with the same receipt time.
                val published = live.readings.value
                if (Thread.currentThread() === worker && published !== previous && published.controlReceipts.rpmReceiptNanos == nanos &&
                    published.rpm == value.toDouble()) {
                    hold.entered.countDown()
                    check(hold.release.await(10, TimeUnit.SECONDS))
                }
                rec
            }
            try { rpm(value, nanos, at) } finally { CanDataService.recorderProvider = { rec } }
        }
        try {
            hold.awaitEntered()
            assertEquals(value.toDouble(), live.readings.value.rpm, 0.0)
            if (value == 1678) assertEquals(1678.0, live.readings.value.session.peakRpm, 0.0)
            assertEquals(phase, rec.driveState.value.phase)
            command()
        } finally {
            hold.release.countDown()
            delivery.await()
        }
    }

    @Test fun activeExportAndStopIncludeTheSamePublishedPeakWithoutGps() {
        val id = start()
        rpm(810)
        h.now += 10
        val (snapshot, saving) = duringPeakDelivery {
            val active = runBlocking { checkNotNull(rec.snapshotActiveDrive()) }
            active to rec.stopDrive()
        }
        h.join(saving)
        assertEquals(1678, h.dao.getDrive(id)!!.peakRpm)
        assertEquals(1678.0, rec.driveState.value.peakRpm, 0.0)
        assertTrue(snapshot.second.isEmpty())
        assertEquals(1678, snapshot.first.peakRpm)
        val profile = JSONObject(DriveExportBuilder.buildProfileJson(snapshot.first, snapshot.second))
        assertEquals(1678, profile.getJSONObject("drive").getInt("peakRpm"))
        assertTrue(DriveExportBuilder.buildSummary(snapshot.first, snapshot.second).contains("Peak RPM    : 1678"))
    }

    @Test fun publishedPeakSurvivesPeakResetThenStop() = resetWhilePublished(false, false)
    @Test fun publishedPeakSurvivesSessionResetThenStop() = resetWhilePublished(true, false)
    @Test fun publishedPeakSurvivesPeakResetThenPause() = resetWhilePublished(false, true)
    @Test fun publishedPeakSurvivesSessionResetThenPause() = resetWhilePublished(true, true)

    private fun resetWhilePublished(sessionReset: Boolean, pause: Boolean) {
        val id = start()
        rpm(810)
        h.now += 10
        val saving = duringPeakDelivery {
            if (sessionReset) live.userReset() else live.resetPeaks()
            assertEquals(0.0, live.readings.value.session.peakRpm, 0.0)
            if (pause) {
                rec.pauseDrive()
                assertEquals(DrivePhase.PAUSED, rec.driveState.value.phase)
            }
            rec.stopDrive()
        }
        h.join(saving)
        assertEquals(1678, h.dao.getDrive(id)!!.peakRpm)
    }

    @Test fun aResetAfterDeliveryKeepsTheDrivePeakButNotAnOlderQueuedFrame() {
        val id = start()
        rpm(810)
        rpm(1678)
        val beforePeaks = System.nanoTime()
        live.resetPeaks()
        rpm(3600, beforePeaks)
        fix()
        val beforeSession = System.nanoTime()
        live.userReset()
        rpm(4800, beforeSession)
        h.now++
        fix()
        assertEquals(1678, stop(id).peakRpm)
        assertTrue(h.dao.getPoints(id).all { it.rpmReading() == null })
    }

    @Test fun aRejectedFutureReceiptCannotReturnViaAFixOrCheckpoint() {
        val id = start()
        rpm(810)
        rpm(1550, at = h.now + 1)
        assertEquals(810.0, rec.driveState.value.peakRpm, 0.0)
        h.now++
        fix()
        check(h.waitUntil { h.dao.getDrive(id)!!.peakRpm > 0 })
        val checkpoint = h.dao.getDrive(id)!!.peakRpm
        val active = runBlocking { checkNotNull(rec.snapshotActiveDrive()).first.peakRpm }
        val saved = stop(id).peakRpm
        assertEquals(listOf(810, 810, 810), listOf(checkpoint, active, saved))
        assertEquals(null, h.dao.getPoints(id).single().rpmReading())
    }

    @Test fun sameRpmInAFreshReportAfterARejectedFutureReceiptCanBeSaved() {
        val id = start()
        rpm(810)
        rpm(1550, at = h.now + 1)
        h.now++
        fix()
        rpm(1550)
        h.now++
        fix()
        assertEquals(1550, stop(id).peakRpm)
        assertEquals(listOf(null, 1550), h.dao.getPoints(id).map { it.rpmReading() })
    }

    @Test fun aDelayedCallbackCannotCrossStopAndTheNextStart() {
        val id = start()
        rpm(810)
        val second = duringPeakDelivery {
            h.join(rec.stopDrive())
            start()
        }
        fix()
        rpm(1400)
        assertEquals(1400, stop(second).peakRpm)
        assertEquals(1678, h.dao.getDrive(id)!!.peakRpm)
        assertEquals(null, h.dao.getPoints(second).single().rpmReading())
    }

    @Test fun anExportFinishingDuringTheNextDriveKeepsItsOwnClosingPeak() = runBlocking {
        val hold = RecorderHarness.Hold("getPoints")
        val active = h.recorder(hold)
        CanDataService.recorderProvider = { active }
        active.onConnectionBack()
        with(h) { active.recording() }
        val first = active.driveState.value.driveId
        rpm(810)
        val export = async(Dispatchers.IO) { active.snapshotActiveDrive() }
        try {
            hold.awaitEntered()
            rpm(1678)
            h.join(active.stopDrive())
            with(h) { active.recording() }
            rpm(3400)
        } finally {
            hold.release.countDown()
        }
        val second = active.driveState.value.driveId
        val snapshot = export.await()?.first
        h.join(active.stopDrive())
        assertEquals(1678, h.dao.getDrive(first)!!.peakRpm)
        assertEquals(3400, h.dao.getDrive(second)!!.peakRpm)
        assertEquals(first, snapshot?.id)
        assertEquals(1678, snapshot?.peakRpm)
    }

    @Test fun admittedPeakSurvivesResetButDoesNotBecomeAFreshPoint() {
        val id = start()
        rpm(810)
        val saving = duringPeakDelivery {
            live.resetPeaks()
            fix()
            check(h.waitUntil { h.dao.getDrive(id)!!.peakRpm > 0 })
            assertEquals(1678, h.dao.getDrive(id)!!.peakRpm)
            live.userReset()
            assertEquals(1678, runBlocking { checkNotNull(rec.snapshotActiveDrive()).first.peakRpm })
            rec.stopDrive()
        }
        h.join(saving)
        assertEquals(null, h.dao.getPoints(id).single().rpmReading())
        assertEquals(1678, h.dao.getDrive(id)!!.peakRpm)
    }

    @Test fun anAdmittedReportCanAgeOutOfPointsWithoutLosingThePeak() {
        val id = start()
        rpm(810)
        duringPeakDelivery {
            h.now += 2001
            fix()
        }
        assertEquals(1678, stop(id).peakRpm)
        assertEquals(null, h.dao.getPoints(id).single().rpmReading())
    }

    private enum class Delivery { BEFORE, ACROSS, QUEUED }
    @Test fun rpmDeliveredBeforeRecordingPublicationCannotSeedTheDrive() = atRecordingBoundary(Delivery.BEFORE)
    @Test fun rpmPublishedBeforeRecordingWithCallbackAfterItCannotSeedTheDrive() = atRecordingBoundary(Delivery.ACROSS)
    @Test fun receiptQueuedRightBeforeRecordingPublicationCannotSeedTheDrive() = atRecordingBoundary(Delivery.QUEUED)

    /** Stop immediately before the real STARTING to RECORDING compare-and-set, after the insert.
     * Delegate to the original store so existing observers see exactly the production transitions. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private fun atRecordingBoundary(delivery: Delivery) {
        val hold = RecorderHarness.Hold("publish RECORDING")
        val field = DriveRecorder::class.java.getDeclaredField("_driveState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val store = field.get(rec) as MutableStateFlow<DriveState>
        field.set(rec, object : MutableStateFlow<DriveState> by store {
            override fun compareAndSet(expect: DriveState, update: DriveState): Boolean {
                if (expect.isStarting && update.phase == DrivePhase.RECORDING) {
                    hold.entered.countDown()
                    check(hold.release.await(10, TimeUnit.SECONDS))
                }
                return store.compareAndSet(expect, update)
            }
        })
        fun publish() {
            hold.release.countDown()
            check(h.waitUntil { h.gps.opened.get() > 0 })
            assertEquals(DrivePhase.RECORDING, rec.driveState.value.phase)
        }
        rpm(810)
        try {
            rec.startDrive()
            hold.awaitEntered()
            assertTrue(rec.driveState.value.isStarting)
            val receipt = System.nanoTime()
            when (delivery) {
                Delivery.BEFORE -> { rpm(1678, receipt); publish() }
                Delivery.ACROSS -> duringPeakDelivery(nanos = receipt, phase = DrivePhase.STARTING) { publish() }
                Delivery.QUEUED -> { publish(); rpm(1678, receipt) }
            }
        } finally {
            hold.release.countDown()
        }
        val id = rec.driveState.value.driveId
        fix()
        rpm(1400)
        assertEquals(1400, stop(id).peakRpm)
        assertEquals(null, h.dao.getPoints(id).single().rpmReading())
    }

    @Test fun afterRecordingIsVisibleTheFirstPeakBelongsToTheDriveEvenIfAnObserverBlocks() = runBlocking {
        val hold = RecorderHarness.Hold("first recording observer")
        val observer = async(Dispatchers.Unconfined) {
            rec.driveState.first { it.phase == DrivePhase.RECORDING }
            hold.entered.countDown()
            check(hold.release.await(10, TimeUnit.SECONDS))
        }
        val id: Long
        val saving = try {
            rec.startDrive()
            hold.awaitEntered()
            id = rec.driveState.value.driveId
            assertEquals(0, h.gps.opened.get())
            rpm(1678)
            assertEquals(1678.0, live.readings.value.session.peakRpm, 0.0)
            rec.stopDrive()
        } finally {
            hold.release.countDown()
            observer.cancel()
        }
        h.join(saving)
        assertEquals(1678, h.dao.getDrive(id)!!.peakRpm)
    }

    @Test fun manualStopKeepsThePublishedPeakWithoutGpsOrWaitingForTheCallback() {
        val id = start()
        rpm(810)
        h.now += 10
        val saving = duringPeakDelivery { rec.stopDrive() }
        rpm(3900) // after STOP
        h.join(saving)
        assertTrue(h.dao.getPoints(id).isEmpty())
        val saved = h.dao.getDrive(id)!!
        assertEquals(1678, saved.peakRpm)
        assertTrue(DriveExportBuilder.buildSummary(saved, emptyList()).contains("Peak RPM    : 1678"))
    }

    @Test fun manualPauseKeepsThePublishedPeakAndStopIgnoresLaterPausedFrames() {
        val id = start()
        rpm(810)
        h.now += 10
        duringPeakDelivery { rec.pauseDrive() }
        rpm(3900)
        assertEquals(1678, stop(id).peakRpm)
    }

    @Test fun stopKeepsTheSecondRpmLineOfOneBluetoothNotification() {
        val id = start()
        // BleGattCore.onNotify stamps every complete line in a notification with the same clocks.
        val receipt = System.nanoTime()
        rpm(810, receipt)
        val saving = duringPeakDelivery(nanos = receipt) { rec.stopDrive() }
        h.join(saving)
        assertEquals(1678, h.dao.getDrive(id)!!.peakRpm)
    }

    @Test fun resumeRetainsTheClosingPeakAndRequiresANewReceiptEvenForIdenticalRpm() {
        val id = start()
        rpm(810)
        h.now += 10
        duringPeakDelivery { rec.pauseDrive(); rec.resumeDrive() }
        rpm(1400)
        assertEquals(1678.0, rec.driveState.value.peakRpm, 0.0)
        rec.pauseDrive()
        val queued = System.nanoTime()
        rec.resumeDrive()
        rpm(2500, queued)
        assertEquals(1678.0, rec.driveState.value.peakRpm, 0.0)
        rpm(2500)
        assertEquals(2500, stop(id).peakRpm)
    }

    @Test fun pauseAndStopCannotPromoteIneligibleOrAlreadyRejectedReceipts() {
        val id = start()
        rpm(810)
        duringPeakDelivery(7950) {
            assertTrue(!live.readings.value.recordRpm)
            rec.pauseDrive()
        }
        rec.resumeDrive()
        rpm(810)
        duringPeakDelivery(1450, at = h.now - 2001) { rec.pauseDrive() }
        rec.resumeDrive()
        val queued = System.nanoTime()
        live.resetPeaks()
        duringPeakDelivery(1500, nanos = queued) { rec.pauseDrive() }
        rec.resumeDrive()
        rpm(1550, at = h.now + 1)
        h.now++ // the command must not reconsider a callback already rejected as future-dated
        assertEquals(810, stop(id).peakRpm)
    }

    @Test fun acceptedBetweenFixesReachesExportAndStopWhileTheIsolatedSpikeDoesNot() {
        val id = start()
        rpm(810)
        fix()
        h.now += 10
        rpm(1678)
        h.now++
        rpm(810)
        h.now += 10
        rpm(7950)
        assertEquals(7950.0, live.readings.value.rpm, 0.0)
        assertEquals(1678.0, live.readings.value.session.peakRpm, 0.0)
        h.now++
        rpm(844)
        assertEquals(1678.0, rec.driveState.value.peakRpm, 0.0)
        h.now += 978
        fix()
        val exported = runBlocking { rec.snapshotActiveDrive() }!!
        val markers = rec.driveState.value.peakEvents
        val saved = stop(id)
        assertEquals(listOf(810, 844), h.dao.getPoints(id).map { it.rpmReading() })
        assertEquals("STOP", 1678, saved.peakRpm)
        assertEquals("active export", 1678, exported.first.peakRpm)
        val profile = JSONObject(DriveExportBuilder.buildProfileJson(exported.first, exported.second))
        assertEquals(1678, profile.getJSONObject("drive").getInt("peakRpm"))
        assertTrue(DriveExportBuilder.buildSummary(saved, exported.second).contains("Peak RPM    : 1678"))
        assertEquals(844.0, markers.single { it.type == PeakType.RPM }.value, 0.0)
    }

    @Test fun tripOwnsOnlyFramesReceivedDuringItsActiveIntervals() {
        rpm(4200)
        val id = start()
        fix() // recent, but from before START
        rpm(1300)
        rec.pauseDrive()
        rpm(4700)
        val queued = System.nanoTime()
        rec.resumeDrive()
        rpm(4900, queued) // drained after RESUME in the same wall millisecond
        h.now++
        fix()
        rpm(1500)
        val beforeReset = System.nanoTime()
        live.resetPeaks()
        rpm(5200, beforeReset)
        h.now++
        fix()
        rpm(5300, at = h.now - 2_001)
        rpm(5400, elapsed = SystemClock.elapsedRealtimeNanos() - 2_000_000_001L)
        session.onCanFrame(0x090, ByteArray(5), 75.0)
        rpm(5450, at = h.now + 1)
        val beforeUserReset = System.nanoTime()
        live.userReset()
        rpm(5460, beforeUserReset)
        live.setLink(false, true)
        rpm(5500)
        session.onConnectionLost(h.now)
        val offline = System.nanoTime()
        live.setLink(true, false)
        session.onConnectionBack()
        rpm(5600, offline)
        val saving = rec.stopDrive()
        rpm(5700)
        val next = start()
        rpm(1400)
        assertEquals(1400, runBlocking { rec.snapshotActiveDrive() }!!.first.peakRpm)
        h.join(saving)
        assertEquals(1500, h.dao.getDrive(id)!!.peakRpm)
        assertTrue(h.dao.getPoints(id).all { it.rpmReading() == null })
        assertEquals(1400, stop(next).peakRpm)
        assertTrue(h.dao.getPoints(next).isEmpty())
    }

    @Test fun checkpointAndOrphanKeepTheAcceptedPeakWithoutInventingAPoint() {
        val id = start()
        rpm(2500)
        rpm(1400)
        fix()
        check(h.waitUntil { h.dao.getDrive(id)!!.peakRpm > 0 })
        val checkpoint = h.dao.getDrive(id)!!
        assertEquals(0L, checkpoint.endTime)
        assertEquals(2500, checkpoint.peakRpm)
        rec.cancel() // the open checkpoint and the sampled point are all the next recorder can see
        h.now++
        h.recorder()
        check(h.waitUntil { h.dao.getDrive(id)!!.endTime != 0L })
        assertEquals(1400, h.dao.getPoints(id).single().rpmReading())
        assertEquals(2500, h.dao.getDrive(id)!!.peakRpm)
    }

    @Test fun reconnectWaitsForResumeAndStoppingPausedKeepsTheEarlierHigh() {
        val id = start()
        rec.onAutoRecordSwitched(true)
        rpm(2900)
        session.onConnectionLost(h.now)
        assertEquals(DrivePhase.PAUSED, rec.driveState.value.phase)
        session.onConnectionBack()
        rpm(4800)
        session.onVehicleState(live.readings.value) { 0L }
        assertEquals(DrivePhase.RECORDING, rec.driveState.value.phase)
        fix()
        rpm(1400)
        rec.pauseDrive()
        rpm(5100)
        assertEquals(2900, stop(id).peakRpm)
        assertEquals(null, h.dao.getPoints(id).single().rpmReading())
    }

    @Test fun reconnectDuringRecordingPublicationResumesOnceAndNeedsAFreshReceipt() = runBlocking {
        val insert = RecorderHarness.Hold("insertDrive")
        val published = RecorderHarness.Hold("first recording observer")
        val active = h.recorder(insert, autoRecord = true)
        CanDataService.recorderProvider = { active }
        active.onConnectionBack()
        val observer = async(Dispatchers.Unconfined) {
            active.driveState.first { it.phase == DrivePhase.RECORDING }
            published.entered.countDown()
            check(published.release.await(10, TimeUnit.SECONDS))
        }
        try {
            active.startDrive()
            insert.awaitEntered()
            session.onConnectionLost(h.now)
            session.onConnectionBack()
            insert.release.countDown()
            published.awaitEntered()
            rpm(4800) // the engine report that ends the link pause cannot seed the peak
            session.onVehicleState(live.readings.value) { 0L }
        } finally {
            insert.release.countDown()
            published.release.countDown()
            observer.cancel()
        }
        check(h.waitUntil { h.gps.opened.get() == 1 })
        assertEquals(DrivePhase.RECORDING, active.driveState.value.phase)
        assertEquals(1L, active.driveState.value.recordingInterval)
        rpm(1400)
        val id = active.driveState.value.driveId
        h.join(active.stopDrive())
        assertEquals(1400, h.dao.getDrive(id)!!.peakRpm)
    }

    @Test fun framesFromTheStartingPhaseCannotSeedTheTripEvenWhenDrainedLater() {
        val hold = RecorderHarness.Hold("insertDrive")
        val held = h.recorder(hold)
        CanDataService.recorderProvider = { held }
        held.onConnectionBack()
        held.startDrive()
        hold.awaitEntered()
        val queued = try {
            assertEquals(DrivePhase.STARTING, held.driveState.value.phase)
            rpm(3500)
            System.nanoTime()
        } finally {
            hold.release.countDown()
        }
        check(h.waitUntil { held.driveState.value.phase == DrivePhase.RECORDING })
        rpm(4500, queued)
        rpm(1600)
        val id = held.driveState.value.driveId
        h.join(held.stopDrive())
        assertEquals(1600, h.dao.getDrive(id)!!.peakRpm)
    }

    @Test fun aBlockedPointInsertCannotExtendTheRecoveryCheckpointBeyondItsLastFix() {
        val hold = RecorderHarness.Hold("insertPoints")
        val held = h.recorder(hold)
        CanDataService.recorderProvider = { held }
        held.onConnectionBack()
        with(h) { held.recording() }
        val id = held.driveState.value.driveId
        check(h.waitUntil { h.gps.current != null })
        rpm(2100)
        h.vs.value = live.readings.value
        check(h.gps.current!!.trySend(Location("test").apply { time = h.now }).isSuccess)
        hold.awaitEntered()
        try {
            h.now += 100
            rpm(4600)
            assertEquals(4600.0, held.driveState.value.peakRpm, 0.0)
        } finally {
            hold.release.countDown()
        }
        check(h.waitUntil { h.dao.getDrive(id)!!.peakRpm > 0 })
        val checkpoint = h.dao.getDrive(id)!!
        h.join(held.stopDrive())
        assertEquals(4600, h.dao.getDrive(id)!!.peakRpm)
        assertEquals(2100, checkpoint.peakRpm)
    }

    @Test fun delayedProviderFixCannotBackdateMotionAndRecoveryPeak() = delayedProviderFix(recover = true)
    @Test fun delayedProviderFixKeepsLaterBetweenFixPeakAtStop() = delayedProviderFix(recover = false)

    private fun delayedProviderFix(recover: Boolean) {
        val id = start()
        fun tick(ms: Long) {
            h.now += ms
            ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
        }
        fun deliver(acquired: Long, acquiredWall: Long, lat: Double) {
            check(h.gps.current!!.trySend(Location("test").apply {
                latitude = lat
                longitude = -0.1
                time = acquiredWall
                elapsedRealtimeNanos = acquired
            }).isSuccess)
        }
        tick(100)
        rpm(2100)
        speed(40)
        deliver(SystemClock.elapsedRealtimeNanos(), h.now, 51.125)
        check(h.waitUntil { h.dao.getDrive(id)!!.peakRpm == 2100 })
        tick(DriveRecorder.CHECKPOINT_MS)
        rpm(2100)
        speed(40)
        val acquired = SystemClock.elapsedRealtimeNanos()
        val acquiredWall = h.now
        tick(4_900)
        rpm(4600)
        speed(0)
        tick(100)
        val observedWall = h.now
        deliver(acquired, acquiredWall, 51.25)
        check(h.waitUntil { h.dao.getPointCount(id) == 2 && h.dao.getDrive(id)!!.peakRpm == 4600 })
        val points = h.dao.getPoints(id)
        val observed = points.last()
        val openCheckpoint = h.dao.getDrive(id)!!
        assertEquals(0L, openCheckpoint.endTime)
        // The later, valid receipt belongs to the callback observation, never the earlier GPS time.
        val final = if (recover) {
            // A real later live peak has no durable fix and cannot extend restart recovery.
            tick(200)
            rpm(5200)
            assertEquals(5200.0, rec.driveState.value.peakRpm, 0.0)
            rec.cancel()
            h.recorder()
            check(h.waitUntil { h.dao.getDrive(id)!!.endTime != 0L })
            h.dao.getDrive(id)!!
        } else {
            tick(200)
            rpm(5200)
            stop(id)
        }
        assertEquals("callback observation, not GPS acquisition", observedWall, observed.timestamp)
        assertEquals(4600, observed.rpmReading())
        assertEquals(0.0, observed.speedReadingKph())
        assertEquals(4600, openCheckpoint.peakRpm)
        assertTrue(points.first().id < observed.id)
        assertTrue(points.first().timestamp < observed.timestamp)
        val csv = DriveExportBuilder.buildCsv(points).trimEnd().lines().last().split(',')
        assertEquals(listOf(observedWall.toString(), "51.250000", "-0.100000", "0.00", "4600"), csv.take(5))
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(observedWall))
        val gpx = DriveExportBuilder.buildGpx(final, points, "test")
        assertTrue("The same timed coordinate in GPX", "<trkpt lat=\"51.25\" lon=\"-0.1\">\n        <time>$iso</time>" in gpx)
        assertEquals(if (recover) observedWall else h.now, final.endTime)
        assertEquals(if (recover) 4600 else 5200, final.peakRpm)
    }

    private enum class AfterLoss { RESTART, STOP, NEXT_FIX }

    @Test fun failedPointInsertCannotAdvanceTheRecoveredPeak() = loseSecondFix(AfterLoss.RESTART)

    @Test fun anInterruptedOutsideDrainCannotAdvanceTheRecoveredPeak() = loseSecondFix(AfterLoss.RESTART, external = true)

    @Test fun aFailedPointDoesNotDiscardTheLivePeakAtStop() = loseSecondFix(AfterLoss.STOP)

    @Test fun nextDurableFixCanCheckpointThePeakAfterAnInsertFailure() = loseSecondFix(AfterLoss.NEXT_FIX)

    /** The first fix and its checkpoint land. Only the second point write is lost. */
    private fun loseSecondFix(after: AfterLoss, external: Boolean = false) = runBlocking {
        val hold = RecorderHarness.Hold("outside point insert")
        val firstAt = h.now
        val dao = object : DriveDao by h.dao {
            override fun insertPoints(points: List<DrivePointEntity>) {
                if (points.single().timestamp != firstAt + DriveRecorder.CHECKPOINT_MS) return h.dao.insertPoints(points)
                if (external) {
                    hold.entered.countDown()
                    check(hold.release.await(10, TimeUnit.SECONDS))
                }
                throw SQLiteFullException("test: second fix lost")
            }
        }
        // emit returns after the loop finishes its checkpoint decision, even when it skips the write.
        val processed = Channel<Unit>(Channel.UNLIMITED)
        val gps = object : DriveRecorder.LocationSource by h.gps {
            override fun updates() = flow {
                h.gps.updates().collect {
                    emit(it)
                    processed.send(Unit)
                }
            }
        }
        val active = DriveRecorder(h.app, live.readings, WeatherRepository(""), h.db, dao,
            geocode = { _, _ -> null }, locationSource = gps, clock = { h.now })
        CanDataService.recorderProvider = { active }
        suspend fun writeFix() {
            h.gps.current!!.send(Location("test").apply { time = h.now })
            withTimeout(5_000) { processed.receive() }
        }
        try {
            active.onConnectionBack()
            with(h) { active.recording() }
            val id = active.driveState.value.driveId
            check(h.waitUntil { h.gps.current != null })
            rpm(2100)
            writeFix()
            assertEquals(2100, h.dao.getDrive(id)!!.peakRpm)
            // Run inline when the loop publishes the second point, before its own flush.
            val drain = if (external) async(Dispatchers.Unconfined) {
                active.driveState.first { it.totalPointCount == 2 }
                val job = checkNotNull(active.durabilityBarrier())
                hold.awaitEntered()
                job
            } else null
            h.now += DriveRecorder.CHECKPOINT_MS
            rpm(4600)
            rpm(1400)
            writeFix()
            val checkpoint = h.dao.getDrive(id)!!
            assertEquals(0L, checkpoint.endTime)
            assertEquals(firstAt, h.dao.getPoints(id).single().timestamp)
            assertEquals(4600.0, active.driveState.value.peakRpm, 0.0)
            if (after == AfterLoss.RESTART) {
                val writer = drain?.await()
                active.cancel()
                hold.release.countDown()
                writer?.join()
                h.now++
                h.recorder()
                check(h.waitUntil { h.dao.getDrive(id)!!.endTime != 0L })
                val recovered = h.dao.getDrive(id)!!
                assertEquals(firstAt, recovered.endTime)
                assertEquals("recovered peak at the first fix", 2100, recovered.peakRpm)
            } else {
                if (after == AfterLoss.NEXT_FIX) {
                    h.now += 1000
                    rpm(1400)
                    writeFix()
                    assertEquals(h.now, h.dao.getLastPointTimestamp(id))
                    assertEquals(4600, h.dao.getDrive(id)!!.peakRpm)
                }
                h.join(active.stopDrive())
                assertEquals(4600, h.dao.getDrive(id)!!.peakRpm)
            }
            assertEquals("open row while the second fix is missing", 2100, checkpoint.peakRpm)
        } finally {
            hold.release.countDown()
            active.cancel()
        }
    }

    @Test fun tcpPartialRpmReceivedDuringPauseCannotRaiseThePeakAfterResume() = partialRpm(false)
    @Test fun webSocketPartialRpmReceivedDuringPauseCannotRaiseThePeakAfterResume() = partialRpm(true)

    private fun partialRpm(ws: Boolean) {
        val id = start()
        rpm(2000)
        fix()
        rec.pauseDrive()
        val was = com.openrs.dash.diagnostics.DiagnosticLogger.sessionClock
        com.openrs.dash.diagnostics.DiagnosticLogger.sessionClock = { h.now }
        try {
            SplitWifi(ws, "t09080000C80007D00000").use {
                h.now += 10
                rec.resumeDrive()
                val line = it.finish()
                val (canId, data) = checkNotNull(com.openrs.dash.can.SlcanParser.parse(line.text))
                session.onCanFrame(canId, data, 75.0, receivedMs = line.wallMs,
                    receivedNanos = line.nanos, elapsedNanos = line.elapsedNanos)
                assertEquals(4000.0, live.readings.value.rpm, 0.0)
            }
            h.now += 10
            rpm(2000)
            fix()
            val saved = stop(id)
            assertEquals(listOf(2000, 2000), h.dao.getPoints(id).map { it.rpm })
            assertEquals(2000, saved.peakRpm)
        } finally { com.openrs.dash.diagnostics.DiagnosticLogger.sessionClock = was }
    }

    private fun deliverFix(lat: Double) {
        h.now += 100
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        check(h.gps.current!!.trySend(Location("test").apply {
            time = h.now
            latitude = lat
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }).isSuccess)
        check(h.waitUntil { rec.driveState.value.currentLocation?.latitude == lat })
    }

    @Test fun handshakeBeforeConnectedPublicationCannotRecordUnderThePreviousLink() {
        val id = start()
        deliverFix(51.125)
        check(h.waitUntil { h.dao.getPointCount(id) == 1 })
        // The stream can end before any state observer sees disconnection.
        session.onStreamEnd()
        deliverFix(61.875)
        assertEquals(null, rec.logPosition())
        session.onConnectionBack()
        // Same job, no final loss callback. Handshake can beat the collector's phase publication.
        session.onHandshake()
        assertTrue(live.readings.value.isConnected)
        deliverFix(62.875)
        session.onConnectionBack()
        deliverFix(51.25)
        check(h.waitUntil { h.dao.getPoints(id).any { it.lat == 51.25 } })
        h.join(rec.stopDrive())
        assertEquals(listOf(51.125, 51.25), h.dao.getPoints(id).map { it.lat })
    }

    @Test fun lateConnectedAfterStreamEndRequiresAnotherHandshakeBeforeGps() {
        val id = start()
        // The state collector picked up CONNECTED, then the reader ended before
        // the collector could notify the recorder. No later handshake yet.
        session.onHandshake()
        session.onStreamEnd()
        session.onConnectionBack()
        assertTrue(live.readings.value.isConnected)
        deliverFix(61.625)
        session.onHandshake()
        session.onConnectionBack()
        deliverFix(51.25)
        check(h.waitUntil { h.dao.getPoints(id).any { it.lat == 51.25 } })
        h.join(rec.stopDrive())
        assertEquals(listOf(51.25), h.dao.getPoints(id).map { it.lat })
    }
}

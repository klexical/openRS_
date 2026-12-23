package com.openrs.dash

import android.location.Location
import android.os.SystemClock
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.service.forRecording
import com.openrs.dash.diagnostics.DriveExportBuilder
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * #722 (the owner's decision: a stored car value is a current reading or empty) — #515 did this for speed; RPM, throttle,
 * the two G values, wheel speeds, brake pressure, steering, the gear and the tyre readings were still stored as held
 * when their frames or polls stopped with the link up, and the drive's peak RPM, peak lateral G and score read them.
 * The real DriveRecorder on an in-memory Room database, fixes through its own loop, the recorder's clock set by the test
 * (RecorderHarness), as RecorderStaleSpeedTest.
 */
@RunWith(RobolectricTestRunner::class)
class RecorderHeldValuesTest {

    private val h = RecorderHarness()
    @After fun tearDown() = h.close()

    @Test fun aFuelDropAcrossSuspendDoesNotCountAsRecordedConsumption() = maskedFuelGap(true)
    @Test fun heldFuelExpiresAcrossSuspendBeforeTheNextFix() = maskedFuelGap(false)

    private fun maskedFuelGap(replaceFuel: Boolean) {
        val awake = System.nanoTime()
        fun report(pct: Double, awakeMs: Long) {
            val old = h.vs.value
            h.vs.value = CanDecoder.stampFresh(0x380, old, old.copy(fuelLevelPct = pct), h.now,
                awake + awakeMs * 1_000_000L, SystemClock.elapsedRealtimeNanos())
        }
        report(70.0, 0)
        val rec = with(h) { recorder().recording() }
        val id = rec.driveState.value.driveId
        check(h.waitUntil { h.gps.opened.get() > 0 })
        fun movingFix(i: Int) {
            h.vs.value = h.vs.value.markFresh("speedKph", now = h.now)
            check(h.gps.current!!.trySend(fix(i * 20)).isSuccess)
            check(h.waitUntil { rec.driveState.value.totalPointCount == i + 1 })
        }
        movingFix(0)
        ShadowSystemClock.advanceBy(Duration.ofMillis(3500))
        h.now += 500
        if (replaceFuel) report(68.0, 500)
        movingFix(1)
        h.join(rec.stopDrive())
        val drive = h.dao.getDrive(id)!!
        assertEquals(listOf(70.0, if (replaceFuel) 68.0 else -1.0), h.dao.getPoints(id).map { it.fuelLevelPct })
        assertTrue(drive.distanceKm > 0.1)
        assertEquals(0.0, drive.fuelUsedL, 0.0)
        assertEquals(0.0, drive.fuelSpanKm!!, 0.0)
    }

    @Test fun pausedExportExpiresTheSameClimbAsStopWithoutChangingThermalPeaks() {
        val rec = with(h) { recorder().recording() }
        val id = rec.driveState.value.driveId
        check(h.waitUntil { h.gps.opened.get() > 0 })
        repeat(12) { i ->
            h.now += 1000
            h.vs.value = h.vs.value.copy(oilTempC = 90.0 + i).markFresh("oilTempC", now = h.now)
            check(h.gps.current!!.trySend(fix(i)).isSuccess)
            check(h.waitUntil { rec.driveState.value.totalPointCount == i + 1 })
        }
        rec.pauseDrive()
        fun snapshot() = runBlocking { checkNotNull(rec.snapshotActiveDrive()).first }
        assertTrue(JSONObject(snapshot().thermalPeaksJson!!).has("climbRateCPerMin"))
        h.now += 150_000
        val exported = snapshot()
        h.join(rec.stopDrive())
        val saved = h.dao.getDrive(id)!!
        assertEquals(101.0, exported.peakOilTempC, 0.0)
        assertEquals(false, JSONObject(saved.thermalPeaksJson!!).has("climbRateCPerMin"))
        assertEquals(saved.thermalPeaksJson, exported.thermalPeaksJson)
    }

    private fun fix(i: Int) = Location("t").apply {
        latitude = 51.5 + i * 1e-4; longitude = -0.1; bearing = 0f; speed = 20f; time = System.currentTimeMillis()
    }

    /**
     * One fix per second for [seconds] s. The car's frames arrive up to and including second [framesUntil] (receipt
     * stamps as CanDecoder writes them); after that VehicleState keeps changing only where [held] says so, with the old
     * stamps: values no frame sent.
     */
    private fun record(seconds: Int, framesUntil: Int, tyresAt: (Long) -> Long? = { it }, editEveryFrame: Boolean = false,
                       held: (Int, VehicleState) -> VehicleState = { _, s -> s }): Pair<DriveEntity, List<DrivePointEntity>> {
        val base = h.now
        fun state(i: Int): VehicleState {
            val t = base + i * 1_000L
            val live = VehicleState(isConnected = true, rpm = 3_000.0, speedKph = 60.0, throttlePct = 40.0, throttleHasSource = true,
                lateralG = 0.30, longitudinalG = -0.10, brakePressure = 12.0, steeringAngle = -8.0,
                wheelSpeedFL = 60.0, wheelSpeedFR = 60.1, wheelSpeedRL = 59.9, wheelSpeedRR = 60.2,
                tirePressLF = 36.0, tirePressRF = 36.5, tirePressLR = 35.0, tirePressRR = 35.5,
                tireTempLF = 30.0, tireTempRF = 31.0, tireTempLR = 29.0, tireTempRR = 28.0, lastUpdate = t)
                .carValuesCurrent(base + minOf(i, framesUntil) * 1_000L)
            val tyres = tyresAt(t)?.let { at -> listOf("LF", "RF", "LR", "RR").flatMap { listOf("tirePress$it" to at, "tireTemp$it" to at) } } ?: emptyList()
            val s = live.copy(fieldLastUpdateMs = live.fieldLastUpdateMs + tyres)
            // The held value differs only once the last frame is older than the 2 s limit: until then it is that frame's value
            return if (editEveryFrame || i > framesUntil + 2) held(i, s) else s
        }
        h.vs.value = state(0)
        val rec = with(h) { recorder().recording() }
        check(h.waitUntil { h.gps.opened.get() > 0 }) { "no location updates" }
        for (i in 0 until seconds) {
            h.now = base + i * 1_000L
            h.vs.value = state(i)
            val before = rec.driveState.value.totalPointCount
            h.gps.current!!.trySend(fix(i))
            check(h.waitUntil { rec.driveState.value.totalPointCount == before + 1 }) { "point $i not recorded" }
        }
        val id = rec.driveState.value.driveId
        h.join(rec.stopDrive())
        return h.dao.getDrive(id)!! to h.dao.getPoints(id)
    }

    @Test fun `a concurrent frame cannot invalidate the fix being timestamped`() {
        fun car(pct: Double, at: Long) = VehicleState(isConnected = true, speedKph = 60.0, fuelLevelPct = pct)
            .markFresh("speedKph", "fuelLevelPct", now = at)
        h.vs.value = car(70.0, h.now)
        val location = fix(0)
        lateinit var rec: com.openrs.dash.service.DriveRecorder
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        rec = with(h) {
            recorder(clock = {
                val now = h.now
                if (armed.get() && rec.driveState.value.currentLocation === location && armed.compareAndSet(true, false)) {
                    h.vs.value = car(68.0, now + 1)
                }
                now
            }).recording()
        }
        check(h.waitUntil { h.gps.opened.get() > 0 })
        val id = rec.driveState.value.driveId
        armed.set(true)
        h.gps.current!!.trySend(location)
        check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
        h.join(rec.stopDrive())
        assertEquals(68.0, h.vs.value.fuelLevelPct, 0.0)
        assertEquals(70.0, h.dao.getPoints(id).single().fuelLevelPct, 0.0)
    }

    @Test fun `resume before the first fix cannot charge fuel used during a pause`() {
        fun car(pct: Double) = VehicleState(isConnected = true, speedKph = 60.0, fuelLevelPct = pct)
            .markFresh("speedKph", "fuelLevelPct", now = h.now)
        h.vs.value = car(80.0)
        val rec = with(h) { recorder().recording() }
        check(h.waitUntil { h.gps.opened.get() > 0 })
        val id = rec.driveState.value.driveId
        rec.pauseDrive()
        h.now += 500
        rec.resumeDrive()
        repeat(3) { i ->
            h.now += 250
            if (i > 0) h.vs.value = car(78.0)
            h.gps.current!!.trySend(fix(i * 90))
            check(h.waitUntil { rec.driveState.value.totalPointCount == i + 1 })
        }
        h.join(rec.stopDrive())
        val drive = h.dao.getDrive(id)!!
        assertEquals(listOf(-1.0, 78.0, 78.0), h.dao.getPoints(id).map { it.fuelLevelPct })
        assertEquals(0.0, drive.fuelUsedL, 0.0)
        assertEquals(0.0, drive.avgFuelL100km, 0.0)
    }

    @Test fun `a backward clock step after resume does not block fresh fuel`() {
        h.now = 10_000_000
        val rec = with(h) { recorder().recording() }
        check(h.waitUntil { h.gps.opened.get() > 0 })
        val id = rec.driveState.value.driveId
        rec.pauseDrive()
        rec.resumeDrive()
        h.now -= 3_600_000L
        h.vs.value = VehicleState(isConnected = true, fuelLevelPct = 78.0).markFresh("fuelLevelPct", now = h.now)
        h.gps.current!!.trySend(fix(1))
        check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
        h.join(rec.stopDrive())
        assertEquals(78.0, h.dao.getPoints(id).single().fuelLevelPct, 0.0)
    }

    @Test fun `STOP includes the final accepted fix when it invalidates fuel during a suspended insert`() {
        val hold = RecorderHarness.Hold("insertKnockEvents")
        fun car(pct: Double) = VehicleState(isConnected = true, speedKph = 60.0, fuelLevelPct = pct)
            .markFresh("speedKph", "fuelLevelPct", now = h.now)
        h.vs.value = car(80.0)
        val rec = with(h) { recorder(hold).recording() }
        check(h.waitUntil { h.gps.opened.get() > 0 })
        val id = rec.driveState.value.driveId
        repeat(3) { i ->
            h.now += 500
            h.vs.value = car(if (i == 0) 80.0 else 78.0)
            h.gps.current!!.trySend(fix(i * 10))
            check(h.waitUntil { rec.driveState.value.totalPointCount == i + 1 })
        }
        assertTrue(rec.driveState.value.avgFuelL100km > 0.0)
        h.now += 500
        h.vs.value = car(-1.0).copy(ignCorrCyl1 = 2.0).markFresh("ignCorrCyl1", now = h.now)
        h.gps.current!!.trySend(fix(30))
        val stop = try {
            hold.awaitEntered()
            rec.stopDrive()
        } finally { hold.release.countDown() }
        h.join(stop)
        val points = h.dao.getPoints(id)
        assertEquals(4, points.size)
        assertEquals(-1.0, points.last().fuelLevelPct, 0.0)
        val drive = h.dao.getDrive(id)!!
        assertEquals(0.0, drive.fuelUsedL, 0.0)
        assertEquals(0.0, drive.fuelSpanKm!!, 0.0)
        assertEquals(0.0, drive.avgFuelL100km, 0.0)
        assertTrue(drive.distanceKm > 0.3)
    }

    @Test fun `an in-flight point cannot restore the previous interval after resume`() {
        val hold = RecorderHarness.Hold("insertKnockEvents")
        fun car(pct: Double) = VehicleState(isConnected = true, speedKph = 60.0, fuelLevelPct = pct)
            .markFresh("speedKph", "fuelLevelPct", now = h.now)
        h.vs.value = car(80.0)
        val rec = with(h) { recorder(hold).recording() }
        check(h.waitUntil { h.gps.opened.get() > 0 })
        h.now += 100
        h.vs.value = car(80.0).copy(ignCorrCyl1 = 2.0).markFresh("ignCorrCyl1", now = h.now)
        h.gps.current!!.trySend(fix(0))
        try {
            hold.awaitEntered()
            rec.pauseDrive()
            h.now += 500
            rec.resumeDrive()
        } finally { hold.release.countDown() }
        check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
        h.now += 250
        h.vs.value = car(78.0)
        h.gps.current!!.trySend(fix(90))
        check(h.waitUntil { rec.driveState.value.totalPointCount == 2 })
        val state = rec.driveState.value
        h.join(rec.stopDrive())
        assertEquals(0.0, state.cumulativeDistanceKm, 0.0)
        assertEquals(0.0, state.fuelUsedL, 0.0)
    }

    @Test fun `a skipped disconnected fix breaks fuel continuity even on a quick return`() {
        fun car(pct: Double) = VehicleState(isConnected = true, speedKph = 60.0, fuelLevelPct = pct)
            .markFresh("speedKph", "fuelLevelPct", now = h.now)
        h.vs.value = car(70.0)
        val rec = with(h) { recorder().recording() }
        check(h.waitUntil { h.gps.opened.get() > 0 })
        val id = rec.driveState.value.driveId
        for (i in 0..4) {
            h.now += 250
            h.vs.value = car(if (i < 2) 70.0 else 65.0).copy(isConnected = i != 2)
            val loc = fix(i)
            h.gps.current!!.trySend(loc)
            check(h.waitUntil { rec.driveState.value.currentLocation === loc })
            if (i != 2) check(h.waitUntil { rec.driveState.value.totalPointCount == (if (i < 2) i + 1 else i) })
            else h.settle()
        }
        h.join(rec.stopDrive())
        assertEquals(0.0, h.dao.getDrive(id)!!.fuelUsedL, 0.0)
    }

    @Test fun `a fuel gap between fixes still breaks the recorded span`() {
        val base = h.now
        var last = VehicleState()
        val (drive, points) = record(6, framesUntil = 99, editEveryFrame = true) { i, s ->
            val pct = if (i < 3) 70.0 else 68.0
            if (i == 0 || i >= 3) {
                val stamp = if (i == 3) base + 2500 else h.now
                last = CanDecoder.stampFresh(0x380, last, last.copy(fuelLevelPct = pct), stamp)
            }
            s.copy(fuelLevelPct = pct, controlReceipts = last.controlReceipts)
                .markFresh("fuelLevelPct", now = last.fieldLastUpdateMs.getValue("fuelLevelPct"))
        }
        assertEquals(listOf(70.0, 70.0, 70.0, 68.0, 68.0, 68.0), points.map { it.fuelLevelPct })
        assertEquals(0.0, drive.fuelUsedL, 0.0)
    }

    @Test fun `STOP cannot charge a fuel drop across signal loss`() {
        val (drive, points) = record(8, framesUntil = 99, editEveryFrame = true) { i, s ->
            s.copy(fuelLevelPct = if (i < 5) 70.0 else 65.0)
                .markFresh("fuelLevelPct", now = if (i in 2..4) h.now - 5000 else h.now)
        }
        assertEquals(-1.0, points[3].fuelLevelPct, 0.0)
        assertEquals(65.0, points.last().fuelLevelPct, 0.0)
        assertEquals(0.0, drive.fuelUsedL, 0.0)
        assertEquals(0.0, drive.avgFuelL100km, 0.0)
    }

    @Test fun `held temperatures and fuel are absent from points and peaks while other frames continue`() {
        val (drive, points) = record(6, framesUntil = 0) { _, s ->
            s.copy(oilTempC = 165.0, coolantTempC = 120.0, ambientTempC = 25.0,
                rduTempC = 110.0, ptuTempC = 105.0, fuelLevelPct = 70.0)
                .markFresh("oilTempC", "coolantTempC", "ambientTempC", "rduTempC", "ptuTempC", "fuelLevelPct",
                    now = h.now - 91_000L)
                .markFresh(CanDecoder.RPM_TAG, now = h.now)
        }
        val p = points.last()
        assertEquals(3000, p.rpm)
        assertEquals(listOf(-99.0, -99.0, -99.0, -99.0, -99.0, -1.0),
            listOf(p.oilTempC, p.coolantTempC, p.ambientTempC, p.rduTempC, p.ptuTempC, p.fuelLevelPct))
        assertEquals(-99.0, drive.peakOilTempC, 0.0)
        assertEquals(-99.0, drive.peakCoolantTempC, 0.0)
        assertEquals(-99.0, drive.endOilTempC, 0.0)
        assertEquals(-99.0, drive.endCoolantTempC, 0.0)
    }

    @Test fun `abrupt readings leave real Room gaps and independent PTU and intake stay usable`() {
        val (drive, points) = record(7, 6, editEveryFrame = true) { i, s ->
            fun frame(id: Int, prev: VehicleState, at: Long, c: Double): VehicleState {
                val decoded = if (id == 0x0F8) prev.copy(oilTempC = c, ptuTempC = 42.0)
                    else prev.copy(coolantTempC = c, intakeTempC = 23.0)
                return CanDecoder.stampFresh(id, prev, decoded, at)
            }
            val oil = frame(0x0F8, s, h.now - 70, 80.0)
            val both = frame(0x2F0, oil, h.now - 60, 90.0)
            if (i == 4 || i == 6) frame(0x2F0, frame(0x0F8, both, h.now, 91.0), h.now, 118.0) else both
        }
        assertEquals(80.0, drive.peakOilTempC, 0.0)
        assertEquals(90.0, drive.peakCoolantTempC, 0.0)
        assertEquals(-99.0, drive.endOilTempC, 0.0)
        assertEquals(-99.0, drive.endCoolantTempC, 0.0)
        for (i in listOf(4, 6)) {
            assertEquals(-99.0, points[i].oilTempC, 0.0)
            assertEquals(-99.0, points[i].coolantTempC, 0.0)
            assertEquals(42.0, points[i].ptuTempC, 0.0)
        }
        assertEquals(80.0, points[5].oilTempC, 0.0)
    }

    @Test fun `one extreme oil frame remains absent from history while PTU is still usable`() {
        val (drive, points) = record(6, framesUntil = 0) { i, s ->
            val oil = if (i == 4) 194.0 else 85.0
            s.copy(oilTempC = oil, ptuTempC = 62.0).markFresh("oilTempC", "ptuTempC", now = h.now)
        }
        assertEquals(85.0, drive.peakOilTempC, 0.0)
        assertEquals(-99.0, points[4].oilTempC, 0.0)
        assertEquals(62.0, points[4].ptuTempC, 0.0)
        assertEquals(85.0, points[5].oilTempC, 0.0)
    }

    private fun csvRows(points: List<DrivePointEntity>): List<Map<String, String>> {
        val lines = DriveExportBuilder.buildCsv(points).lines().filter { it.isNotBlank() }
        val header = lines[1].split(',')
        return lines.drop(2).map { header.zip(it.split(',')).toMap() }
    }

    private val carColumns = listOf("rpm", "gear", "wheel_fl_kph", "wheel_fr_kph", "wheel_rl_kph", "wheel_rr_kph",
        "lateral_g", "longitudinal_g", "brake_pressure", "steering_angle", "throttle_pct")

    @Test fun `frames stop after second 0 - later points store no car value, and the held ones reach no export or peak`() {
        // After the frames stop VehicleState still holds a 7,000 rpm, 1.4 g reading no frame sent
        val (drive, points) = record(8, framesUntil = 0) { _, s -> s.copy(rpm = 7_000.0, lateralG = 1.4, throttlePct = 100.0) }
        assertEquals(8, points.size)
        // Current while the receipt stamp is at most 2 s old (seconds 0, 1, 2), none after
        points.take(3).forEach { p ->
            assertEquals(0, p.noReading)
            assertEquals(3_000, p.rpm); assertEquals(0.30, p.lateralG, 0.0); assertEquals(60.1, p.wheelSpeedFR, 0.0)
        }
        points.drop(3).forEach { p ->
            assertEquals("every car value is marked as no reading", 0xFF, p.noReading)
            assertEquals("and the held value is not stored", 0, p.rpm)
            assertEquals(0.0, p.lateralG, 0.0); assertEquals(0.0, p.throttlePct, 0.0); assertEquals(0.0, p.wheelSpeedFL, 0.0)
            assertEquals("", p.gear)
        }

        val rows = csvRows(points)
        rows.take(3).forEach { r -> carColumns.forEach { c -> assertTrue("$c has a value while current", r.getValue(c).isNotEmpty()) } }
        rows.drop(3).forEach { r -> carColumns.forEach { c -> assertEquals("$c is empty once its frames stopped", "", r.getValue(c)) } }
        val gpx = DriveExportBuilder.buildGpx(drive, points, "20260101_000000")
        for (el in listOf("rpm", "lateralG", "longitudinalG", "brakePressure", "steeringAngle"))
            assertEquals("GPX $el elements", 3, Regex("<openrs:$el>").findAll(gpx).count())
        val rc = DriveExportBuilder.buildRaceChronoCsv(points).lines().drop(1).filter { it.isNotBlank() }.last().split(',')
        assertEquals("RaceChrono G, G, rpm, throttle, gear", listOf("", "", "", "", ""), rc.subList(5, 10))
        assertEquals("RaceChrono brake", "", rc.last())
        val ta = DriveExportBuilder.buildTrackAddictCsv(points).lines().drop(1).filter { it.isNotBlank() }.last().split(',')
        assertEquals("TrackAddict G, G, rpm, throttle, gear", listOf("", "", "", "", ""), ta.subList(4, 9))

        assertEquals("peak RPM from current readings only", 3_000, drive.peakRpm)
        assertEquals("peak lateral G from current readings only", 0.30, drive.peakLateralG, 1e-9)
        val peaks = org.json.JSONObject(DriveExportBuilder.buildProfileJson(drive, points)).getJSONArray("peaks")
            .let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.associate { it.getString("type") to it.getDouble("value") }
        assertEquals(3_000.0, peaks.getValue("RPM"), 0.0)
        assertEquals(0.30, peaks.getValue("LATERAL_G"), 1e-9)
        val colour = { p: DrivePointEntity -> com.openrs.dash.ui.trip.pointColor(p, com.openrs.dash.ui.trip.ColorMode.THROTTLE) }
        assertEquals("TRIP map: a point with no throttle reading is Dim", com.openrs.dash.ui.Dim, colour(points.last()))
    }

    @Test fun `control - frames at every fix store every value as before`() {
        val (drive, points) = record(6, framesUntil = 99)
        assertTrue(points.all { it.noReading == 0 })
        assertTrue(points.all { it.rpm == 3_000 && it.throttlePct == 40.0 && it.steeringAngle == -8.0 && it.brakePressure == 12.0 })
        assertTrue(csvRows(points).all { r -> carColumns.all { r.getValue(it).isNotEmpty() } })
        assertEquals(3_000, drive.peakRpm)
    }

    @Test fun `a car without 0x076 - the pedal's frames make the throttle a reading`() {
        val base = h.now
        h.vs.value = VehicleState(isConnected = true, accelPedalPct = 55.0, throttleHasSource = false, lastUpdate = base,
            fieldLastUpdateMs = mapOf(CanDecoder.PEDAL_TAG to base))
        val rec = with(h) { recorder().recording() }
        check(h.waitUntil { h.gps.opened.get() > 0 })
        h.gps.current!!.trySend(fix(0))
        check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
        val id = rec.driveState.value.driveId
        h.join(rec.stopDrive())
        val p = h.dao.getPoints(id).single()
        assertEquals(55.0, p.throttlePct, 0.0)
        assertEquals("throttle is a reading; the values with no frame are not", 0, p.noReading!! and com.openrs.dash.data.PointGap.THROTTLE)
        assertTrue(p.noReading!! and com.openrs.dash.data.PointGap.RPM != 0)
    }

    @Test fun `tyre readings older than a minute are stored as not received`() {
        val start = h.now
        val (_, points) = record(3, framesUntil = 99, tyresAt = { start - 61_000L })
        assertTrue(points.all { it.tirePressLF == -1.0 && it.tirePressRR == -1.0 && it.tireTempLF == -99.0 && it.tireTempRR == -99.0 })
        assertTrue(csvRows(points).all { it.getValue("tire_press_lf_psi") == "" && it.getValue("tire_temp_rr_c") == "" })
        val (_, current) = RecorderHeldValuesTest().let { other -> try { other.record(2, framesUntil = 99) } finally { other.tearDown() } }
        assertTrue(current.all { it.tirePressLF == 36.0 && it.tireTempRR == 28.0 })
    }

    @Test fun `a point recorded before this rule reads as recorded`() {
        val old = DrivePointEntity(driveId = 1, timestamp = 0, lat = 50.0, lng = 19.0, rpm = 4_200, gear = "3", lateralG = 0.5, throttlePct = 70.0)
        assertNull(old.noReading)
        val row = csvRows(listOf(old)).single()
        assertEquals("4200", row.getValue("rpm")); assertEquals("3", row.getValue("gear")); assertEquals("0.5000", row.getValue("lateral_g"))
        assertEquals("0.00", row.getValue("wheel_fl_kph"))
    }

    // The receipt stamps are wall-clock times: after the phone's clock steps back, arriving frames must still renew them
    @Test fun `frames arriving after the clock steps back are current readings`() {
        val rpmFrame = byteArrayOf(0, 0, 0xC8.toByte(), 0, 0x05, 0xDC.toByte(), 0, 0)
        fun frame(vs: VehicleState, now: Long) = CanDecoder.stampFresh(0x090, vs, CanDecoder.decode(0x090, rpmFrame, vs)!!, now)
        val t0 = 1_000_000_000L
        var vs = frame(VehicleState(isConnected = true), t0)
        assertEquals(0, com.openrs.dash.data.PointGap.of(vs, t0) and com.openrs.dash.data.PointGap.RPM)
        var now = t0 - 60_000L                               // the clock is set back a minute
        repeat(1_500) { vs = frame(vs, now); now += 20L }    // 0x090 every 20 ms for 30 s
        assertEquals("RPM frames are arriving", 0, com.openrs.dash.data.PointGap.of(vs, now) and com.openrs.dash.data.PointGap.RPM)
    }

    @Test fun maskedSuspendExpiresRecordedEndsAndClimbButKeepsPeaks() {
        val rec = with(h) { recorder().recording() }
        val id = rec.driveState.value.driveId
        check(h.waitUntil { h.gps.opened.get() > 0 })
        repeat(12) { i ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            h.now += 1000
            val elapsed = SystemClock.elapsedRealtimeNanos()
            val old = h.vs.value
            val oil = CanDecoder.stampFresh(CanDecoder.ID_ENGINE_TEMPS, old,
                old.copy(oilTempC = 90.0 + i, ptuTempC = 76.0), h.now, System.nanoTime(), elapsed)
            h.vs.value = CanDecoder.stampFresh(CanDecoder.ID_COOLANT, oil,
                oil.copy(coolantTempC = 85.0 + i, intakeTempC = 22.0), h.now, System.nanoTime(), elapsed)
            check(h.gps.current!!.trySend(fix(i)).isSuccess)
            check(h.waitUntil { rec.driveState.value.totalPointCount == i + 1 })
        }
        rec.pauseDrive()
        fun snapshot() = runBlocking { checkNotNull(rec.snapshotActiveDrive()).drive }
        val fresh = snapshot()
        assertEquals(101.0, fresh.endOilTempC, 0.0)
        assertTrue(JSONObject(fresh.thermalPeaksJson!!).has("climbRateCPerMin"))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(150))
        h.now += 1000
        val exported = snapshot()
        h.join(rec.stopDrive())
        val saved = h.dao.getDrive(id)!!
        assertEquals(101.0, h.vs.value.oilTempC, 0.0)
        for (drive in listOf(exported, saved)) {
            assertEquals(101.0, drive.peakOilTempC, 0.0)
            assertEquals(96.0, drive.peakCoolantTempC, 0.0)
            assertEquals(listOf(-99.0, -99.0, false), listOf(drive.endOilTempC, drive.endCoolantTempC,
                JSONObject(drive.thermalPeaksJson!!).has("climbRateCPerMin")))
        }
        assertEquals(saved.thermalPeaksJson, exported.thermalPeaksJson)
    }

    @Test fun recordedTemperaturesExpireAtTheirOwnElapsedLimitsAcrossOtherPolls() {
        val elapsed = 10_000_000_000L
        val base = VehicleState(isConnected = true)
        val oil = CanDecoder.stampFresh(CanDecoder.ID_ENGINE_TEMPS, base,
            base.copy(oilTempC = 91.0, ptuTempC = 72.0), h.now, System.nanoTime(), elapsed)
        val coolant = CanDecoder.stampFresh(CanDecoder.ID_COOLANT, oil,
            oil.copy(coolantTempC = 80.0, intakeTempC = 21.0), h.now, System.nanoTime(), elapsed)
        val air = CanDecoder.stampFresh(CanDecoder.ID_PCM_AMBIENT, coolant,
            coolant.copy(ambientTempC = 7.0), h.now, System.nanoTime(), elapsed)
        val rdu = ObdMerge.merge(air, air.copy(rduTempC = 66.0,
            controlReceipts = air.controlReceipts.copy(obdElapsedNanos = elapsed)).markFresh("rduTempC", now = h.now))
        val live = ObdMerge.merge(rdu, rdu.copy(shortFuelTrim = 0.5,
            controlReceipts = rdu.controlReceipts.copy(obdElapsedNanos = elapsed + 59_000_000_000L))
            .markFresh("shortFuelTrim", now = h.now))
        fun saved(after: Long) = live.forRecording(h.now + 1000L, elapsed + after).run {
            listOf(oilTempC, coolantTempC, ptuTempC, intakeTempC, ambientTempC, rduTempC)
        }
        assertEquals(listOf(91.0, 80.0, 72.0, 21.0, 7.0, 66.0), saved(60_000_000_000L))
        assertEquals(List(5) { -99.0 } + 66.0, saved(60_000_000_001L))
        assertEquals(List(5) { -99.0 } + 66.0, saved(90_000_000_000L))
        assertEquals(List(6) { -99.0 }, saved(90_000_000_001L))
    }
}

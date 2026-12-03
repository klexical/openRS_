package com.openrs.dash

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.location.Location
import androidx.room.Room
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.GpsFixDetail
import com.openrs.dash.diagnostics.DriveExportBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #814 (the owner's decision): a drive point keeps what its GPS fix said beside the position (altitude, speed,
 * bearing, accuracy), each only when the fix carried it, and the drive CSV and GPX carry them. Before, the recorder
 * stored latitude and longitude and dropped the rest. The real DriveRecorder on an in-memory Room database, fixes
 * through its own loop (RecorderHarness); every value here is made up.
 */
@RunWith(RobolectricTestRunner::class)
class GpsFixDetailStorageTest {

    private val h = RecorderHarness()
    @After fun tearDown() = h.close()

    private fun bareFix(i: Int) = Location("t").apply { latitude = 51.5 + i * 1e-4; longitude = -0.1; time = System.currentTimeMillis() }

    private fun fullFix(i: Int) = bareFix(i).apply {
        altitude = 123.4; mslAltitudeMeters = 77.5; speed = 12.5f; bearing = 271.5f; accuracy = 4.25f
    }

    /** One point per fix, through the recorder's loop; the drive and its stored points after STOP. */
    private fun record(vararg fixes: Location): Pair<DriveEntity, List<DrivePointEntity>> {
        h.vs.value = h.vs.value.carValuesCurrent(h.now)
        val rec = with(h) { recorder().recording() }
        check(h.waitUntil { h.gps.opened.get() > 0 }) { "no location updates" }
        fixes.forEachIndexed { i, fix ->
            h.now += 1_000L
            val before = rec.driveState.value.totalPointCount
            h.gps.current!!.trySend(fix)
            check(h.waitUntil { rec.driveState.value.totalPointCount == before + 1 }) { "point $i not recorded" }
        }
        val id = rec.driveState.value.driveId
        h.join(rec.stopDrive())
        return h.dao.getDrive(id)!! to h.dao.getPoints(id)
    }

    private fun csvRows(csv: String): List<Map<String, String>> {
        val lines = csv.lines().filter { it.isNotBlank() }
        val header = lines[1].split(',')
        return lines.drop(2).map { row -> row.split(',').also { assertEquals(header.size, it.size) }.let { header.zip(it).toMap() } }
    }

    private val gpsColumns = listOf("gps_alt_wgs84_m", "gps_alt_msl_m", "gps_speed_kph", "gps_bearing_deg", "gps_accuracy_m")

    @Test fun `a point stores what its fix said - and nothing, not zero, from a fix that said nothing`() {
        val (_, points) = record(fullFix(0), bareFix(1))
        val (full, bare) = points
        assertEquals(123.4, full.gpsAltitudeM!!, 1e-9)
        assertEquals(77.5, full.gpsMslAltitudeM!!, 1e-9)
        assertEquals(12.5, full.gpsSpeedMps!!, 1e-6)
        assertEquals(271.5, full.gpsBearingDeg!!, 1e-6)
        assertEquals(4.25, full.gpsAccuracyM!!, 1e-6)
        assertEquals("a fix with no altitude, speed, bearing or accuracy stores none of them",
            listOf(null, null, null, null, null),
            listOf(bare.gpsAltitudeM, bare.gpsMslAltitudeM, bare.gpsSpeedMps, bare.gpsBearingDeg, bare.gpsAccuracyM))
        assertEquals("the position is stored either way", 51.5001, bare.lat, 1e-9)
    }

    @Test fun `the drive CSV carries them in their own columns - the speed in kph - and empty where the fix had none`() {
        val (drive, points) = record(fullFix(0), bareFix(1))
        val csv = DriveExportBuilder.buildCsv(points, hasGps = drive.hasGps)
        val header = csv.lines()[1].split(',')
        assertEquals("the new columns are the last five, after MAP", gpsColumns, header.takeLast(5))
        assertEquals("map_f40b_saturated", header[header.size - 6])
        assertTrue("additive: the format line is unchanged", csv.startsWith("# openrs_csv_v2"))
        val (full, bare) = csvRows(csv)
        assertEquals(listOf("123.4", "77.5", "45.00", "271.5", "4.3"), gpsColumns.map { full.getValue(it) })   // 12.5 m/s = 45 km/h
        assertEquals(listOf("", "", "", "", ""), gpsColumns.map { bare.getValue(it) })
        // The car's own speed stays its own column: the two are different measurements
        assertEquals("40.00", full.getValue("speed_kph"))
    }

    @Test fun `a drive without GPS writes no GPS value, like its position`() {
        val point = DrivePointEntity(driveId = 1, timestamp = 1_000L, lat = 0.0, lng = 0.0,
            gpsAltitudeM = 10.0, gpsMslAltitudeM = 9.0, gpsSpeedMps = 1.0, gpsBearingDeg = 2.0, gpsAccuracyM = 3.0)
        val row = csvRows(DriveExportBuilder.buildCsv(listOf(point), hasGps = false)).single()
        assertEquals(listOf("", "", "", "", "", "", ""), (listOf("lat", "lng") + gpsColumns).map { row.getValue(it) })
    }

    @Test fun `the GPX has ele only from a height above sea level, and the fix's other values as elements`() {
        val (drive, points) = record(fullFix(0), bareFix(1), bareFix(2).apply { altitude = 150.0 })
        val gpx = DriveExportBuilder.buildGpx(drive, points, "20260101_000000")
        val trkpts = gpx.split("<trkpt ").drop(1)
        assertEquals(3, trkpts.size)
        val (full, bare, ellipsoidOnly) = trkpts
        assertTrue(full, "<ele>77.5</ele>" in full)
        assertTrue("ele comes before time, as the GPX schema orders them", full.indexOf("<ele>") < full.indexOf("<time>"))
        assertTrue(full, "<openrs:gpsAltitudeWgs84M>123.4</openrs:gpsAltitudeWgs84M>" in full)
        assertTrue(full, "<openrs:gpsSpeedKph>45.00</openrs:gpsSpeedKph>" in full)
        assertTrue(full, "<openrs:gpsBearingDeg>271.5</openrs:gpsBearingDeg>" in full)
        assertTrue(full, "<openrs:gpsAccuracyM>4.3</openrs:gpsAccuracyM>" in full)
        assertFalse("no ele and no gps element from a fix that had none", "<ele>" in bare || "<openrs:gps" in bare)
        // A height above the ellipsoid is not a height above sea level: it is its own element, never ele
        assertFalse(ellipsoidOnly, "<ele>" in ellipsoidOnly)
        assertTrue(ellipsoidOnly, "<openrs:gpsAltitudeWgs84M>150.0</openrs:gpsAltitudeWgs84M>" in ellipsoidOnly)
    }

    @Test fun `a value that is not a number is no value`() {
        val d = GpsFixDetail.of(bareFix(0).apply { altitude = Double.NaN; speed = Float.NaN; bearing = 90f; accuracy = Float.POSITIVE_INFINITY })
        assertNull(d.altitudeM); assertNull(d.speedMps); assertNull(d.accuracyM)
        assertEquals(90.0, d.bearingDeg!!, 0.0)
        // A stationary fix still has a speed of 0 and a bearing may be 0 (north): both are readings
        val still = GpsFixDetail.of(bareFix(0).apply { speed = 0f; bearing = 0f })
        assertEquals(0.0, still.speedMps!!, 0.0); assertEquals(0.0, still.bearingDeg!!, 0.0)
    }

    // ── Room v18 ────────────────────────────────────────────────────────────

    @Test fun `a v13 database upgrades to v18 through the app's own migration list - an older point keeps its values and reads the GPS detail as not recorded`() {
        val file = h.app.getDatabasePath("gps-v13.db").apply { parentFile?.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            javaClass.classLoader!!.getResourceAsStream("db/drive-db-v13-schema.sql")!!.bufferedReader().readLines()
                .filter { it.isNotBlank() }.forEach { old.execSQL(it.trimEnd(';')) }
            fun required(table: String) = ContentValues().also { v ->
                old.rawQuery("PRAGMA table_info($table)", null).use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1); val type = c.getString(2)
                        if (name == "id" || c.getInt(3) == 0 || !c.isNull(4)) continue
                        if (type == "TEXT") v.put(name, "") else v.put(name, 0)
                    }
                }
            }
            val driveId = old.insertOrThrow("drives", null, required("drives").apply { put("startTime", 1_000L); put("endTime", 61_000L) })
            old.insertOrThrow("drive_points", null, required("drive_points").apply {
                put("driveId", driveId); put("timestamp", 2_000L); put("lat", 51.5); put("lng", -0.1); put("speedKph", 88.0)
            })
            old.version = 13
        }
        val upgraded = Room.databaseBuilder(h.app, DriveDatabase::class.java, file.absolutePath)
            .addMigrations(*DriveDatabase.MIGRATIONS)                        // the list the app itself opens its database with
            .allowMainThreadQueries().build()
        try {
            val dao = upgraded.driveDao()
            val drive = dao.getRecentDrives().single()                       // Room validates the current schema on open
            val old = dao.getPoints(drive.id).single()
            assertEquals(19, upgraded.openHelper.readableDatabase.version)
            assertEquals(88.0, old.speedKph, 0.0); assertEquals(51.5, old.lat, 0.0)
            assertEquals("never backfilled, never 0", listOf(null, null, null, null, null),
                listOf(old.gpsAltitudeM, old.gpsMslAltitudeM, old.gpsSpeedMps, old.gpsBearingDeg, old.gpsAccuracyM))
            assertEquals(listOf("", "", "", "", ""), csvRows(DriveExportBuilder.buildCsv(listOf(old))).single().let { r -> gpsColumns.map { r.getValue(it) } })
            // A point written after the upgrade holds them
            dao.insertPoints(listOf(DrivePointEntity(driveId = drive.id, timestamp = 3_000L, lat = 51.5, lng = -0.1, gpsAccuracyM = 6.0)))
            assertEquals(6.0, dao.getPoints(drive.id).last().gpsAccuracyM!!, 0.0)
        } finally { upgraded.close() }
    }
}

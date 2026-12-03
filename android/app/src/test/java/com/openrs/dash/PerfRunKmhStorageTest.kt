package com.openrs.dash

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.PerfRunEntity
import com.openrs.dash.data.PerformanceTimer.TimerResult
import com.openrs.dash.diagnostics.DriveExportBuilder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A run's km/h marks are saved with it and exported (#469, the owner's choice). A run saved before Room v19 has none:
 * it reads "not measured" (null), is never back-filled, and never counts toward a km/h best. Invented runs only.
 */
@RunWith(RobolectricTestRunner::class)
class PerfRunKmhStorageTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private val run = TimerResult(zeroTo60Ms = 4_600, zeroTo100Ms = 11_100, peakRpm = 6_800.0, launchRpm = 4_000.0,
        zeroTo100KmhMs = 5_000, zeroTo200KmhMs = 18_000)

    @Test fun `a v13 database upgrades to v19 - an old run has no km h times, a new run keeps them, bests read per mark`() {
        val file = app.getDatabasePath("perf-kmh-v13.db").apply { parentFile?.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            javaClass.classLoader!!.getResourceAsStream("db/drive-db-v13-schema.sql")!!.bufferedReader().readLines()
                .filter { it.isNotBlank() }.forEach { old.execSQL(it.trimEnd(';')) }
            old.insertOrThrow("perf_runs", null, ContentValues().apply {
                put("timestamp", 9L); put("zeroTo60Ms", 4_400L); put("zeroTo100Ms", 10_900L)
                put("peakRpm", 6_700.0); put("peakBoostPsi", 0.0); put("launchRpm", 3_900.0); put("ambientTempC", 12.0)
            })
            old.version = 13
        }
        val upgraded = Room.databaseBuilder(app, DriveDatabase::class.java, file.absolutePath)
            .addMigrations(*DriveDatabase.MIGRATIONS)                        // the list the app itself opens its database with
            .allowMainThreadQueries().build()
        try {
            val dao = upgraded.driveDao()
            val oldRun = dao.getRecentPerfRuns().single()            // Room validates v19 on open
            assertEquals(19, upgraded.openHelper.readableDatabase.version)
            assertNull("saved before v19: not measured", oldRun.zeroTo100KmhMs)
            assertNull(oldRun.zeroTo200KmhMs)
            assertNull("no km/h run saved yet: no km/h best", dao.getPersonalBest100KmhMs())
            assertNull(dao.getPersonalBest100To200KmhMs())

            // The row both save paths insert (LinkSession's frame path and PERF's STOP tap)
            dao.insertPerfRun(PerfRunEntity.of(run, driveId = null, timestamp = 20L, ambientTempC = 15.0))
            dao.insertPerfRun(PerfRunEntity.of(TimerResult(zeroTo60Ms = 4_700, zeroTo100KmhMs = 4_900), null, 21L, 15.0))
            val saved = dao.getRecentPerfRuns().first()
            assertEquals(4_900L, saved.zeroTo100KmhMs)
            val full = dao.getRecentPerfRuns().single { it.timestamp == 20L }
            assertEquals(5_000L, full.zeroTo100KmhMs)
            assertEquals(18_000L, full.zeroTo200KmhMs)
            assertEquals(13_000L, full.hundredTo200KmhMs)

            assertEquals(4_400L, dao.getPersonalBest60Ms())          // the mph bests still count every run
            assertEquals(10_900L, dao.getPersonalBest100Ms())
            assertEquals(4_900L, dao.getPersonalBest100KmhMs())
            assertEquals("only a run with both km/h marks", 13_000L, dao.getPersonalBest100To200KmhMs())
        } finally { upgraded.close() }
    }

    @Test fun `the export adds the km h marks when known and keeps every field it had`() {
        val json = JSONObject(DriveExportBuilder.buildProfileJson(DriveEntity(startTime = 0L), emptyList(),
            perfRuns = listOf(PerfRunEntity.of(run, null, 0L, 15.0), PerfRunEntity(timestamp = 0, zeroTo60Ms = 4_400, zeroTo100Ms = 10_900))))
        val runs = json.getJSONArray("perfRuns")
        val new = runs.getJSONObject(0)
        assertEquals("0-100", new.getString("type"))
        assertEquals(4_600L, new.getLong("timeMs"))
        assertEquals(11_100L, new.getLong("timeTo100Ms"))
        assertEquals(5_000L, new.getLong("timeTo100KmhMs"))
        assertEquals(18_000L, new.getLong("timeTo200KmhMs"))
        val old = runs.getJSONObject(1)
        assertEquals(10_900L, old.getLong("timeTo100Ms"))
        assertFalse("not measured: no key, never 0", old.has("timeTo100KmhMs"))
        assertFalse(old.has("timeTo200KmhMs"))
    }
}

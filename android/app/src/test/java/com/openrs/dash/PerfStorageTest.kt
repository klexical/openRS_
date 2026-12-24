package com.openrs.dash

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.PerformanceTimer.TimerResult
import com.openrs.dash.data.toPerfRun
import com.openrs.dash.diagnostics.DriveExportBuilder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PerfStorageTest {
    @Test fun oldResultsSurviveAndOnlyObservedZeroIsExported() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = app.getDatabasePath("perf-rpm-v13.db").apply { parentFile?.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            javaClass.classLoader!!.getResourceAsStream("db/drive-db-v13-schema.sql")!!.bufferedReader().readLines()
                .filter { it.isNotBlank() }.forEach { old.execSQL(it.trimEnd(';')) }
            old.execSQL("""INSERT INTO perf_runs (timestamp, zeroTo60Ms, peakRpm, peakBoostPsi, launchRpm, ambientTempC)
                VALUES (1, 4012, 0, 0, 0, -99), (2, 4201, 6250, 0, 2100, 14)""")
            old.version = 13
        }
        val db = Room.databaseBuilder(app, DriveDatabase::class.java, file.absolutePath)
            .addMigrations(DriveDatabase.MIGRATION_13_14, DriveDatabase.MIGRATION_14_15, DriveDatabase.MIGRATION_15_16,
                DriveDatabase.MIGRATION_16_17, DriveDatabase.MIGRATION_17_18, DriveDatabase.MIGRATION_18_19)
            .allowMainThreadQueries().build()
        try {
            val dao = db.driveDao()
            dao.insertPerfRun(TimerResult(4100).toPerfRun(1L, 3, -99.0))
            dao.insertPerfRun(TimerResult(4200, peakRpm = 5500.0).toPerfRun(1L, 4, 0.0))
            dao.insertPerfRun(TimerResult(4300, peakRpm = 0.0, launchRpm = 0.0).toPerfRun(1L, 5, 15.0))
            val runs = dao.getRecentPerfRuns().sortedBy { it.timestamp }
            assertEquals(19, db.openHelper.readableDatabase.version)
            assertEquals(5, runs.size)
            assertNull(runs[0].rpmGaps)
            assertNull(runs[1].rpmGaps)
            assertEquals(4012L, runs[0].zeroTo60Ms)
            assertEquals(0.0, runs[0].launchRpm, 0.0)
            assertEquals(listOf(null, 2100.0, null, null, 0.0), runs.map { it.launchRpmReading() })
            assertEquals(listOf(null, 6250.0, null, 5500.0, 0.0), runs.map { it.peakRpmReading() })
            val json = DriveExportBuilder.buildProfileJson(DriveEntity(id = 1, startTime = 0, endTime = 60_000),
                emptyList(), perfRuns = runs)
            val perf = JSONObject(json).getJSONArray("perfRuns")
            for (i in listOf(0, 2, 3)) assertFalse(perf.getJSONObject(i).has("launchRpm"))
            assertEquals(2100.0, perf.getJSONObject(1).getDouble("launchRpm"), 0.0)
            assertEquals(0.0, perf.getJSONObject(4).getDouble("launchRpm"), 0.0)
            assertEquals(0.0, perf.getJSONObject(3).getDouble("ambientTempC"), 0.0)
            assertFalse(perf.getJSONObject(2).has("ambientTempC"))
        } finally {
            db.close()
            app.deleteDatabase(file.name)
        }
    }
}

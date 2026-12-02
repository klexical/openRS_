package com.openrs.dash

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.diagnostics.DiagnosticExporter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Which drive a GARAGE export carries (#708, the owner's choice): the drive being recorded, else the most recent saved
 * one. An open drive is never "the latest saved", a recording whose snapshot fails is not replaced by an older drive,
 * and a demo session adds no saved drive. Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
class ExportLatestDriveTest {
    private lateinit var db: DriveDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), DriveDatabase::class.java)
            .allowMainThreadQueries().build()
    }
    @After fun tearDown() { db.close() }

    private fun pair(id: Long) = DriveEntity(id = id, startTime = id, endTime = id + 1) to emptyList<DrivePointEntity>()
    private fun pick(recording: Boolean, demo: Boolean = false, active: Long? = 9, saved: Long? = 3) = runBlocking {
        DiagnosticExporter.driveForExport(recording, demo, active = { active?.let(::pair) }, latestSaved = { saved?.let(::pair) })?.first?.id
    }

    @Test fun `the latest saved drive is the newest one that has ended`() {
        val dao = db.driveDao()
        assertNull(dao.latestFinishedDrive())
        dao.insertDrive(DriveEntity(startTime = 1_000, endTime = 2_000))
        val newestEnded = dao.insertDrive(DriveEntity(startTime = 3_000, endTime = 4_000))
        dao.insertDrive(DriveEntity(startTime = 5_000, endTime = 0))            // still open: not a saved drive
        assertEquals(newestEnded, dao.latestFinishedDrive()?.id)
    }

    @Test fun `no recording - the export carries the latest saved drive`() {
        assertEquals(3L, pick(recording = false))
        assertNull(pick(recording = false, saved = null))
    }

    @Test fun `a recording is the export's drive, and a failed snapshot is not replaced by an older drive`() {
        assertEquals(9L, pick(recording = true))
        assertNull(pick(recording = true, active = null))
    }

    @Test fun `a demo session adds no saved drive`() {
        assertNull(pick(recording = false, demo = true))
    }
}

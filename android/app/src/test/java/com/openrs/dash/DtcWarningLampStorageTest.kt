package com.openrs.dash

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DtcCodeEntity
import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.DtcStatus
import com.openrs.dash.diagnostics.DriveExportBuilder
import com.openrs.dash.diagnostics.DtcScanner
import com.openrs.dash.ui.dtcSavedStatusLine
import com.openrs.dash.ui.dtcStatusLine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The "Warning lamp on" flag of a fault code (status bit 7) is saved with its scan and exported (#745, the owner's
 * decision). True, false and "not known" are three different things: a code saved before Room v17 has no flag, and
 * nothing reads it as "no lamp". Invented codes only.
 */
@RunWith(RobolectricTestRunner::class)
class DtcWarningLampStorageTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun code(lamp: Boolean?, base: String = "P0123") =
        DtcResult("PCM", base, "invented", DtcStatus.PERMANENT, failureType = 0x1C, warningLamp = lamp)

    @Test fun `a v13 database upgrades to v19 - a saved code reads lamp not known, a new scan's codes keep their flag`() {
        val file = app.getDatabasePath("dtc-lamp-v13.db").apply { parentFile?.mkdirs(); delete() }
        var scanId = 0L
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            javaClass.classLoader!!.getResourceAsStream("db/drive-db-v13-schema.sql")!!.bufferedReader().readLines()
                .filter { it.isNotBlank() }.forEach { old.execSQL(it.trimEnd(';')) }
            scanId = old.insertOrThrow("dtc_scans", null, ContentValues().apply {
                put("timestamp", 9L); put("moduleCount", 1); put("totalCodes", 1); put("scanDurationMs", 0L); put("moduleStatuses", """{"PCM":"OK"}""")
            })
            old.insertOrThrow("dtc_codes", null, ContentValues().apply {
                put("scanId", scanId); put("module", "PCM"); put("code", "P0100"); put("description", "invented"); put("status", "PERMANENT")
            })
            old.version = 13
        }
        val upgraded = Room.databaseBuilder(app, DriveDatabase::class.java, file.absolutePath)
            .addMigrations(DriveDatabase.MIGRATION_13_14, DriveDatabase.MIGRATION_14_15, DriveDatabase.MIGRATION_15_16, DriveDatabase.MIGRATION_16_17, DriveDatabase.MIGRATION_17_18, DriveDatabase.MIGRATION_18_19)
            .allowMainThreadQueries().build()
        try {
            val dao = upgraded.driveDao()
            assertNull("a code saved before v17: not known, never false", dao.getDtcCodes(scanId).single().warningLamp)   // Room validates the schema on open
            assertEquals(19, upgraded.openHelper.readableDatabase.version)

            // What the scanner saves for a scan just made (DtcScanner.codeEntity is the row it inserts)
            dao.insertDtcCodes(listOf(DtcScanner.codeEntity(scanId, code(true, "P0200")), DtcScanner.codeEntity(scanId, code(false, "P0300"))))
            val saved = dao.getDtcCodes(scanId).sortedBy { it.code }
            assertEquals(listOf("P0100" to null, "P0200" to true, "P0300" to false), saved.map { it.code to it.warningLamp })

            // … and read back as the last saved scan, and as a code's history in its detail sheet
            val scan = dao.getRecentDtcScans(1).single()
            assertEquals(listOf(null, true, false), DtcScanner.previousFrom(scan, saved).codes.map { it.warningLamp })
            assertEquals(listOf("History", "History · Warning lamp on", "History"), saved.map { dtcSavedStatusLine(it) })
        } finally { upgraded.close() }
    }

    @Test fun `the tag shows only when the flag is known and set`() {
        assertEquals(listOf("History · Warning lamp on", "History", "History"), listOf(true, false, null).map { dtcStatusLine(code(it)) })
        fun saved(lamp: Boolean?, status: String = "PERMANENT") =
            DtcCodeEntity(scanId = 1, module = "PCM", code = "P0123", description = "", status = status, warningLamp = lamp)
        assertEquals(listOf("History · Warning lamp on", "History", "History"), listOf(true, false, null).map { dtcSavedStatusLine(saved(it)) })
        assertEquals("a status name this build does not know reads as saved", "BOGUS · Warning lamp on", dtcSavedStatusLine(saved(true, "BOGUS")))
    }

    @Test fun `a simulated scan is a scan just made - its codes carry a known flag, never not known`() {
        val simulated = com.openrs.dash.demo.DemoScenario.entries.flatMap { com.openrs.dash.demo.DemoMode.dtcsFor(it) }
        assertTrue("the demo has codes to check", simulated.isNotEmpty())
        assertEquals(simulated.map { false }, simulated.map { it.warningLamp })
    }

    @Test fun `the export's scan JSON carries warningLamp when it is known and leaves it out when it is not`() {
        val codes = JSONObject(DriveExportBuilder.buildDtcJson(listOf(code(true, "P0200"), code(false, "P0300"), code(null, "P0100")))).getJSONArray("codes")
        assertEquals(true, codes.getJSONObject(0).getBoolean("warningLamp"))
        assertEquals(false, codes.getJSONObject(1).getBoolean("warningLamp"))
        assertFalse("not known: no key, never false", codes.getJSONObject(2).has("warningLamp"))
        assertEquals("the stored status name is unchanged", "PERMANENT", codes.getJSONObject(0).getString("status"))
    }

    @Test fun `the export's text summary names the lamp on a line of its own - the code's line keeps its shape`() {
        val lines = DriveExportBuilder.buildDtcText(listOf(code(true, "P0200"), code(false, "P0300"), code(null, "P0100"))).lines()
        val at = lines.indexOf("  P0200-1C  [History]  invented")
        assertTrue("the code's line is as before: $lines", at >= 0)
        assertEquals("Warning lamp on", lines[at + 1].trim())
        assertEquals("  P0300-1C  [History]  invented", lines[at + 2])
        assertEquals("  P0100-1C  [History]  invented", lines[at + 3])
        assertEquals("one lamp line, for the one code whose flag is set", 1, lines.count { it.trim() == "Warning lamp on" })
    }
}

package com.openrs.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #771, the owner's decision: the logs, the drives and the positions are not in the phone's cloud backup or in a
 * device-to-device transfer; they leave the phone only when the user exports them. Android includes an app's files and
 * database in both unless the manifest names rules that leave them out, so these tests read the manifest and the two
 * rule files (Android 12 and later, and earlier), and the source for a storage place the rules do not cover.
 *
 * What a phone does with the rules is Android's: no backup or transfer has been run on a device or an emulator.
 */
class BackupRulesTest {
    private val main = File("src/main")                    // the unit-test working directory is the module (app/)
    private val android = "http://schemas.android.com/apk/res/android"

    private fun xml(path: String): Element =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(File(main, path)).documentElement

    private fun Element.children(tag: String): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }

    /** The (domain, path) pairs a rule list leaves out; a list with an include would back up only what it names. */
    private fun excluded(list: Element): Set<Pair<String, String>> {
        assertTrue("no <include>: an include turns the list into 'only these'", list.children("include").isEmpty())
        return list.children("exclude").map { it.getAttribute("domain") to it.getAttribute("path") }.toSet()
    }

    /**
     * The diagnostics folder (raw logs, event logs, crash files, saved ZIPs), the pictures of each drive's route that
     * TRIP's history shows, and every database file (drives, positions, laps, session history, fault-code scans).
     */
    private val coveredFolders = setOf("diagnostics", "route_thumbs")
    private val required = coveredFolders.map { "file" to it }.toSet() + ("database" to ".")

    @Test fun `the manifest names both rule files`() {
        val app = xml("AndroidManifest.xml").children("application").single()
        assertEquals("@xml/data_extraction_rules", app.getAttributeNS(android, "dataExtractionRules"))
        assertEquals("@xml/backup_rules", app.getAttributeNS(android, "fullBackupContent"))
        assertEquals("backup stays on for the settings: allowBackup is not switched off", "", app.getAttributeNS(android, "allowBackup"))
    }

    @Test fun `Android 12 and later - cloud backup and device transfer both leave out the logs and the database`() {
        val rules = xml("res/xml/data_extraction_rules.xml")
        assertEquals("data-extraction-rules", rules.tagName)
        assertEquals(required, excluded(rules.children("cloud-backup").single()))
        assertEquals(required, excluded(rules.children("device-transfer").single()))
    }

    @Test fun `Android 11 and earlier - the one list leaves out the same`() {
        val rules = xml("res/xml/backup_rules.xml")
        assertEquals("full-backup-content", rules.tagName)
        assertEquals(required, excluded(rules))
    }

    /**
     * The rules cover two folders under `filesDir` and the database folder. Any line of the app's source that names
     * `filesDir` must name one of those two folders on the same line, and the other storage places Android offers
     * (external storage, `noBackupFilesDir`, `getDir`, a database path of its own, DataStore) are not used at all, so a
     * new storage place fails here until it has its exclude. What this cannot see: a folder handed on as a parameter and
     * given a new child somewhere else. `Room.databaseBuilder` is fine: every database file is under the excluded folder.
     */
    @Test fun `the app stores files only where the rules reach`() {
        val offenders = ArrayList<String>()
        File(main, "java/com/openrs/dash").walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            f.readLines().forEachIndexed { i, line ->
                val t = line.trim()
                if (t.startsWith("*") || t.startsWith("/*") || t.startsWith("//")) return@forEachIndexed
                refused(line.substringBefore("//"))?.let { offenders += "${f.name}:${i + 1} $it" }
            }
        }
        assertEquals("a storage place the backup rules do not cover (add an exclude to both rule files, then to this test)", emptyList<String>(), offenders)
    }

    private val elsewhere = listOf("getExternalFilesDir", "externalCacheDir", "externalMediaDirs", "getExternalStorageDirectory", "obbDir",
        "openFileOutput(", "getDir(", "noBackupFilesDir", "getDatabasePath", "openOrCreateDatabase", "DataStore")

    /** Why a line of code is a storage place the rules do not reach, or null. */
    private fun refused(code: String): String? =
        if ("filesDir" in code && coveredFolders.none { "\"$it\"" in code || "\"$it/" in code }) "filesDir with no covered folder"
        else elsewhere.firstOrNull { it in code }

    /** The scan is only worth its rule if it fails: each of these lines is one it must refuse. */
    @Test fun `the scan refuses a new folder, a resolve and the other storage places`() {
        for (bad in listOf("""File(ctx.filesDir, "laps")""", """ctx.filesDir.resolve("tracks")""", """val dir = context.filesDir""",
            """ctx.getExternalFilesDir(null)""", """File(ctx.noBackupFilesDir, "x")""", """ctx.getDatabasePath("other.db")""")) assertTrue(bad, refused(bad) != null)
        for (good in listOf("""File(ctx.filesDir, "diagnostics")""", """File(context.filesDir, "route_thumbs/drive_1.png")""",
            """Room.databaseBuilder(context, DriveDatabase::class.java, "openrs_sessions.db")""")) assertEquals(good, null, refused(good))
    }
}

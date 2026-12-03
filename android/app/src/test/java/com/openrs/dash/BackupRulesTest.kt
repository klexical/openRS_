package com.openrs.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #771, the owner's decision: a phone-to-phone transfer carries everything, and the cloud backup carries the settings
 * and the saved drives but not the logs. Android allows an app about 25 MB of cloud backup and backs up nothing for an
 * app whose data is larger, and the logs alone can reach the user's "Storage limit", so with them in, the settings
 * and the drives would not be backed up either. These tests read the manifest and the two rule files (Android 12 and
 * later, and earlier), and the source for a storage place nobody has decided about.
 *
 * What a phone does with the rules is Android's: no backup or transfer has been run on a device or an emulator, and
 * the size limit is from Android's documentation.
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

    /** The diagnostics folder: raw logs, event logs, crash files, saved ZIPs. The only thing the cloud backup leaves out. */
    private val logsOnly = setOf("file" to "diagnostics")

    /**
     * The folders under `filesDir` somebody has decided about: `diagnostics` (left out of the cloud backup) and
     * `route_thumbs`, the small pictures of each drive's route that TRIP's history shows (carried).
     */
    private val knownFolders = setOf("diagnostics", "route_thumbs")

    @Test fun `the manifest names both rule files`() {
        val app = xml("AndroidManifest.xml").children("application").single()
        assertEquals("@xml/data_extraction_rules", app.getAttributeNS(android, "dataExtractionRules"))
        assertEquals("@xml/backup_rules", app.getAttributeNS(android, "fullBackupContent"))
        assertEquals("backup stays on for the settings: allowBackup is not switched off", "", app.getAttributeNS(android, "allowBackup"))
    }

    @Test fun `Android 12 and later - the cloud backup leaves out the logs only, and a device transfer leaves out nothing`() {
        val rules = xml("res/xml/data_extraction_rules.xml")
        assertEquals("data-extraction-rules", rules.tagName)
        assertEquals("saved drives (the database) and the route pictures are backed up", logsOnly, excluded(rules.children("cloud-backup").single()))
        assertEquals("a new phone gets everything", emptySet<Pair<String, String>>(), excluded(rules.children("device-transfer").single()))
    }

    @Test fun `Android 11 and earlier - the one list for both leaves out the logs only`() {
        val rules = xml("res/xml/backup_rules.xml")
        assertEquals("full-backup-content", rules.tagName)
        assertEquals(logsOnly, excluded(rules))
    }

    /**
     * The cloud backup has about 25 MB for the whole app, so where a new file goes decides whether the backup still
     * works. Any line of the app's source that names `filesDir` must name one of the known folders on the same line,
     * and the other storage places Android offers (external storage, `noBackupFilesDir`, `getDir`, a database path of
     * its own, DataStore) are not used at all, so a new storage place fails here until someone has decided whether the
     * cloud backup carries it: anything that grows with use (a log, a capture) goes under `diagnostics`. What this
     * cannot see: a folder handed on as a parameter and given a new child somewhere else, and how large the database
     * grows (saved drives are in the cloud backup by the owner's decision).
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
        assertEquals("a storage place nobody has decided about (put a log under diagnostics; for anything else decide whether the cloud backup carries it, then add it to this test)", emptyList<String>(), offenders)
    }

    private val elsewhere = listOf("getExternalFilesDir", "externalCacheDir", "externalMediaDirs", "getExternalStorageDirectory", "obbDir",
        "openFileOutput(", "getDir(", "noBackupFilesDir", "getDatabasePath", "openOrCreateDatabase", "DataStore")

    /** Why a line of code is a storage place nobody has decided about, or null. */
    private fun refused(code: String): String? =
        if ("filesDir" in code && knownFolders.none { "\"$it\"" in code || "\"$it/" in code }) "filesDir with no known folder"
        else elsewhere.firstOrNull { it in code }

    /** The scan is only worth its rule if it fails: each of these lines is one it must refuse. */
    @Test fun `the scan refuses a new folder, a resolve and the other storage places`() {
        for (bad in listOf("""File(ctx.filesDir, "laps")""", """ctx.filesDir.resolve("tracks")""", """val dir = context.filesDir""",
            """ctx.getExternalFilesDir(null)""", """File(ctx.noBackupFilesDir, "x")""", """ctx.getDatabasePath("other.db")""")) assertTrue(bad, refused(bad) != null)
        for (good in listOf("""File(ctx.filesDir, "diagnostics")""", """File(context.filesDir, "route_thumbs/drive_1.png")""",
            """Room.databaseBuilder(context, DriveDatabase::class.java, "openrs_sessions.db")""")) assertEquals(good, null, refused(good))
    }
}

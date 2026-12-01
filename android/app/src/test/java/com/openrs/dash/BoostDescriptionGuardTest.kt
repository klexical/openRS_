package com.openrs.dash

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #207: the texts that describe 0x0F8 byte 5 and the live gauge say only what a named source supports.
 *
 * - The bundled catalog's `can_0xF8_boost_pressure` entry follows RS_HS.dbc PCMmsg07 `Boost` (gauge, 0.01 bar per
 *   bit), not "Turbo inlet pressure (absolute kPa)". DigiCluster's original claim is kept only as a quoted, attributed
 *   note, and the entry says the byte's physical identity is unverified.
 * - `android/docs/pid-reference.md` names the live gauge as it is labelled (`BoostLabels.TITLE`, plain BOOST), not the
 *   rejected "BOOST · THROTTLE INLET".
 */
class BoostDescriptionGuardTest {

    private fun catalogEntry(id: String): JSONObject {
        val file = File("src/main/assets/pids/combined_catalog.json")
        assertTrue("catalog not found from ${File(".").absolutePath}", file.isFile)
        val pids = JSONObject(file.readText()).getJSONArray("pids")
        for (i in 0 until pids.length()) {
            val p = pids.getJSONObject(i)
            if (p.optString("id") == id) return p
        }
        throw AssertionError("no catalog entry $id")
    }

    @Test fun `catalog 0x0F8 byte 5 entry is described as gauge per the DBC and unverified`() {
        val e = catalogEntry("can_0xF8_boost_pressure")
        val name = e.getString("display_name")
        assertFalse("display_name still says absolute: $name", name.contains("absolute", ignoreCase = true))
        assertFalse("display_name still says turbo inlet: $name", name.contains("turbo inlet", ignoreCase = true))
        assertTrue("display_name should say gauge: $name", name.contains("gauge", ignoreCase = true))
        assertTrue("display_name should name RS_HS.dbc: $name", name.contains("RS_HS.dbc"))
        assertTrue("display_name should say unverified: $name", name.contains("unverified", ignoreCase = true))
        val notes = e.getString("notes")
        assertTrue("notes should name RS_HS.dbc: $notes", notes.contains("RS_HS.dbc"))
        assertTrue("notes should say unverified: $notes", notes.contains("unverified", ignoreCase = true))
        assertFalse("entry must stay unverified", e.getBoolean("verified"))
    }

    @Test fun `pid reference names the live gauge as labelled`() {
        val file = File("../docs/pid-reference.md")
        assertTrue("pid-reference.md not found from ${File(".").absolutePath}", file.isFile)
        val text = file.readText()
        assertFalse("pid-reference.md still names the rejected label", text.contains("THROTTLE INLET"))
    }
}

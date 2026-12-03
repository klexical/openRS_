package com.openrs.dash

import com.openrs.dash.ui.ADAPTER_HARDWARE_HELP
import com.openrs.dash.ui.AppSettings
import com.openrs.dash.ui.adapterDefaultNote
import com.openrs.dash.data.AVAILABLE_FIELDS
import com.openrs.dash.data.DashCell
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.WITHDRAWN_FIELDS
import com.openrs.dash.data.resolveValue
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.perfInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain words on the main screens (#808, the owner's wording): PERF's readings each have one sentence, the old engineering
 * captions have none, and Settings names no protocol.
 */
class PlainWordsTest {

    private val perfCaptions = listOf(
        "THROTTLE", "THROTTLE TARGET", "WASTEGATE", "BOOST", "BOOST TARGET", "HP FUEL", "DENSITY ALTITUDE",
        "TIMING", "LOAD", "OCTANE ADJUST", "SPARK", "VCT INTAKE", "VCT EXHAUST",
        "SHORT FT", "LONG FT", "BARO ABS", "CMD AFR", "CMD ${com.openrs.dash.ui.units.UnitText.LAMBDA}", "AFR SEN1", "${com.openrs.dash.ui.units.UnitText.LAMBDA} SEN1", "O2 VOLT", "LP FUEL", "OIL LIFE",
    )

    @Test fun `every PERF reading has one sentence`() {
        perfCaptions.forEach { label ->
            val s = perfInfo(label)
            assertNotNull(label, s)
            assertTrue("$label: $s", s!!.endsWith(".") && s.length in 20..160)
        }
    }

    @Test fun `the old engineering captions are gone - nothing explains them`() {
        listOf("ETC ACT", "ETC DES", "TIP ACT", "TIP DES", "WGDC", "DENS ALT", "OAR", "CYL 1", "CYL 2", "CYL 3", "CYL 4").forEach { assertNull(it, perfInfo(it)) }
    }

    @Test fun `the BOOST sentence names no throttle inlet (owner, #207) and SPARK says it is unconfirmed`() {
        assertTrue(perfInfo("BOOST")!!.contains("BOOST on DRIVE"))
        listOf("BOOST", "BOOST TARGET").forEach { assertTrue(it, !perfInfo(it)!!.contains("inlet", ignoreCase = true)) }
        assertTrue(perfInfo("SPARK")!!.contains("not confirmed"))
    }

    @Test fun `Settings - the adapter help and the default notes name no protocol`() {
        val texts = listOf(ADAPTER_HARDWARE_HELP,
            adapterDefaultNote("192.168.80.1", AppSettings.DEFAULT_PORT, isPro = false),
            adapterDefaultNote("192.168.0.10", AppSettings.DEFAULT_PORT_MEATPI, isPro = true))
        texts.forEach { t -> listOf("SLCAN", "WebSocket", "TCP").forEach { assertTrue("$it in: $t", it !in t) } }
        assertEquals("Default: 192.168.80.1:80", texts[1])
    }

    @Test fun `the per-cylinder knock readings are off the Custom Dashboard picker, and a saved cell reads withdrawn`() {
        val kr = listOf("ignCorrCyl1", "ignCorrCyl2", "ignCorrCyl3", "ignCorrCyl4")
        val vs = VehicleState(isConnected = true, rpm = 2_500.0, ignCorrCyl1 = 2.0)
            .markFresh(*kr.toTypedArray(), now = System.currentTimeMillis())
        kr.forEach { key ->
            assertTrue(key, AVAILABLE_FIELDS.none { it.fieldKey == key })
            assertTrue(key, WITHDRAWN_FIELDS[key]!!.contains("confirmed"))
            assertEquals("— —", resolveValue(vs, UserPrefs(), DashCell(key, "number", "KR C1")).first)
        }
    }
}

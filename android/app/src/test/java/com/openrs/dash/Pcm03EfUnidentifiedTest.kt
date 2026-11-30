package com.openrs.dash

import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.AVAILABLE_FIELDS
import com.openrs.dash.data.DashCell
import com.openrs.dash.data.FreshnessGate
import com.openrs.dash.data.KnockCapture
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.WITHDRAWN_FIELDS
import com.openrs.dash.data.resolveValue
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.DiagnosticReportBuilder
import com.openrs.dash.ui.UserPrefs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #222 — PCM DID 0x03EF is not identified, so it is never shown, counted or exported as cylinder-4 knock retard (the
 * owner's decision: shown as unidentified until a non-zero reading exists). 0x03ED / 0x03EE answer NRC 0x31 on two RS
 * PCMs while 0x03EF answers, so 0x03EC–0x03EF is unlikely to be a per-cylinder series; one FORScan PID list names
 * 0x03EF a misfire-learning count, unconfirmed on this car.
 *
 * A reply goes through the production path: the PCM parser, then [ObdMerge] as CanDataService.mergeObdState does.
 * Raw FC00 is what the old decode read as +2.0° retard (signed / −512).
 */
class Pcm03EfUnidentifiedTest {
    private val now = System.currentTimeMillis()

    @Before fun session() { DiagnosticLogger.sessionStart("test", 0, prefs = null) }

    /** A 0x03EF reply with raw FC00, merged into a running, connected state. */
    private fun replied(): VehicleState {
        val base = VehicleState(isConnected = true, rpm = 5_200.0)
        var obd: VehicleState? = null
        ObdResponseParser.parsePcmResponse(byteArrayOf(0x05, 0x62, 0x03, 0xEF.toByte(), 0xFC.toByte(), 0x00), base) { obd = it }
        return ObdMerge.merge(base, obd!!)
    }

    @Test fun `a 0x03EF reply is never logged as a knock event`() {
        val events = KnockCapture.eventsFrom(replied(), FreshnessGate(0L), driveId = 1, now = now + 100, lat = null, lng = null)
        assertTrue("0x03EF logged as knock: ${events.map { it.cylinder to it.krDeg }}", events.isEmpty())
        assertTrue(KnockCapture.KR_TAGS.size == 3)
    }

    @Test fun `the Custom Dashboard picker has no cylinder-4 knock cell and a saved one reads withdrawn`() {
        assertFalse(AVAILABLE_FIELDS.any { it.label == "KR C4" || it.fieldKey == "ignCorrCyl4" })
        assertTrue(WITHDRAWN_FIELDS.containsKey("ignCorrCyl4"))
        val saved = DashCell("ignCorrCyl4", "number", "KR C4")
        assertEquals("— —", resolveValue(replied(), UserPrefs(), saved, now + 100).first)   // was "2.0°"
    }

    @Test fun `the diagnostic export names 0x03EF unidentified with its raw value, not knock`() {
        DiagnosticLogger.lastVehicleState = replied()
        val text = DiagnosticReportBuilder.buildSummaryText("t")
        assertFalse(text, text.contains("KR Cyl1-4"))
        assertTrue(text, text.contains("KR Cyl1-3"))
        assertTrue(text, text.contains("PCM 0x03EF : 0xFC00 raw, unidentified"))

        val vs = JSONObject(DiagnosticReportBuilder.buildDetailJson("t")).getJSONObject("vehicleState")
        assertFalse("ignCorrCyl4 would say cylinder-4 knock", vs.has("ignCorrCyl4"))
        assertEquals(0xFC00, vs.getInt("pcm03EfRaw"))
    }
}

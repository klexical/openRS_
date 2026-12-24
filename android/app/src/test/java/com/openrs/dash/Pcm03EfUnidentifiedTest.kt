package com.openrs.dash

import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.AVAILABLE_FIELDS
import com.openrs.dash.data.DashCell
import com.openrs.dash.data.FreshnessGate
import com.openrs.dash.data.KnockCapture
import com.openrs.dash.data.KnockEventEntity
import com.openrs.dash.diagnostics.DriveExportBuilder
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.WITHDRAWN_FIELDS
import com.openrs.dash.data.resolveValue
import com.openrs.dash.diagnostics.toJsonObject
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


    @Before fun session() { DiagnosticLogger.sessionStart("test", 0, prefs = null) }

    /** A 0x03EF reply with raw FC00, merged into a running, connected state. */
    private fun replied(): VehicleState {
        val base = VehicleState(isConnected = true, rpm = 5_200.0)
        var obd: VehicleState? = null
        ObdResponseParser.parsePcmResponse(byteArrayOf(0x05, 0x62, 0x03, 0xEF.toByte(), 0xFC.toByte(), 0x00), base) { obd = it }
        return ObdMerge.merge(base, obd!!)
    }

    @Test fun `a 0x03EF reply is never logged as a knock event`() {
        val events = KnockCapture.eventsFrom(replied(), FreshnessGate(0L), driveId = 1, now = System.currentTimeMillis(), lat = null, lng = null)
        assertTrue("0x03EF logged as knock: ${events.map { it.cylinder to it.krDeg }}", events.isEmpty())
        assertTrue(KnockCapture.KR_TAGS.size == 3)
    }

    @Test fun `the Custom Dashboard picker has no cylinder-4 knock cell and a saved one reads withdrawn`() {
        assertFalse(AVAILABLE_FIELDS.any { it.label == "KR C4" || it.fieldKey == "ignCorrCyl4" })
        assertTrue(WITHDRAWN_FIELDS.containsKey("ignCorrCyl4"))
        val saved = DashCell("ignCorrCyl4", "number", "KR C4")
        assertEquals("— —", resolveValue(replied(), UserPrefs(), saved, System.currentTimeMillis()).first)   // was "2.0°"
    }

    @Test fun `the diagnostic export names 0x03EF unidentified with its raw value, not knock`() {
        DiagnosticLogger.lastVehicleState = replied()
        val text = DiagnosticReportBuilder.buildSummaryText("t")
        assertFalse(text, text.contains("KR Cyl1-4"))
        assertFalse(text, text.contains("KR Cyl1-3"))
        assertTrue(text, text.contains("PCM 03EC/ED/EE (unverified, signed / -512) : — / — / —"))
        assertTrue(text, text.contains("PCM 0x03EF : 0xFC00 raw, unidentified"))

        val vs = JSONObject(DiagnosticReportBuilder.buildDetailJson("t")).getJSONObject("vehicleState")
        assertFalse("ignCorrCyl4 would say cylinder-4 knock", vs.has("ignCorrCyl4"))
        assertEquals(0xFC00, vs.getInt("pcm03EfRaw"))
        val ages = vs.getJSONObject("fieldAgesMs")
        assertTrue(ages.has("pcm03EfRaw"))
        assertFalse(ages.has("ignCorrCyl1"))
    }

    @Test fun missingIsAbsentAndRealZeroSurvivesExport() {
        fun detail(state: VehicleState): JSONObject {
            DiagnosticLogger.lastVehicleState = state
            return JSONObject(DiagnosticReportBuilder.buildDetailJson("t")).getJSONObject("vehicleState")
        }
        val base = VehicleState(isConnected = true)
        assertFalse(detail(base).has("pcm03EfRaw"))
        var decoded = base
        fun parse(length: Byte, b: Byte) {
            ObdResponseParser.parsePcmResponse(byteArrayOf(length, 0x62, 0x03, 0xEF.toByte(), b, b), base) {
                decoded = ObdMerge.merge(base, it)
            }
        }
        parse(4, 0)
        assertFalse(decoded.fieldLastUpdateMs.containsKey("pcm03EfRaw"))
        parse(5, 0)
        assertEquals(0, detail(decoded).getInt("pcm03EfRaw"))
        val zero = decoded
        parse(5, -1)
        assertEquals(65535, detail(decoded).getInt("pcm03EfRaw"))
        assertEquals(65535.0, ObdMerge.merge(decoded, zero).pcm03EfRaw, 0.0)
    }

    @Test fun previouslyStoredCylinderFourIsNotReexportedAsKnock() {
        val row = KnockEventEntity(driveId = 1, timestamp = 123, krDeg = 2.0, rpm = 2200, boostPsi = 1.0)
        assertTrue(DriveExportBuilder.buildKnockCsv(listOf(row.copy(cylinder = 4))).isEmpty())
        val rows = listOf(row, row.copy(cylinder = 4), row.copy(cylinder = 3))
        assertEquals(DriveExportBuilder.buildKnockCsv(listOf(rows.first(), rows.last())),
            DriveExportBuilder.buildKnockCsv(rows))
    }

    @Test fun aReceivedResearchZeroHasAnAgeAndUnansweredSignalsDoNot() {
        val state = VehicleState(isConnected = true).markFresh("ignCorrCyl1", now = 1000L)
        val detail = state.toJsonObject(nowMs = 6700L)
        val ages = detail.getJSONObject("fieldAgesMs")
        assertEquals(5700L, ages.getLong("ignCorrCyl1"))
        assertFalse(ages.has("ignCorrCyl2"))
        assertFalse(ages.has("ignCorrCyl3"))
        assertFalse(ages.has("pcm03EfRaw"))
        DiagnosticLogger.lastVehicleState = state
        val summary = DiagnosticReportBuilder.buildSummaryText("t")
        assertTrue(summary.contains("PCM 03EC/ED/EE (unverified, signed / -512) : 0.0 ("))
    }
}

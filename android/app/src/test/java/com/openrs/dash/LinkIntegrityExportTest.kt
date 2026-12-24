package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.DiagnosticReportBuilder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * rc.8 reliability pass, #253 — the export's link-integrity diagnostics: the LINK INTEGRITY summary section and the
 * additive `linkIntegrity` / `vehicleState.fieldAgesMs` JSON (old fields unchanged). Counts only — never a raw line, an
 * identifier or an absolute time. The counters are fed by the production paths (BleWriteOutcomeTest, SlcanFramingModeTest,
 * Mode22LengthTest, ProberAttributionTest assert them there); here: formatting, session reset, ages and mode provenance.
 */
class LinkIntegrityExportTest {
    @Before fun session() { DiagnosticLogger.sessionStart("test", 0, prefs = null) }

    private fun summary() = DiagnosticReportBuilder.buildSummaryText("t")
    private fun json() = JSONObject(DiagnosticReportBuilder.buildDetailJson("t"))

    @Test fun `counters appear in the summary and the JSON block, and reset with the session`() {
        repeat(3) { DiagnosticLogger.countWrite(DiagnosticLogger.WRITE_SENT) }
        repeat(2) { DiagnosticLogger.countWrite(DiagnosticLogger.WRITE_POSSIBLY_DELIVERED) }
        DiagnosticLogger.countWrite(DiagnosticLogger.WRITE_NOT_SENT)
        DiagnosticLogger.countWrite(DiagnosticLogger.WRITE_UNCERTAIN)
        DiagnosticLogger.framingDecided(timestamped = true)
        DiagnosticLogger.countRefusedFrameLine(otherShape = true)
        DiagnosticLogger.countRefusedFrameLine(otherShape = false)
        DiagnosticLogger.countRefusedReply()
        repeat(4) { DiagnosticLogger.countAttributedNrc() }
        DiagnosticLogger.countUnattributedNrc()

        val text = summary()
        assertTrue(text, text.contains("─── LINK INTEGRITY"))
        assertTrue(text, text.contains("3 sent · 2 possibly delivered (GATT 13) · 1 not sent · 1 delivery unknown · 0 other failures"))
        assertTrue(text, text.contains("Framing  : timestamped (Z1 set on the adapter) · 2 frame line(s) refused (1 of the other shape, 0 shorter than its ID's decoder needs)"))
        assertTrue(text, text.contains("Replies  : 1 Mode 22 reply(ies) refused"))
        assertTrue(text, text.contains("NRC      : 4 attributed · 1 unattributed (PCM)"))
        assertFalse("the summary's Firmware line is what Sapphire parses — untouched", text.contains("Firmware: timestamped"))

        val li = json().getJSONObject("linkIntegrity")
        assertEquals(3, li.getJSONObject("writes").getInt("sent"))
        assertEquals(2, li.getJSONObject("writes").getInt("possiblyDelivered"))
        assertEquals(1, li.getJSONObject("writes").getInt("notSent"))
        assertEquals(1, li.getJSONObject("writes").getInt("deliveryUnknown"))
        assertEquals("timestamped", li.getString("framing"))
        assertEquals(2, li.getInt("refusedFrameLines"))
        assertEquals(1, li.getInt("refusedOtherShape"))
        assertEquals(1, li.getInt("refusedReplies"))
        assertEquals(4, li.getInt("nrcAttributed"))
        assertEquals(1, li.getInt("nrcUnattributed"))
        assertEquals("the existing field is unchanged", 1, json().getInt("nrcUnattributedTotal"))

        DiagnosticLogger.sessionStart("next", 0, prefs = null)
        val fresh = json().getJSONObject("linkIntegrity")
        assertEquals(0, fresh.getJSONObject("writes").getInt("sent"))
        assertEquals("undecided", fresh.getString("framing"))
        assertTrue(summary().contains("Framing  : not decided · 0 frame line(s) refused"))
    }

    @Test fun airTemperaturesKeepSeparateAgesAndMissingValues() {
        val now = System.currentTimeMillis()
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = true,
            intakeTempC = 0.0, ambientTempC = -2.75, manifoldChargeTempC = 24.0,
            fieldLastUpdateMs = mapOf("intakeTempC" to now - 2_000, "ambientTempC" to now - 61_000,
                "manifoldChargeTempC" to now + 60_000))
        val text = summary()
        assertTrue(text.contains("Intake     : last 0.00 °C"))
        assertTrue(text.contains("Ambient    : last -2.75 °C (stale"))
        assertTrue(text.contains("Charge Air : unavailable"))
        assertTrue(text.contains("IAT2       : last 24 °C (stale, clock changed)"))
        val state = json().getJSONObject("vehicleState")
        val ages = state.getJSONObject("fieldAgesMs")
        assertEquals(-99.0, state.getDouble("chargeAirTempC"), 0.0)
        assertEquals(24.0, state.getDouble("manifoldChargeTempC"), 0.0)
        assertFalse(ages.has("chargeAirTempC"))
        assertTrue(ages.getLong("ambientTempC") >= 61_000)
        assertTrue(ages.getLong("intakeTempC") >= 2_000)
        assertTrue(ages.getLong("manifoldChargeTempC") < 0)
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = false, chargeAirTempC = 21.5)
            .markFresh("chargeAirTempC", now = now)
        assertTrue(summary().contains("Charge Air : last 21.5 °C (stale"))
        assertTrue(summary().contains("IAT2       : unavailable"))
        assertFalse(json().getJSONObject("vehicleState").has("manifoldChargeTempC"))
    }

    @Test fun `thermal snapshot identifies held and missing readings and retains raw values and ages`() {
        val now = System.currentTimeMillis()
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = true, oilTempC = 0.0, ptuTempC = 43.0,
            fieldLastUpdateMs = mapOf("oilTempC" to now - 3_000L, "ptuTempC" to now - 61_000L))
        val text = summary()
        assertTrue(text, text.contains("Oil Temp   : last 0 °C"))
        assertTrue(text, text.contains("PTU Temp   : last 43 °C (stale"))
        assertTrue(text, text.contains("Coolant    : unavailable"))
        val state = json().getJSONObject("vehicleState")
        assertEquals(43.0, state.getDouble("ptuTempC"), 0.0)
        val ages = state.getJSONObject("fieldAgesMs")
        assertTrue(ages.getLong("ptuTempC") >= 61_000L)
        assertTrue(ages.getLong("oilTempC") >= 3_000L)
        assertFalse(ages.has("coolantTempC"))
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = false, coolantTempC = 85.0)
            .markFresh("coolantTempC", now = now)
        assertTrue(summary().contains("Coolant    : last 85 °C (stale"))
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = true, coolantTempC = 2.0)
            .markFresh("coolantTempC", now = now + 60_000L)
        assertTrue(summary().contains("Coolant    : last 2 °C (stale, clock changed)"))
    }

    @Test fun `the snapshot says what the drive mode rests on and how old the battery reading is`() {
        val now = System.currentTimeMillis()
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = true, driveMode = DriveMode.TRACK, batteryVoltage = 14.96,
            fieldLastUpdateMs = mapOf("driveMode" to now - 3_400, CanDecoder.MODE_RESOLVED_DETAIL_TAG to now - 4_400,
                CanDecoder.MODE_DETAIL_TAG to now - 1_400, "batteryVoltage" to now - 12_400))
        val text = summary()
        assertTrue(text, text.contains("Drive Mode : Track  (0x1B0 3 s ago, its 0x420 detail 4 s ago)"))
        assertTrue(text, text.contains("CHG (PCM)  : 14.96 V  (PCM 0x0304 as reported; last reply 12 s ago)"))
        val ages = json().getJSONObject("vehicleState").getJSONObject("fieldAgesMs")
        assertTrue(ages.toString(), ages.getLong("batteryVoltage") in 12_400L..13_400L)
        assertTrue(ages.toString(), ages.getLong("driveMode") in 3_400L..4_400L)
        assertTrue(ages.toString(), ages.has(CanDecoder.MODE_DETAIL_TAG) && ages.has(CanDecoder.MODE_RESOLVED_DETAIL_TAG))
        assertEquals("existing field unchanged", 14.96, json().getJSONObject("vehicleState").getDouble("batteryVoltage"), 0.0)
    }

    @Test fun `control - no report yet - no provenance text, no battery reply`() {
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = true)
        val text = summary()
        assertTrue(text, text.contains("Drive Mode : ${DriveMode.UNKNOWN.label}\n") || text.contains("Drive Mode : ${VehicleState().driveMode.label}\n"))
        assertTrue(text, text.contains("last reply never"))
    }

    @Test fun `tyre summary gives the last pressure and BCM receipt age for each available wheel`() {
        val now = System.currentTimeMillis()
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = true, tirePressLF = 33.95,
            tirePressLR = 36.5, tirePressRR = 35.0, tpmsSensorIdLF = 12345678L, tireTempLF = 0.0,
            fieldLastUpdateMs = mapOf("tirePressLF" to now, "tirePressLR" to now - 65_000L,
                "tirePressRR" to now + 60_000L, "tireTempLF" to now - 500L))
        val text = summary()
        assertTrue(text, "LF last 33.95 PSI" in text)
        assertTrue(text, "RF unavailable" in text)
        assertTrue(text, "LR last 36.50 PSI (stale" in text)
        assertTrue(text, "RR last 35.00 PSI (stale, clock changed)" in text)
        assertFalse(text, "12345678" in text)
        val state = json().getJSONObject("vehicleState")
        val ages = state.getJSONObject("fieldAgesMs")
        assertTrue(ages.getLong("tirePressLR") >= 65_000L)
        assertTrue(ages.getLong("tireTempLF") >= 500L)
        assertFalse(ages.has("tirePressRF"))
        assertEquals(33.95, state.getDouble("tirePressLF"), 0.0)
        assertFalse(state.toString().contains("12345678"))
        DiagnosticLogger.lastVehicleState = VehicleState(isConnected = false, tirePressLF = 30.0)
            .markFresh("tirePressLF", now = now)
        assertTrue(summary().contains("LF last 30.00 PSI (stale"))
    }

    @Test fun `ending a session marks even a recent logged tyre reading as stale`() {
        val snapshot = VehicleState(isConnected = true, tirePressLF = 34.95)
            .markFresh("tirePressLF", now = System.currentTimeMillis())
        fun log() = DiagnosticLogger.logFrame(0x090, ByteArray(8), snapshot, "", null)
        log()
        assertFalse(summary().contains("LF last 34.95 PSI (stale"))
        DiagnosticLogger.linkDown = true
        assertTrue(summary().contains("LF last 34.95 PSI (stale"))
        DiagnosticLogger.linkDown = false    // handshake, still no decoded frame on this attempt
        assertTrue(summary().contains("LF last 34.95 PSI (stale"))
        log()
        assertFalse(summary().contains("LF last 34.95 PSI (stale"))
        DiagnosticLogger.sessionEnd()
        assertTrue(summary().contains("LF last 34.95 PSI (stale"))
        // A pending frame from the closing link cannot make a reading live again.
        log()
        assertTrue(summary().contains("LF last 34.95 PSI (stale"))
        session()
        log()
        assertFalse(summary().contains("LF last 34.95 PSI (stale"))
    }

    @Test fun clockAdjustmentDuringSleepCannotReviveRecordedRpmOrSpeed() {
        val now = System.currentTimeMillis()
        val old = android.os.SystemClock.elapsedRealtimeNanos() - 3_500_000_000L
        val state = VehicleState(isConnected = true, rpm = 6000.0, speedKph = 90.0, barometricPressure = 99.0,
            controlReceipts = com.openrs.dash.data.ControlReceipts(speedReceiptMs = now, baroReceiptMs = now,
                speedElapsedNanos = old, rpmElapsedNanos = old))
        DiagnosticLogger.lastVehicleState = state
        val text = summary()
        assertTrue(text.contains("RPM        : last 6000 (stale"))
        assertTrue(text.contains("Speed      : last 90.0 km/h / 55.9 mph (stale"))
        val ages = json().getJSONObject("vehicleState").getJSONObject("fieldAgesMs")
        for (tag in listOf("rpm", "speedKph", "barometricPressure")) assertTrue(ages.getLong(tag) >= 3500)
        assertFalse(json().getJSONObject("vehicleState").getBoolean("baroCurrent"))
        assertTrue(text.contains("Baro       : unavailable"))
        assertNull(com.openrs.dash.data.BoostRule.baroKpa(state, now))
        assertNull(com.openrs.dash.data.DriveState.freshSpeedKph(state, now))
        val gap = com.openrs.dash.data.PointGap
        assertTrue(gap.of(state, now) and gap.RPM != 0)
    }

    @Test fun adjustedWallClockCannotReviveDutyOrAnglesInDiagnostics() {
        val now = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val tags = listOf("wgdcDesired", "tipActualKpa", "tipDesiredKpa", "etcAngleActual", "etcAngleDesired")
        val state = VehicleState(isConnected = true, rpm = 3000.0, wgdcDesired = 50.0,
            tipActualKpa = 120.0, tipDesiredKpa = 123.0, etcAngleActual = 14.0, etcAngleDesired = 15.0)
        var current = state
        for ((i, tag) in tags.withIndex()) {
            val ageMs = if (tag.startsWith("etc")) 90_000L + i * 1000 else 5000L + i * 1000
            // Each decode used the same snapshot. Unrelated merges must leave the older clock intact.
            val reply = state.copy(controlReceipts = state.controlReceipts.copy(
                obdElapsedNanos = elapsed - ageMs * 1_000_000)).markFresh(tag, now = now)
            current = com.openrs.dash.data.ObdMerge.merge(current, reply)
        }
        DiagnosticLogger.lastVehicleState = current
        val text = summary()
        assertTrue(text.contains("WGDC       : last 50.0 % (stale"))
        assertTrue(text.contains("ETC Act/Des: last 14.0° (stale"))
        assertTrue(text.contains("/ last 15.0° (stale"))
        val detail = json().getJSONObject("vehicleState")
        assertEquals(50.0, detail.getDouble("wgdcDesired"), 0.0)
        val ages = detail.getJSONObject("fieldAgesMs")
        for ((i, tag) in tags.withIndex()) {
            assertTrue(tag, ages.getLong(tag) >= (if (tag.startsWith("etc")) 90_000L else 5000L) + i * 1000)
            assertFalse(tag, com.openrs.dash.data.PolledFreshness.isLive(current, tag, now))
        }
        val restored = com.openrs.dash.data.ObdMerge.merge(current, state.copy(wgdcDesired = 0.0,
            controlReceipts = state.controlReceipts.copy(obdElapsedNanos = android.os.SystemClock.elapsedRealtimeNanos()))
            .markFresh("wgdcDesired", now = now))
        assertTrue(com.openrs.dash.data.PolledFreshness.isLive(restored, "wgdcDesired", now))
        assertFalse(com.openrs.dash.data.PolledFreshness.isLive(restored, "tipActualKpa", now))
    }

    @Test fun speedRpmThrottleAndDutyNeverTurnMissingIntoZero() {
        DiagnosticLogger.lastVehicleState = VehicleState()
        val missing = summary()
        listOf("RPM        ", "Speed      ", "WGDC       ").forEach {
            assertTrue(missing.contains("$it: unavailable"))
        }
        assertTrue(missing.contains("ETC Act/Des: unavailable / unavailable"))
        val start = System.currentTimeMillis()
        val snapshot = VehicleState(isConnected = true, rpm = 2300.0, etcAngleDesired = 10.5, fieldLastUpdateMs = mapOf(
            "rpm" to start - 4000, "speedKph" to start, "wgdcDesired" to start,
            "etcAngleActual" to start + 30000, "etcAngleDesired" to start - 82000))
        DiagnosticLogger.lastVehicleState = snapshot
        val text = summary()
        assertTrue(text.contains("RPM        : last 2300 (stale"))
        assertTrue(text.contains("Speed      : last 0.0 km/h / 0.0 mph ("))
        assertTrue(text.contains("WGDC       : last 0.0 % ("))
        assertFalse(text.contains("WGDC       : last 0.0 % (stale"))
        assertTrue(text.contains("ETC Act/Des: last 0.0° (stale, clock changed) / last 10.5° (stale"))
        val ages = json().getJSONObject("vehicleState").getJSONObject("fieldAgesMs")
        for (tag in snapshot.fieldLastUpdateMs.keys) assertTrue(tag, ages.has(tag))
        assertTrue(ages.getLong("etcAngleActual") < 0)
        DiagnosticLogger.lastVehicleState = snapshot.copy(wgdcDesired = 94.9981689453125)
        assertTrue(summary().contains("WGDC       : last <95 % ("))
        DiagnosticLogger.lastVehicleState = snapshot.copy(wgdcDesired = 95.001220703125)
        assertTrue(summary().contains("WGDC       : last 95.0 % ("))
        DiagnosticLogger.lastVehicleState = snapshot.copy(isConnected = false)
        assertTrue(summary().contains("WGDC       : last 0.0 % (stale"))
    }
}

package com.openrs.dash

import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.defaultCellFor
import com.openrs.dash.data.resolveValue
import com.openrs.dash.ui.PowerPage
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.mixturePanel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class MixtureFreshnessTest {
    private val now = 1_000_000L
    private val prefs = UserPrefs()
    private val blank = "— —"
    private val fields = listOf("afrActual", "chargeAirTempC", "oilLifePct")
    private val live = VehicleState(
        isConnected = true, rpm = 2000.0, lastUpdate = now,
        afrActual = 14.7, afrDesired = 12.0, chargeAirTempC = -5.0, oilLifePct = 0.0,
        fieldLastUpdateMs = (fields + "afrDesired").associateWith { now }
    )

    @Test fun customReadingsExpireIndividuallyEvenWhileTrafficContinues() {
        for (tag in fields) {
            val cell = requireNotNull(defaultCellFor(tag))
            fun read(state: VehicleState) = resolveValue(state, prefs, cell, now)
            val stamps = live.fieldLastUpdateMs
            val limit = if (tag == "chargeAirTempC") 60_000L else 80_000L
            assertNotEquals(blank, read(live.copy(fieldLastUpdateMs = stamps + (tag to now - limit))).first)
            assertEquals(blank to 0.0, read(live.copy(fieldLastUpdateMs = stamps + (tag to now - limit - 1))))
            assertEquals(blank to 0.0, read(live.copy(fieldLastUpdateMs = stamps - tag)))
            assertEquals(blank to 0.0, read(live.copy(isConnected = false)))
        }
    }

    private fun panel(state: VehicleState) = mixturePanel(prefs, state, now, blank)

    @Test fun actualAndItsLambdaExpireTogetherWhileDesiredRemains() {
        val rows = panel(live.copy(fieldLastUpdateMs = mapOf("afrActual" to now - 80_001L, "afrDesired" to now)))
        assertEquals(listOf(blank, "12.00", blank), rows.map { it.second })
        assertEquals(listOf("", ":1", ""), rows.map { it.third })
    }

    @Test fun desiredNeedsItsOwnReply() {
        for (vs in listOf(live.copy(fieldLastUpdateMs = mapOf("afrActual" to now)),
            live.copy(fieldLastUpdateMs = live.fieldLastUpdateMs + ("afrDesired" to now - 80_001L)))) {
            assertEquals(listOf("14.70", blank, "1.000"), panel(vs).map { it.second })
        }
    }

    @Test fun stampedZeroIsDifferentFromNoReply() {
        val zero = live.copy(afrActual = 0.0, afrDesired = 0.0)
        assertEquals(listOf("0.00", "0.00", "0.000"), panel(zero).map { it.second })
        assertEquals("0.00:1", resolveValue(zero, prefs, requireNotNull(defaultCellFor("afrActual")), now).first)
        assertTrue(panel(zero.copy(fieldLastUpdateMs = emptyMap())).all { it.second == blank })
    }

    @Test fun aClockRollbackCannotMakeAHeldReadingCurrent() {
        val reversed = live.copy(fieldLastUpdateMs = live.fieldLastUpdateMs.mapValues { now + 1 })
        assertTrue(panel(reversed).all { it.second == blank })
        for (tag in fields) {
            assertEquals(blank, resolveValue(reversed, prefs, requireNotNull(defaultCellFor(tag)), now).first)
        }
    }

    @Test fun disconnectedPanelShowsNoReadingsOrUnits() {
        assertTrue(panel(live.copy(isConnected = false)).all { it.second == blank && it.third.isEmpty() })
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = OpenRSDashApp::class)
class MixtureReadoutTest {
    @Test fun commandedAndMeasuredZerosReachTheExpandedFuelCells() {
        var state = VehicleState(isConnected = true, rpm = 2000.0)
        for (did in listOf(0x44, 0x34)) {
            val frame = byteArrayOf(5, 0x62, 0xF4.toByte(), did.toByte(), 0, 0)
            ObdResponseParser.parsePcmResponse(frame, state) { state = it }
        }
        TripUiProbe.with({ PowerPage(state, UserPrefs()) }) {
            val texts = allTexts()
            assertTrue(texts.toString(), "CMD AFR" in texts && "AFR SEN1" in texts)
            assertEquals(texts.toString(), 2, texts.count { it == "0.00:1" })
        }
    }
}

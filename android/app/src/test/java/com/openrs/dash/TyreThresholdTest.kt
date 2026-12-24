package com.openrs.dash

import com.openrs.dash.ui.TyreThreshold
import com.openrs.dash.ui.asTyreLimit
import com.openrs.dash.ui.UnitConversions
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.units.tyreReading
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #219 — TPMS thresholds edited in the selected tyre unit; one canonical PSI set, never drifted by rounding. */
class TyreThresholdTest {

    @Test fun `stored PSI shows in BAR and an unchanged save keeps the exact PSI`() {
        val low = TyreThreshold.of(30f, "PSI").convert("PSI", "BAR")
        assertEquals("2.068", low.text)
        assertEquals(30f, low.resolvePsi("BAR")!!, 0f)
    }

    @Test fun `switching PSI ↔ BAR repeatedly never moves the stored value`() {
        var t = TyreThreshold.of(32.5f, "PSI")
        repeat(5) { t = t.convert("PSI", "BAR").convert("BAR", "PSI") }
        assertEquals(32.5f, t.resolvePsi("PSI")!!, 0f)
        assertEquals("32.5", t.text)
    }

    @Test fun `a value typed in BAR is converted to PSI once`() {
        val t = TyreThreshold.of(30f, "BAR").edit("2.20")
        assertEquals((2.20 / UnitConversions.PSI_TO_BAR).toFloat(), t.resolvePsi("BAR")!!, 0.0001f)   // ≈ 31.91 psi
    }

    @Test fun `an edit made in BAR survives a switch to PSI as the same pressure`() {
        val t = TyreThreshold.of(30f, "BAR").edit("2.40").convert("BAR", "PSI")
        assertEquals("34.809", t.text)
        assertEquals((2.40 / UnitConversions.PSI_TO_BAR).toFloat(), t.resolvePsi("PSI")!!, 0.0001f)
    }

    @Test fun `decimal comma input parses, nonsense doesn't`() {
        assertEquals((2.1 / UnitConversions.PSI_TO_BAR).toFloat(), TyreThreshold.of(30f, "BAR").edit("2,1").resolvePsi("BAR")!!, 0.0001f)
        for (invalid in listOf("abc", "NaN", "Infinity", "1e999")) {
            assertNull(TyreThreshold.of(30f, "PSI").edit(invalid).resolvePsi("PSI"))
        }
    }

    @Test fun `readings on either side of each half psi limit stay on the correct side in each unit`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            for (unit in listOf("PSI", "BAR", "KPA")) {
                for (raw in 110..1390 step 10) {
                    val limit = raw / 20f
                    val prefs = UserPrefs(tireUnit = unit, tireLowPsi = limit)
                    val editor = TyreThreshold.of(limit, unit).text.toDouble()
                    for (step in -2..2) {
                        val psi = (raw + step) / 20.0
                        val reading = prefs.tyreReading(psi).replace(',', '.').toDouble()
                        assertEquals("$unit at $psi vs $limit", psi.compareTo(limit.toDouble()), reading.compareTo(editor))
                    }
                }
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test fun `limits typed in kPa or bar keep both adjacent BCM steps on the correct side`() {
        for (unit in listOf("KPA", "BAR")) {
            for (kpa in 35..482) {
                val entry = if (unit == "KPA") kpa.toString() else (kpa / 100.0).toString()
                val stored = TyreThreshold.of(30f, unit).edit(entry).resolvePsi(unit)!!
                val prefs = UserPrefs(tireUnit = unit, tireLowPsi = stored)
                val shownLimit = TyreThreshold.of(stored, unit).text.toDouble()
                val raw = (stored * 20.0).toInt()
                for (tick in raw - 1..raw + 1) {
                    val psi = tick / 20.0
                    val reading = prefs.tyreReading(psi).replace(',', '.').toDouble()
                    assertEquals("$unit entry $entry, $psi psi", psi.compareTo(stored.asTyreLimit()), reading.compareTo(shownLimit))
                }
            }
        }
    }

    @Test fun `an adjacent metric edit does not change the physical limit or hide an exact match`() {
        for ((unit, input, expected) in listOf(Triple("KPA", "211", "210.29"), Triple("BAR", "2,11", "2.1029"))) {
            val low = TyreThreshold.of(30.5f, "PSI").convert("PSI", unit)
            val warn = TyreThreshold.of(34f, unit).edit(input)
            val p = UserPrefs(tireUnit = unit, tireLowPsi = low.resolvePsi(unit)!!, tireWarnPsi = warn.resolvePsi(unit)!!)
            assertEquals(expected, low.editorText(p))
            assertEquals(expected, p.tyreReading(30.5, Locale.ROOT))
            assertEquals(input, warn.editorText(p))
            assertEquals(30.5f, low.resolvePsi(unit)!!, 0f)
            for (raw in 608..615) {
                val psi = raw / 20.0
                val shown = p.tyreReading(psi, Locale.ROOT).toDouble()
                assertEquals(psi.compareTo(30.5), shown.compareTo(expected.toDouble()))
                assertEquals(psi.compareTo(p.tireWarnPsi.asTyreLimit()), shown.compareTo(input.replace(',', '.').toDouble()))
            }
        }
    }

    @Test fun `PSI editing is unchanged`() {
        assertEquals(28.5f, TyreThreshold.of(30f, "PSI").edit("28.5").resolvePsi("PSI")!!, 0f)
        assertEquals("30.0", TyreThreshold.of(30f, "PSI").text)
    }

    @Test fun `one sensor step on either side of the imbalance trigger stays visible in each unit`() {
        for (unit in listOf("PSI", "BAR", "KPA")) {
            val p = UserPrefs(tireUnit = unit, tireLowPsi = 28f, tireWarnPsi = 30f)
            for (steps in 79..81) {
                for (low in 100..(1400 - steps)) {
                    val spread = steps / 20.0
                    fun shown(raw: Int): Double {
                        val number = p.tyreReading(raw / 20.0, Locale.ROOT, spread).toDouble()
                        return when (unit) {
                            "BAR" -> number / UnitConversions.PSI_TO_BAR
                            "KPA" -> number * UnitConversions.KPA_TO_PSI
                            else -> number
                        }
                    }
                    val displayed = shown(low + steps) - shown(low)
                    assertEquals("$unit raw $low and ${low + steps}", spread, displayed, 0.015)
                }
            }
        }
        val p = UserPrefs()
        assertEquals("35,75", p.tyreReading(35.75, Locale.GERMANY, 3.95))
        assertEquals("35.8", p.tyreReading(35.75, Locale.ROOT, 3.5))
        val precise = p.copy(tireLowPsi = 31.800001f)
        assertEquals(precise.tyreReading(31.8), precise.tyreReading(31.8, currentSpreadPsi = 4.0))
    }

    @Test fun `pressure follows the requested locale at ordinary and extra precision`() {
        val p = UserPrefs()
        for (spread in listOf(3.5, 4.5)) {
            assertEquals("35.8", p.tyreReading(35.75, Locale.ROOT, spread))
            assertEquals("35,8", p.tyreReading(35.75, Locale.GERMANY, spread))
            assertEquals("246", p.copy(tireUnit = "KPA").tyreReading(35.75, Locale.ROOT, spread))
        }
        assertEquals("35.75", p.tyreReading(35.75, Locale.ROOT, 4.0))
        assertEquals("35,75", p.tyreReading(35.75, Locale.GERMANY, 4.0))
    }

    @Test fun `extra precision covers both edges of the imbalance display window`() {
        val p = UserPrefs()
        for (spread in listOf(3.85, 4.15)) {
            assertEquals("35.75", p.tyreReading(35.75, Locale.ROOT, spread))
            assertEquals("35,75", p.tyreReading(35.75, Locale.GERMANY, spread))
        }
    }
}

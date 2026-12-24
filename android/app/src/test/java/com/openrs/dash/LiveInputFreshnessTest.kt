package com.openrs.dash

import com.openrs.dash.data.DashCell
import com.openrs.dash.data.PointGap
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.resolveValue
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.trip.oilTrendValue
import com.openrs.dash.ui.trip.fuelTrendValue
import com.openrs.dash.ui.trip.recordedEconomy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveInputFreshnessTest {
    private val now = 10_000L
    private val prefs = UserPrefs()
    private val live = VehicleState(
        isConnected = true, lastUpdate = now, rpm = 3200.0, brakePressure = 42.0,
        throttleHasSource = true, throttlePct = 37.0, accelPedalPct = 63.0
    )

    private fun read(vs: VehicleState, key: String) =
        resolveValue(vs, prefs, DashCell(key, "bar", key), now)

    @Test fun rawSpeedAndLowFuelExpireIndependentlyOfConfirmation() {
        val v = live.copy(speedKph = 470.94, fuelLevelPct = 5.0).markFresh("speedKph", "fuelLevelPct", now = now)
        assertEquals(470.94, read(v, "speedKph").second, 0.0)
        assertEquals(5.0, read(v, "fuelLevelPct").second, 0.0)
        assertNull(PointGap.liveSpeed(v, now + 2001))
        assertNull(PointGap.liveFuel(v, now + 2001))
    }

    @Test fun historicalSessionAveragesAreNotDriveAverages() {
        val old = DriveEntity(startTime = 1, distanceKm = 10.0, avgFuelL100km = 5.2)
        assertNull(old.recordedEconomy())
        assertEquals(10.4, old.copy(fuelUsedL = 1.04).recordedEconomy()!!, 0.001)
        assertEquals(20.8, old.copy(fuelUsedL = 1.04, fuelSpanKm = 5.0, avgFuelL100km = 20.8).recordedEconomy()!!, 0.001)
    }

    @Test fun missingTrendSamplesStayMissingAcrossUnits() {
        val drive = DriveEntity(startTime = 1000, peakOilTempC = -99.0, avgFuelL100km = 0.0)
        for (unit in listOf("C", "F")) {
            val p = prefs.copy(tempUnit = unit)
            assertNull(drive.oilTrendValue(p))
            assertNull(drive.fuelTrendValue(p))
            assertEquals(if (unit == "C") 0f else 32f, drive.copy(peakOilTempC = 0.0).oilTrendValue(p)!!, 0f)
        }
    }

    @Test fun connectedInputsExpireIndividuallyWithRecordedSamples() {
        for ((key, flag) in listOf("rpm" to PointGap.RPM, "brakePressure" to PointGap.BRAKE, "throttlePct" to PointGap.THROTTLE)) {
            for (age in listOf(0L, 2000L, 2001L, 4000L, -1L)) {
                val vs = live.copy(fieldLastUpdateMs = mapOf("wheelSpeeds" to now, key to now - age))
                val gap = age !in 0L..2000L
                assertEquals(gap, PointGap.of(vs, now) and flag != 0)
                assertEquals("$key age $age", gap, read(vs, key).first.startsWith("—"))
                if (gap) assertEquals(0.0, read(vs, key).second, 0.0)
            }
        }
    }

    @Test fun aFreshPedalDoesNotMaskAStaleThrottleAndViceVersa() {
        val pedal = live.copy(fieldLastUpdateMs = mapOf("accelPedalPct" to now, "throttlePct" to now - 3000))
        assertEquals("— —", read(pedal, "throttlePct").first)
        assertEquals("63%", read(pedal.copy(throttleHasSource = false), "throttlePct").first)
        val throttle = live.copy(fieldLastUpdateMs = mapOf("throttlePct" to now))
        assertEquals("37%", read(throttle, "throttlePct").first)
        assertEquals("— —", read(throttle.copy(throttleHasSource = false), "throttlePct").first)
    }

    @Test fun gearNeedsCurrentInputsOrAnIndependentReport() {
        val drive = live.copy(speedKph = 65.0).markFresh("rpm", "speedKph", now = now)
        assertEquals(drive.gearDisplay, PointGap.liveGear(drive, now + 2000))
        assertNull(PointGap.liveGear(drive.markFresh("rpm", now = now + 2001), now + 2001))
        assertNull(PointGap.liveGear(drive.markFresh("speedKph", now = now + 2001), now + 2001))
        val direct = live.copy(gear = 2).markFresh("gear", now = now)
        assertEquals("2", PointGap.liveGear(direct, now))
        assertNull(PointGap.liveGear(direct, now + 2001))
        assertNull(PointGap.liveGear(direct.copy(isConnected = false), now))
        val reverse = live.copy(reverseStatus = true).markFresh("accelPedalPct", now = now)
        assertEquals("R", PointGap.liveGear(reverse, now))
        assertNull(PointGap.liveGear(reverse, now + 2001))
    }

    @Test fun missingDisconnectedAndRecoveredZeroAreDistinct() {
        val fresh = live.copy(brakePressure = 0.0, fieldLastUpdateMs = mapOf("brakePressure" to now))
        assertEquals("— —", read(live, "brakePressure").first)
        assertEquals("— —", read(fresh.copy(isConnected = false), "brakePressure").first)
        assertEquals("0", read(fresh, "brakePressure").first)
        assertEquals("— —", read(fresh, "rpm").first)
    }
}

package com.openrs.dash

import android.os.SystemClock
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ChargeTarget
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.GaragePage
import com.openrs.dash.ui.LocalWallClock
import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.garageChargeAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** #770: the CAR card and the Car sheet distinguish the initial zero from a PCM 0x0304 reply. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class GarageChargeTargetTest {
    private val at = 100_000L
    private var now by mutableLongStateOf(at)
    private var car by mutableStateOf(VehicleState(isConnected = true))
    private val garage: @Composable () -> Unit = {
        CompositionLocalProvider(LocalWallClock provides { now }) {
            GaragePage(emptyList(), car, UserPrefs(), SnackbarHostState())
        }
    }

    private fun TripUiProbe.cardCharge(): List<String> {
        val heading = checkNotNull(nodeWithText("CAR"))
        val card = texts(checkNotNull(clickable(heading)))
        val label = card.indexOf("CHG (PCM)")
        val next = card.indexOf("SoC")
        check(label >= 0 && next > label) { "CAR readouts: $card" }
        return card.subList(label + 1, next)
    }

    // ReadoutGrid puts labels and values in separate rows and pairs them by TalkBack traversal index.
    private fun TripUiProbe.detailCharge(): List<String> {
        val sheet = checkNotNull(windowWith("Car"))
        assertTrue("Car detail has the BATTERY panel", "BATTERY" in texts(sheet))
        val caption = nodes(sheet).single { textOf(it) == "CHG (PCM)" }.parent!!
        val valueIndex = caption.config[SemanticsProperties.TraversalIndex] + 1f
        return texts(caption.parent!!.children.single {
            it.config.getOrNull(SemanticsProperties.TraversalIndex) == valueIndex
        })
    }

    private fun TripUiProbe.assertCharge(value: String, sub: String? = null) {
        idle(6)
        assertEquals("CAR", listOfNotNull(value, sub?.takeIf { it == "STALE" }), cardCharge())
        assertEquals("Car detail BATTERY", listOfNotNull(value, sub), detailCharge())
    }

    @Test fun beforeFirstConnectionTheCardIsBlankAndCarAsksToConnect() {
        car = VehicleState()
        TripUiProbe.with(garage) {
            assertEquals(listOf("— —"), cardCharge())
            tap("CAR")
            assertTrue("Connect to view live data" in texts(checkNotNull(windowWith("Car"))))
        }
    }

    @Test fun connectedWithoutAPcmReplyEvenWhenOtherBatteryFieldsHaveReported() {
        car = car.copy(batterySoc = 80.0, batteryChargingVoltageDesired = 13.5,
            fieldLastUpdateMs = mapOf("batterySoc" to at - 70_000L, "batteryChargingVoltageDesired" to at))
        TripUiProbe.with(garage) {
            tap("CAR")
            assertEquals(listOf("— —", "WARMING"), detailCharge())
            assertEquals(listOf("— —"), cardCharge())
        }
    }

    @Test fun invalidValuesAndMissingOrNonpositiveReceiptsAreNeverHeld() {
        TripUiProbe.with(garage) {
            tap("CAR")
            for (stamp in listOf(null, 0L, -1L)) {
                car = car.copy(batteryVoltage = 14.2,
                    fieldLastUpdateMs = stamp?.let { mapOf(ChargeTarget.TAG to it) }.orEmpty())
                assertCharge("— —", "WARMING")
            }
            for (volts in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
                car = car.copy(batteryVoltage = volts).markFresh(ChargeTarget.TAG, now = at)
                assertCharge("— —", "N/A")
            }
        }
    }

    @Test fun decodedZeroIsDisplayedAndHeldOnDisconnect() {
        val zero = byteArrayOf(5, 0x62, 0x03, 0x04, 0, 0)
        ObdResponseParser.parsePcmResponseAt(zero, car, at) { car = ObdMerge.merge(car, it) }
        TripUiProbe.with(garage) {
            tap("CAR")
            assertCharge("0.00 V")
            car = car.copy(isConnected = false)
            idle(6)
            assertEquals(listOf("0.00 V", "STALE"), cardCharge())
            assertTrue("Connect to view live data" in texts(checkNotNull(windowWith("Car"))))
        }
    }

    @Test fun wallOnlyReplyIsFreshThroughSixtySecondsThenHeld() {
        car = car.copy(batteryVoltage = 14.2, fieldLastUpdateMs = mapOf(ChargeTarget.TAG to at))
        TripUiProbe.with(garage) {
            tap("CAR")
            assertCharge("14.20 V")
            now = at + 60_000L
            assertCharge("14.20 V")
            now++
            assertCharge("14.20 V", "STALE")
        }
    }

    private fun targetWithElapsedReceipt(): VehicleState {
        val base = VehicleState(isConnected = true)
        val reply = base.copy(batteryVoltage = 14.2,
            controlReceipts = base.controlReceipts.copy(obdElapsedNanos = SystemClock.elapsedRealtimeNanos()))
        return ObdMerge.merge(base, reply.markFresh(ChargeTarget.TAG, now = at))
    }

    @Test fun sleepCountsEvenWhenTheWallClockMovesBack() {
        val target = targetWithElapsedReceipt()
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(60))
        assertEquals(TempAvail.AVAILABLE, target.garageChargeAvailability(at + 59_000L))
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertEquals(TempAvail.STALE, target.garageChargeAvailability(at + 1L))
    }

    @Test fun aWallCorrectionAndANewSocReplyCannotReviveThePcmTarget() {
        car = targetWithElapsedReceipt()
        // Advance uptime too so Robolectric's Compose frames keep the elapsed gap after the clock correction.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(62))
        now = at + 59_000L
        car = ObdMerge.merge(car, car.copy(batterySoc = 80.0,
            controlReceipts = car.controlReceipts.copy(obdElapsedNanos = SystemClock.elapsedRealtimeNanos()))
            .markFresh("batterySoc", now = now))
        TripUiProbe.with(garage) {
            tap("CAR")
            assertCharge("14.20 V", "STALE")
            now = at + 1L
            assertCharge("14.20 V", "STALE")
        }
    }
}

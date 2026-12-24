package com.openrs.dash.can

import com.openrs.dash.data.ControlReceipts
import com.openrs.dash.data.VehicleState

/**
 * PCM replies are parsed inline. The CAN collector can still be applying older frames.
 * Keep only the latest 0x090 and its #251 evidence in wire order, one instance per adapter
 * attempt. This never publishes a reading or sets peaks. ObdMerge takes only polled fields.
 */
internal class EngineAtIngress {
    private var latest = ControlReceipts()
    private var rpm = 0.0
    private var baro = 0.0

    fun accept(data: ByteArray, ms: Long, line: ReceivedLine, state: VehicleState) {
        if (!state.acceptsReceipt(line.nanos)) return
        val last = latest.rpmReceiptNanos
        val reset = state.controlReceipts.peaksResetNanos
        val prior = when {
            last == null || !state.acceptsReceipt(last) -> ControlReceipts()
            reset != null && last <= reset -> latest.withoutConfirmation()
            else -> latest
        }
        val value = CanDecoder.engineRpm(data)
        val next = prior.withRpm(rpm, value, ms, line.nanos, line.elapsedNanos)
        latest = if (reset != null && line.nanos <= reset) next.withoutConfirmation() else next
        rpm = value
        baro = CanDecoder.engineBaroKpa(data)
    }

    /** Keep the parser's OBD clocks. A DIAG reset also fences an already-read 0x090. */
    fun snapshot(state: VehicleState): VehicleState {
        val at = latest.rpmReceiptNanos
        val valid = at != null && state.acceptsReceipt(at)
        val r = state.controlReceipts
        return state.copy(
            rpm = if (valid) rpm else 0.0,
            barometricPressure = if (valid) baro else 0.0,
            fieldLastUpdateMs = if (valid) state.fieldLastUpdateMs else state.fieldLastUpdateMs - CanDecoder.RPM_TAG,
            controlReceipts = r.copy(
                baroReceiptMs = latest.baroReceiptMs.takeIf { valid },
                rpmReceiptNanos = at.takeIf { valid },
                rpmElapsedNanos = latest.rpmElapsedNanos.takeIf { valid },
                rpmRise = latest.rpmRise.takeIf { valid },
            ),
        )
    }
}

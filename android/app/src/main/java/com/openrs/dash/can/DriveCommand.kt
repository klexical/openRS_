package com.openrs.dash.can

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Result of a drive mode command attempt.
 */
sealed class DriveCommandResult {
    object Success : DriveCommandResult()
    data class Failed(val message: String, val uncertain: Boolean = false) : DriveCommandResult()
    object Busy : DriveCommandResult()
    object NoConfirmation : DriveCommandResult()
    /** The car reported another mode after the request (#252). Nothing further was sent: only the driver's tap on [offer] can send again. */
    data class LandedElsewhere(val offer: DriveModeOffer) : DriveCommandResult()
    /** The link dropped or was replaced while waiting for the car — nothing is confirmed, no correction is sent. */
    object ConnectionLost : DriveCommandResult()
}

/** Shared in-flight command state. Header reads this to gate MODE-pill pulse. */
val driveModePending = mutableStateOf<DriveMode?>(null)

/**
 * Shared mode-change confirmation state. Set by the dock on a successful change,
 * cleared ~1.2s later. Header border + bottom nav indicator read this to render
 * a short ambient tint in the newly-selected mode's color.
 */
val modeChangeBreath = mutableStateOf<DriveMode?>(null)

/** Mode-specific success haptic. Reinforces that the car actually switched. */
fun successHapticFor(mode: DriveMode): HapticFeedbackType = when (mode) {
    DriveMode.NORMAL -> HapticFeedbackType.VirtualKey
    DriveMode.SPORT  -> HapticFeedbackType.Confirm
    DriveMode.TRACK  -> HapticFeedbackType.Reject
    DriveMode.DRIFT  -> HapticFeedbackType.GestureEnd
    else             -> HapticFeedbackType.Confirm
}

/**
 * Executes the full drive mode change flow:
 *   1. Send command via [FirmwareCommandSender] (WiFi REST or BLE AT+FRS)
 *   2. 2-second settling delay
 *   3. 15-second CAN polling for confirmation
 *
 * A request that may still be carried out ([FirmwareFailure.mayBeCarriedOut]: no answer in time after the write went
 * out) is watched the same way without the settling delay (#694).
 * The adapter reply is logged separately. Either wait can end without enough evidence of the car’s state (#252).
 *
 * One call sends one command (#252): a timeout or a landing in another mode never sends another by itself, so a mode the
 * driver selected by hand during the wait stands. A landing elsewhere comes back as [DriveCommandResult.LandedElsewhere],
 * and only the driver's tap on its offer starts a new request ([askDriver]).
 *
 * The adapter's OK is only acceptance. Confirmation is the car reporting [targetMode] in a resolved 0x1B0 frame
 * stamped AFTER the request ([STAMP_TAG]) on the SAME connection ([connectionId]) — a cached / held matching value never
 * confirms, a transient mode on the way (Track via Sport) isn't judged until the window ends, and a reconnect while
 * waiting is [DriveCommandResult.ConnectionLost]. The report must be corroborated after the request
 * (#252, [reportedAfter]): two agreeing 0x1B0 reports, and for Sport / Track two agreeing 0x420 details before them — a
 * detail cached before the request, a 0x420 flip after the last 0x1B0, an undocumented 0x420 or any single frame never
 * confirms, and never makes an offer. A matching report says what the car is in after the request, not that
 * the request caused it. Timing is unchanged.
 *
 * Returns a [DriveCommandResult] — callers map it to UI feedback.
 */
suspend fun executeDriveModeChange(
    sender: FirmwareCommandSender,
    targetMode: DriveMode,
    currentMode: DriveMode,
    state: () -> VehicleState = { OpenRSDashApp.instance.vehicleState.value },
    connectionId: () -> Int = { com.openrs.dash.service.CanDataService.link.connectionEpoch },
    clock: (() -> Long)? = null,
    firmwareLabel: () -> String = { OpenRSDashApp.instance.firmwareVersionLabel.value },
): DriveCommandResult {
    // Keep the original link through the late-answer wait. Time the request only after it (#720).
    val link = connectionId()
    sender.readyToSend()
    if (connectionId() != link) return connectionLost(targetMode)
    DiagnosticLogger.event("DM_CMD",
        "Pre-flight: current=$currentMode, modeDetail=0x${CanDecoder.modeDetail420Hex}, fw=${firmwareLabel()}")
    DiagnosticLogger.event("DM_CMD",
        "Sending driveMode=${targetMode.toFirmwareInt()} (${targetMode.label})")

    var requestedAt = 0L
    var submitted = Long.MAX_VALUE
    var request = CommandTimer(clock)
    fun markWrite(nanos: Long) {
        submitted = nanos
        request = CommandTimer(clock)
        requestedAt = clock?.invoke() ?: System.currentTimeMillis()
        DriveModeRequests.lastSentAtMs = requestedAt
    }
    fun elapsedMs() = request.ms()
    val mode = targetMode.toFirmwareInt()
    val answer = FirmwareAnswer()
    val result = answer.send {
        if (sender is LoggedCommandSender) sender.setDriveMode(mode, ::markWrite)
        else { markWrite(System.nanoTime()); sender.setDriveMode(mode) }
    }
    if (connectionId() != link) return connectionLost(targetMode)
    // The watch starts at the answer and includes the existing settle when accepted.
    val watch = answer.watch(result, clock)
    val deadline = if (result.isSuccess) 17_000L else 15_000L
    var unanswered: String? = null   // the failure of a request that may still be carried out: the car is watched, and a wait with no result reads as it
    if (result.isFailure) {
        val ex = result.exceptionOrNull()
        if (ex is BusyException) {
            DiagnosticLogger.event("DM_CMD", "FAILED: ${ex.message}")   // BusyException's own fixed text, unchanged in the export
            return DriveCommandResult.Busy
        }
        val reason = FirmwareFailure.textOf(ex)   // fixed text only: never an exception's message (#604)
        if (!FirmwareFailure.mayBeCarriedOut(reason)) {
            val uncertain = FirmwareFailure.uncertain(reason)
            DiagnosticLogger.event("DM_CMD", (if (uncertain) "NOT CONFIRMED: " else "FAILED: ") + reason)
            return DriveCommandResult.Failed(FirmwareFailure.driveModeFailed(reason), uncertain)
        }
        // #694: the request was written and only the answer is missing. In a captured Bluetooth session the adapter
        // carried out both such requests, so the car is watched as after an acceptance. Nothing is sent again.
        unanswered = reason
        DiagnosticLogger.event("DM_CMD", "NO ANSWER from the adapter (${targetMode.label}) — the request was written and " +
            "may still be carried out; watching the car, nothing sent again")
    } else {
        DiagnosticLogger.event("DM_CMD", "ACCEPTED by the adapter (${targetMode.label}) — not yet confirmed by the car")

        // Settling delay: firmware needs time to press the mode button and
        // ECU needs time to broadcast the new mode on 0x420 (~600 ms interval).
        // SLCAN data showed up to 4s firmware delay on cold start.
        delay((2_000L - watch.ms()).coerceAtLeast(0L))
    }

    // Bound the existing 150 polls by elapsed time too. A delayed final poll may
    // validate that an earlier landing still stands, but cannot establish a new one.
    var lastInWindow: VehicleState? = null
    for (i in 0 until 150) {
        // The first poll is due 100 ms after settling. A delayed continuation may already owe it.
        if (i > 0 || result.isFailure) delay(100)
        else delay((2_100L - watch.ms()).coerceIn(0L, 100L))
        val observed = state()
        if (!observed.isConnected || connectionId() != link) return connectionLost(targetMode)
        if (watch.ms() > deadline) break
        lastInWindow = observed
        if (observed.driveMode == targetMode && reportedAfter(observed, targetMode, requestedAt, submitted)) {
            DiagnosticLogger.event("DM_CMD", "CONFIRMED by CAN: ${targetMode.label} reported " +
                "${elapsedMs()} ms after the request (the car's state after it — not proof the request caused it)")
            return DriveCommandResult.Success
        }
    }

    val live = state()
    if (!live.isConnected || connectionId() != link) return connectionLost(targetMode)
    val landed = live.driveMode
    // Only a mode the car reported after the request can be an overshoot — never a held value or unresolved evidence
    val landedFresh = lastInWindow?.let { seen ->
        seen.driveMode == landed && seen.controlReceipts.runStart == live.controlReceipts.runStart &&
            seen.fieldLastUpdateMs[CanDecoder.modeRunTag(landed)] == live.fieldLastUpdateMs[CanDecoder.modeRunTag(landed)] &&
            reportedAfter(seen, landed, requestedAt, submitted) && reportedAfter(live, landed, requestedAt, submitted)
    } == true

    // The car is in another mode, by this request or by the driver's hand: the app can't tell which, so it only asks.
    if (landedFresh && landed != targetMode && landed != DriveMode.UNKNOWN && landed != currentMode) {
        DiagnosticLogger.event("DM_CMD",
            "LANDED ELSEWHERE: car reports ${landed.label}, requested ${targetMode.label} — nothing further sent, driver asked")
        return DriveCommandResult.LandedElsewhere(DriveModeOffer(
            targetMode, landed, link, live.fieldLastUpdateMs[CanDecoder.modeRunTag(landed)] ?: 0L, live.controlReceipts.runStart))
    }

    DiagnosticLogger.event("DM_CMD",
        "NOT CONFIRMED — adapter ${if (unanswered != null) "gave no answer" else "accepted"}, no CAN report of ${targetMode.label} after the request in " +
        "${elapsedMs()} ms (watched for 15 s${if (unanswered != null) "" else " after a 2 s settle"}) " +
        "(current=$landed${if (landedFresh) "" else ", not reported since the request"}, target=$targetMode, " +
        "modeDetail420=0x${CanDecoder.modeDetail420Hex})")
    return DriveCommandResult.NoConfirmation
}

/**
 * What the driver is asked after a landing elsewhere (#252). It holds only while the car is still on [observed], in the same run of
 * reports, on the same connection ([connection], the link's connection epoch), so a tap can't send after a reconnect or a further change.
 */
data class DriveModeOffer(val requested: DriveMode, val observed: DriveMode, val connection: Int, val observedRunStart: Long,
                          val observedRunNanos: Long? = null) {
    fun stands(vs: VehicleState, connectionNow: Int): Boolean =
        vs.isConnected && connectionNow == connection && vs.driveMode == observed &&
            vs.fieldLastUpdateMs[CanDecoder.modeRunTag(observed)] == observedRunStart &&
            vs.controlReceipts.runStart == observedRunNanos
}

/** How long an unanswered offer stays up. A default the owner can change. */
const val DRIVE_MODE_OFFER_TIMEOUT_MS = 30_000L
private const val OFFER_POLL_MS = 100L

/**
 * Puts [offer] to the driver through [ask] (true = tapped), and takes it away on the timeout or as soon as it stops holding. True only for a
 * tap on an offer that still holds at that moment: the caller then makes a normal new request. Otherwise nothing is sent. Logs the answer.
 */
suspend fun askDriver(
    offer: DriveModeOffer,
    ask: suspend () -> Boolean,
    state: () -> VehicleState = { OpenRSDashApp.instance.vehicleState.value },
    connectionId: () -> Int = { com.openrs.dash.service.CanDataService.link.connectionEpoch },
): Boolean = coroutineScope {
    val asking = async { withTimeoutOrNull(DRIVE_MODE_OFFER_TIMEOUT_MS) { ask() } }
    val watch = launch {
        while (offer.stands(state(), connectionId())) delay(OFFER_POLL_MS)
        asking.cancel()
    }
    val tapped = try { asking.await() } catch (e: CancellationException) { ensureActive(); null }
    watch.cancel()
    val send = tapped == true && offer.stands(state(), connectionId())
    DiagnosticLogger.event("DM_CMD", when {
        send -> "Driver asked for ${offer.requested.label} with the car on ${offer.observed.label}"
        !offer.stands(state(), connectionId()) -> "Offer withdrawn, nothing sent: connection or mode changed"
        tapped == null -> "Offer timed out, nothing sent"
        else -> "Offer dismissed, nothing sent"
    })
    send
}

/** Freshness tag for drive mode — stamped by resolved 0x1B0 frames (CanDecoder: a changed mode at once, unchanged ≤ 1 s). */
const val STAMP_TAG = "driveMode"

/**
 * [mode] rests on corroborated reports received after [requestedAt] (#252) — no single frame is enough:
 *  - the current run of resolved 0x1B0 reports is [mode], and two of its reports are after the request
 *    ([CanDecoder.MODE_RUN_PREV_TAG] and the "driveMode" stamp);
 *  - for Sport / Track, which 0x1B0 alone can't tell apart, the latest report resolved with a 0x420 detail corroborated by
 *    the agreeing detail before it, both after the request ([CanDecoder.MODE_RESOLVED_PAIR_TAG]).
 * The same rule gates an offer, so a single wrong-mode frame never asks the driver anything.
 */
private fun reportedAfter(vs: VehicleState, mode: DriveMode, requestedAt: Long, submitted: Long): Boolean {
    val s = vs.fieldLastUpdateMs
    if (!s.containsKey(CanDecoder.modeRunTag(mode))) return false
    vs.controlReceipts.takeIf { it.mode != null }?.let { r ->
        fun later(at: Long?) = at != null && at - submitted > 0L
        return later(r.mode) && later(r.previousMode) &&
            (mode != DriveMode.SPORT && mode != DriveMode.TRACK || later(r.resolvedPair))
    }
    if ((s[STAMP_TAG] ?: Long.MIN_VALUE) <= requestedAt) return false
    if ((s[CanDecoder.MODE_RUN_PREV_TAG] ?: Long.MIN_VALUE) <= requestedAt) return false
    if (mode != DriveMode.SPORT && mode != DriveMode.TRACK) return true
    return (s[CanDecoder.MODE_RESOLVED_PAIR_TAG] ?: Long.MIN_VALUE) > requestedAt
}

private fun connectionLost(target: DriveMode): DriveCommandResult {
    DiagnosticLogger.event("DM_CMD", "CONNECTION CHANGED while waiting for ${target.label} — not confirmed, nothing further sent")
    return DriveCommandResult.ConnectionLost
}

// ── Legacy convenience overload ──────────────────────────────────────────────
// Used during transition — callers that still pass ctx+host create a WiFiFirmwareApi inline.

@Deprecated("Use FirmwareCommandSender overload", ReplaceWith("executeDriveModeChange(WiFiFirmwareApi(ctx, host), targetMode, currentMode)"))
suspend fun executeDriveModeChange(
    ctx: Context,
    host: String,
    targetMode: DriveMode,
    currentMode: DriveMode
): DriveCommandResult = executeDriveModeChange(WiFiFirmwareApi(ctx, host), targetMode, currentMode)

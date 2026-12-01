package com.openrs.dash.can

import com.openrs.dash.data.DriveMode

/**
 * #628: when the app last sent a drive-mode request, so a mode change the car reports without one is logged as "not
 * requested by the app". The firmware older than USB v1.62 / PRO v1.3 changed the mode by itself at start-up and the
 * export showed nothing. A change also reads "not requested" when the driver used the car's own mode button: the log
 * says who did not cause it, not who did. Plain fields (no Compose state): written from the command coroutine, read on
 * the frame path.
 */
object DriveModeRequests {
    /** A request's own change lands within the command's settle + confirmation window (2 s + 15 s, DriveCommand). */
    const val REQUEST_WINDOW_MS = 20_000L

    @Volatile var lastSentAtMs: Long = 0L

    private val KNOWN = setOf(DriveMode.NORMAL, DriveMode.SPORT, DriveMode.TRACK, DriveMode.DRIFT)

    /** The log line for a reported change [before] → [after] at [nowMs], or null when it is not one to log. */
    fun unrequestedChange(before: DriveMode, after: DriveMode, nowMs: Long, lastSent: Long = lastSentAtMs): String? {
        if (before == after || before !in KNOWN || after !in KNOWN) return null
        if (lastSent > 0L && nowMs - lastSent in 0..REQUEST_WINDOW_MS) return null
        return "${before.label} → ${after.label}: not requested by the app"
    }
}

package com.openrs.dash.ui

import com.openrs.dash.diagnostics.RawLogWindow

/**
 * The words of GARAGE's export choice (#767): how much raw log goes into an export. Written with the change; every
 * line here is the owner's to approve. Sizes read as Settings → "Data & logs" prints them ([LogSettingsText.size]).
 */
internal object ExportChoiceText {
    const val TITLE = "Export logs"
    const val INTRO = "Choose how much raw log goes in. Everything else in the export is small."
    const val THIS_SESSION = "RAW LOG, THIS SESSION"
    const val EARLIER = "EARLIER SESSIONS ON THIS PHONE"
    const val NO_SPACE = "Not enough free storage for this choice."
    const val CANCEL = "CANCEL"
    const val EXPORT = "EXPORT"

    fun window(w: RawLogWindow): String = when (w) {
        RawLogWindow.WHOLE -> "Whole session"
        RawLogWindow.LAST_HOUR -> "Last hour"
        RawLogWindow.LAST_15_MIN -> "Last 15 minutes"
    }

    /** A length of time to the minute: "under 1 min", "42 min", "1 h", "1 h 5 min". */
    fun length(ms: Long): String {
        val min = ms / 60_000L
        return when {
            min < 1 -> "under 1 min"
            min < 60 -> "$min min"
            min % 60 == 0L -> "${min / 60} h"
            else -> "${min / 60} h ${min % 60} min"
        }
    }

    /** Under an option: how long the part is and what it adds to the export. */
    fun detail(lengthMs: Long, bytes: Long): String = "${length(lengthMs)} · ${LogSettingsText.size(bytes)}"

    /** An earlier session whose header gives no start time is named by its number. */
    fun session(number: Int): String = "Session $number"

    fun total(rawBytes: Long): String = "Raw logs in this export: ${LogSettingsText.size(rawBytes)}"
}

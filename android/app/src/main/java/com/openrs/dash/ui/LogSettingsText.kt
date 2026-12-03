package com.openrs.dash.ui

/**
 * The words of Settings → "Data & logs" (#767). The option labels, the usage row ("Saved logs", "X of Y", the per cent
 * and the bar's two levels) and the four texts below them are the owner's; change one only on the owner's word. Sizes are binary (1 GB = 1024 MB), the same count the storage limit is applied with.
 */
internal object LogSettingsText {
    const val SECTION = "DATA & LOGS"
    const val KEEP = "Keep logs for"
    const val LIMIT = "Storage limit"
    const val CLEAR = "Clear saved logs"
    const val KEEP_FOREVER = "Until storage is full"
    const val KEEP_HELP = "Saved logs older than this are deleted. A log that was never put into an export stays " +
        "until the storage limit needs its space."
    const val LIMIT_HELP = "Past this size the oldest saved logs are deleted, exported ones first. Recording never stops for it."
    const val COVERS = "Logs are the raw logs, event logs, saved export ZIPs, crash files, connection history and " +
        "fault-scan history. Saved drives are never deleted here."
    const val CLEAR_CONFIRM = "Delete every saved log on this phone? Saved drives stay. The session being recorded now stays too."
    const val CLEAR_YES = "CLEAR"
    const val CLEAR_NO = "CANCEL"
    const val CLEARED = "Saved logs cleared."

    fun keepLabel(days: Int): String = if (days <= 0) KEEP_FOREVER else "$days days"
    fun keepDays(label: String): Int = AppSettings.LOG_KEEP_DAYS_OPTIONS.first { keepLabel(it) == label }

    fun limitLabel(mb: Int): String = if (mb >= 1024 && mb % 1024 == 0) "${mb / 1024} GB" else "$mb MB"
    fun limitMb(label: String): Int = AppSettings.LOG_STORAGE_LIMIT_MB_OPTIONS.first { limitLabel(it) == label }

    /** A size as the section prints it: whole MB below 1 GB (anything under 1 MB that is not empty reads "under 1 MB"), one decimal of GB from there. */
    fun size(bytes: Long): String {
        val mib = 1024L * 1024
        return when {
            bytes <= 0 -> "0 MB"
            bytes < mib -> "under 1 MB"
            bytes < 1024 * mib -> "${bytes / mib} MB"
            else -> "%.1f GB".format(java.util.Locale.US, bytes / (1024.0 * mib))
        }
    }

    /**
     * How much of the limit is used, in whole per cent, rounded down so a figure is never one the logs have not
     * reached: "30%", "under 1%" for anything above nothing, above 100 while a limit is smaller than what is saved.
     */
    fun percent(usedBytes: Long, limitMb: Int): String {
        val limit = limitMb * 1024L * 1024
        if (usedBytes <= 0 || limit <= 0) return "0%"
        val pct = usedBytes * 100 / limit
        return if (pct < 1) "under 1%" else "$pct%"
    }

    /** The filled part of the usage bar, 0 to 1: a full bar from the limit up. */
    fun fraction(usedBytes: Long, limitMb: Int): Float =
        if (limitMb <= 0) 0f else (usedBytes.toDouble() / (limitMb * 1024.0 * 1024)).coerceIn(0.0, 1.0).toFloat()

    /** From here the usage bar is amber, and from [CRIT_FROM_PCT] the critical colour (the owner's levels; not taken from any other product). */
    const val WARN_FROM_PCT = 75
    const val CRIT_FROM_PCT = 90

    /** The usage bar's state by how full the limit is: NORMAL, WARN from [WARN_FROM_PCT] per cent, CRIT from [CRIT_FROM_PCT]. */
    fun level(usedBytes: Long, limitMb: Int): Level {
        val limit = limitMb * 1024L * 1024
        if (usedBytes <= 0 || limit <= 0) return Level.NORMAL
        val pct = usedBytes * 100 / limit
        return when {
            pct >= CRIT_FROM_PCT -> Level.CRIT
            pct >= WARN_FROM_PCT -> Level.WARN
            else -> Level.NORMAL
        }
    }

    const val USAGE = "Saved logs"
    fun usedOf(usedBytes: Long, limitMb: Int): String = "${size(usedBytes)} of ${limitLabel(limitMb)}"

    // SAVE with a shorter time or a smaller limit that deletes logs now asks first (the owner's decision)
    const val SAVE_DELETES_TITLE = "Delete saved logs?"
    const val SAVE_DELETES_YES = "DELETE"
    const val SAVE_DELETES_NO = "CANCEL"
    fun saveDeletes(bytes: Long): String =
        if (bytes < 1024L * 1024) "Saving these settings deletes under 1 MB of saved logs now."
        else "Saving these settings deletes about ${size(bytes)} of saved logs now."
}

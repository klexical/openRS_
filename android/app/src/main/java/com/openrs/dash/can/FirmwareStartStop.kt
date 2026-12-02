package com.openrs.dash.can

/**
 * #642: the start-stop command (`AT+FRS=startStop` / POST `{"startStop":…}`) and the saved choice the adapter applies at
 * every drive start ship as USB v1.63 / PRO v1.4. Older firmware over Wi-Fi ignores the unknown key and answers OK, so the
 * app could claim a choice was kept when nothing was saved: the start-stop row works only with this firmware or newer.
 */
object FirmwareStartStop {
    /** Shown under the START-STOP row when the adapter's firmware is older or unknown. */
    const val NEEDS_FIRMWARE = "Needs adapter firmware USB v1.63 / PRO v1.4 or newer"

    private val VERSION = Regex("""\b(USB|PRO) v(\d+\.\d+)""")
    private val FIRST = mapOf("USB" to "1.63".toBigDecimal(), "PRO" to "1.4".toBigDecimal())

    /**
     * Whether firmware with this `OPENRS:` label (e.g. "openRS_ USB v1.63-rc.1") has the start-stop command. The
     * version's first two numbers compare as a decimal, as in [FirmwareStartupRestore]; a label this can't read
     * (none yet, demo) is never treated as having it.
     */
    fun supported(label: String): Boolean {
        val m = VERSION.find(label) ?: return false
        return m.groupValues[2].toBigDecimal() >= FIRST.getValue(m.groupValues[1])
    }
}

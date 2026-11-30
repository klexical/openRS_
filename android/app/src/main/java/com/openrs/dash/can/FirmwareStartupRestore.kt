package com.openrs.dash.can

/**
 * #628: openRS_ adapter firmware released up to USB v1.61 / PRO v1.2 restored the last drive mode the app set (Drift
 * included) and the last ESC mode (Off included) every time the adapter started with the car's bus up. The fix ships as
 * USB v1.62 / PRO v1.3 (owner's choice of version). The app warns when the adapter reports anything older.
 */
object FirmwareStartupRestore {
    /** The owner's wording (#628). */
    const val WARNING =
        "This adapter's firmware may change the drive mode and ESC by itself when it starts. Update the adapter firmware."

    private val VERSION = Regex("""\b(USB|PRO) v(\d+\.\d+)""")
    private val FIXED = mapOf("USB" to "1.62".toBigDecimal(), "PRO" to "1.3".toBigDecimal())

    /**
     * Whether firmware with this `OPENRS:` label (as published, e.g. "openRS_ USB v1.61-rc.1") may restore modes at
     * start-up. The version's first two numbers compare as a decimal, as the firmware has numbered them (1.6 → 1.61 →
     * 1.62); a label this can't read is never treated as fixed.
     */
    fun mayRestoreModes(label: String): Boolean {
        val m = VERSION.find(label) ?: return true
        val fixed = FIXED.getValue(m.groupValues[1])
        return m.groupValues[2].toBigDecimal() < fixed
    }
}

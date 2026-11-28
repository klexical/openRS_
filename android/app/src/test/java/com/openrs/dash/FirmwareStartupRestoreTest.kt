package com.openrs.dash

import com.openrs.dash.can.FirmwareStartupRestore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #628: which openRS_ firmware labels get the "may change the drive mode and ESC by itself" warning. */
class FirmwareStartupRestoreTest {
    private fun may(label: String) = FirmwareStartupRestore.mayRestoreModes(label)

    @Test fun `released and older firmware may restore modes`() {
        assertTrue(may("openRS_ USB v1.61"))
        assertTrue(may("openRS_ USB v1.61-rc.1"))
        assertTrue(may("openRS_ USB v1.5"))
        assertTrue(may("openRS_ PRO v1.2"))
        assertTrue(may("openRS_ PRO v1.2-rc.1"))
        assertTrue(may("openRS_ PRO v1.0"))
    }

    @Test fun `firmware with the fix does not`() {
        assertFalse(may("openRS_ USB v1.62-rc.1"))
        assertFalse(may("openRS_ USB v1.62"))
        assertFalse(may("openRS_ USB v1.7"))
        assertFalse(may("openRS_ PRO v1.3-rc.1"))
        assertFalse(may("openRS_ PRO v1.3"))
        assertFalse(may("openRS_ PRO v2.0.0"))
        assertFalse(may("openRS_ USB v2.0.0"))
    }

    @Test fun `a version that cannot be read is never treated as fixed`() {
        assertTrue(may("openRS_ "))
        assertTrue(may("openRS_ v1.62"))
        assertTrue(may("openRS_ XYZ v9.9"))
    }

    @Test fun `the warning text is the owner's wording`() {
        assertTrue(FirmwareStartupRestore.WARNING ==
            "This adapter's firmware may change the drive mode and ESC by itself when it starts. Update the adapter firmware.")
    }
}

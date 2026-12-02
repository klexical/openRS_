package com.openrs.dash

import com.openrs.dash.can.FirmwareStartStop
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #642: the start-stop command ships as USB v1.63 / PRO v1.4; anything older or unreadable has no start-stop row. */
class FirmwareStartStopTest {
    @Test fun `USB v1_63 and newer have it`() {
        assertTrue(FirmwareStartStop.supported("openRS_ USB v1.63-rc.1"))
        assertTrue(FirmwareStartStop.supported("openRS_ USB v1.7"))
    }

    @Test fun `PRO v1_4 and newer have it`() {
        assertTrue(FirmwareStartStop.supported("openRS_ PRO v1.4-rc.1"))
        assertTrue(FirmwareStartStop.supported("openRS_ PRO v1.5"))
    }

    @Test fun `older firmware does not`() {
        assertFalse("built, never flashed", FirmwareStartStop.supported("openRS_ USB v1.62-rc.1"))
        assertFalse(FirmwareStartStop.supported("openRS_ PRO v1.3"))
        assertFalse(FirmwareStartStop.supported("openRS_ USB v1.61"))
    }

    @Test fun `no label or an unreadable one does not`() {
        assertFalse(FirmwareStartStop.supported(""))
        assertFalse(FirmwareStartStop.supported("DEMO (simulated)"))
    }
}

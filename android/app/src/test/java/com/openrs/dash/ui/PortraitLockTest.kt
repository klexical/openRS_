package com.openrs.dash.ui

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The app is locked to portrait (the owner's choice, UI review item 9): no screen has a landscape layout, and a rotation
 * closed Settings without saving. Android 16 ignores the lock on screens 600 dp and wider only for apps that target
 * API 36; this app targets 35, so it holds there until the target moves.
 */
@RunWith(RobolectricTestRunner::class)
class PortraitLockTest {
    @Test fun `the dashboard activity is declared portrait`() {
        val ctx = RuntimeEnvironment.getApplication()
        val info = ctx.packageManager.getActivityInfo(
            ComponentName(ctx, MainActivity::class.java), PackageManager.GET_META_DATA)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, info.screenOrientation)
    }
}

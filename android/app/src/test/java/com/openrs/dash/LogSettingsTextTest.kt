package com.openrs.dash

import com.openrs.dash.ui.AppSettings
import com.openrs.dash.ui.LogSettingsText
import com.openrs.dash.ui.UserPrefs
import org.junit.Assert.assertEquals
import org.junit.Test

/** Settings → "Data & logs" (#767): the options and their words as the owner gave them, and how a size reads. */
class LogSettingsTextTest {
    @Test fun `the options and the defaults are the owner's`() {
        assertEquals(listOf("3 days", "7 days", "30 days", "90 days", "Until storage is full"),
            AppSettings.LOG_KEEP_DAYS_OPTIONS.map(LogSettingsText::keepLabel))
        assertEquals(listOf("500 MB", "1 GB", "2 GB", "5 GB"), AppSettings.LOG_STORAGE_LIMIT_MB_OPTIONS.map(LogSettingsText::limitLabel))
        assertEquals("30 days", LogSettingsText.keepLabel(UserPrefs().logKeepDays))
        assertEquals("1 GB", LogSettingsText.limitLabel(UserPrefs().logStorageLimitMb))
        assertEquals("Keep logs for", LogSettingsText.KEEP)
        assertEquals("Storage limit", LogSettingsText.LIMIT)
        assertEquals("Clear saved logs", LogSettingsText.CLEAR)
    }

    @Test fun `a label reads back as its value`() {
        for (d in AppSettings.LOG_KEEP_DAYS_OPTIONS) assertEquals(d, LogSettingsText.keepDays(LogSettingsText.keepLabel(d)))
        for (mb in AppSettings.LOG_STORAGE_LIMIT_MB_OPTIONS) assertEquals(mb, LogSettingsText.limitMb(LogSettingsText.limitLabel(mb)))
    }

    @Test fun `using X of Y - whole MB below 1 GB, one decimal of GB from there`() {
        val mb = 1024L * 1024
        assertEquals("Using 0 MB of 1 GB · 0%", LogSettingsText.using(0, 1024))
        assertEquals("Using under 1 MB of 500 MB · under 1%", LogSettingsText.using(4_096, 500))
        assertEquals("Using 312 MB of 1 GB · 30%", LogSettingsText.using(312 * mb + 5, 1024))
        assertEquals("Using 1.5 GB of 2 GB · 75%", LogSettingsText.using(1536 * mb, 2048))
        assertEquals("Using 6.0 GB of 5 GB · 120%", LogSettingsText.using(6 * 1024 * mb, 5120))
    }

    @Test fun `the per cent is rounded down, and the bar is full from the limit up`() {
        val mb = 1024L * 1024
        assertEquals("a figure not reached is not shown", "99%", LogSettingsText.percent(1024 * mb - 1, 1024))
        assertEquals("100%", LogSettingsText.percent(1024 * mb, 1024))
        assertEquals(0.5f, LogSettingsText.fraction(512 * mb, 1024), 1e-6f)
        assertEquals(1f, LogSettingsText.fraction(3000 * mb, 1024), 0f)
        assertEquals(0f, LogSettingsText.fraction(0, 1024), 0f)
        assertEquals(false, LogSettingsText.overLimit(1024 * mb, 1024)); assertEquals(true, LogSettingsText.overLimit(1024 * mb + 1, 1024))
    }

    @Test fun `the question before a save that deletes names the size`() {
        val mb = 1024L * 1024
        assertEquals("Saving these settings deletes about 300 MB of saved logs now.", LogSettingsText.saveDeletes(300 * mb))
        assertEquals("Saving these settings deletes about 1.5 GB of saved logs now.", LogSettingsText.saveDeletes(1536 * mb))
        assertEquals("Saving these settings deletes under 1 MB of saved logs now.", LogSettingsText.saveDeletes(4_096))
    }
}

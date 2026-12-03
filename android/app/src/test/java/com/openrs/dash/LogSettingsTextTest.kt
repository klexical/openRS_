package com.openrs.dash

import com.openrs.dash.ui.AppSettings
import com.openrs.dash.ui.Level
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

    @Test fun `X of Y - whole MB below 1 GB, one decimal of GB from there`() {
        val mb = 1024L * 1024
        assertEquals("0 MB of 1 GB", LogSettingsText.usedOf(0, 1024))
        assertEquals("under 1 MB of 500 MB", LogSettingsText.usedOf(4_096, 500))
        assertEquals("312 MB of 1 GB", LogSettingsText.usedOf(312 * mb + 5, 1024))
        assertEquals("1.5 GB of 2 GB", LogSettingsText.usedOf(1536 * mb, 2048))
        assertEquals("6.0 GB of 5 GB", LogSettingsText.usedOf(6 * 1024 * mb, 5120))
    }

    @Test fun `the per cent is rounded down, and the bar is full from the limit up`() {
        val mb = 1024L * 1024
        assertEquals("0%", LogSettingsText.percent(0, 1024))
        assertEquals("under 1%", LogSettingsText.percent(4_096, 500))
        assertEquals("30%", LogSettingsText.percent(312 * mb + 5, 1024))
        assertEquals("a figure not reached is not shown", "99%", LogSettingsText.percent(1024 * mb - 1, 1024))
        assertEquals("past the limit it goes on counting", "120%", LogSettingsText.percent(6 * 1024 * mb, 5120))
        assertEquals("100%", LogSettingsText.percent(1024 * mb, 1024))
        assertEquals(0.5f, LogSettingsText.fraction(512 * mb, 1024), 1e-6f)
        assertEquals(1f, LogSettingsText.fraction(3000 * mb, 1024), 0f)
        assertEquals(0f, LogSettingsText.fraction(0, 1024), 0f)
    }

    /** The owner's ask: the bar turns amber at a set level and the critical colour when almost at the limit. */
    @Test fun `the bar is amber from 75 per cent and critical from 90, also past the limit`() {
        val mb = 1024L * 1024
        fun at(pct: Long) = LogSettingsText.level(1000 * mb * pct / 100, 1000)
        assertEquals(Level.NORMAL, LogSettingsText.level(0, 1000)); assertEquals(Level.NORMAL, at(30))
        assertEquals(Level.NORMAL, LogSettingsText.level(750 * mb - 1, 1000))
        assertEquals(Level.WARN, at(75)); assertEquals(Level.WARN, LogSettingsText.level(900 * mb - 1, 1000))
        assertEquals(Level.CRIT, at(90)); assertEquals(Level.CRIT, at(100)); assertEquals(Level.CRIT, at(174))
    }

    @Test fun `the question before a save that deletes names the size`() {
        val mb = 1024L * 1024
        assertEquals("Saving these settings deletes about 300 MB of saved logs now.", LogSettingsText.saveDeletes(300 * mb))
        assertEquals("Saving these settings deletes about 1.5 GB of saved logs now.", LogSettingsText.saveDeletes(1536 * mb))
        assertEquals("Saving these settings deletes under 1 MB of saved logs now.", LogSettingsText.saveDeletes(4_096))
    }
}

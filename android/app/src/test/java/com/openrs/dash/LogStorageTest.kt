package com.openrs.dash

import com.openrs.dash.diagnostics.EventLog
import com.openrs.dash.diagnostics.LogStorage
import com.openrs.dash.diagnostics.LogStorage.Policy
import com.openrs.dash.diagnostics.RawLogStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/**
 * The saved logs as one budget (#767, Settings → "Data & logs"): what "Keep logs for" and "Storage limit" delete and
 * what they never do. Made-up files of a chosen size and age on a made-up clock; no log content.
 */
class LogStorageTest {
    private val dir: File = Files.createTempDirectory("logstorage").toFile()
    private val now = 2_000_000_000_000L
    private val day = LogStorage.DAY_MS
    private val kb = 1024L

    @After fun clean() { dir.deleteRecursively() }

    private fun sized(f: File, bytes: Long, ageMs: Long) = f.also {
        it.parentFile.mkdirs()
        RandomAccessFile(it, "rw").use { r -> r.setLength(bytes) }
        it.setLastModified(now - ageMs)
    }

    /** A raw log session's folder: its header and one segment of [bytes]. */
    private fun raw(n: Int, bytes: Long = 10 * kb, ageMs: Long = 0, exported: Boolean = false): File {
        val d = File(dir, "${RawLogStore.DIR}/s$n")
        sized(File(d, "head.txt"), 0, ageMs); sized(File(d, "000001_0.gz"), bytes, ageMs)
        if (exported) LogStorage.markExported(d, now - ageMs)
        return d
    }

    private fun event(n: Int, bytes: Long = 10 * kb, ageMs: Long = 0, exported: Boolean = false): File =
        sized(File(dir, "${EventLog.DIR}/session_$n.jsonl"), bytes, ageMs).also { if (exported) LogStorage.markExported(it, now - ageMs) }

    private fun zip(name: String, bytes: Long = 10 * kb, ageMs: Long = 2 * 60 * 60 * 1000) = sized(File(dir, name), bytes, ageMs)
    private fun crash(i: Int, ageMs: Long = 0) = sized(File(dir, "crash_telemetry_$i.json"), kb, ageMs)

    private fun left(): List<String> = (
        File(dir, RawLogStore.DIR).listFiles { f -> f.isDirectory }.orEmpty().map { "raw ${it.name}" } +
            File(dir, EventLog.DIR).listFiles { f -> f.name.endsWith(".jsonl") }.orEmpty().map { "event ${it.name.removeSuffix(".jsonl")}" } +
            dir.listFiles { f -> f.isFile }.orEmpty().map { it.name }
        ).sorted()

    private val roomy = 100 * LogStorage.MIB

    @Test fun `past keep-logs-for an old ZIP and an old exported session go, and a session never exported stays`() {
        raw(1, ageMs = 40 * day, exported = true); raw(2, ageMs = 40 * day); raw(3)
        event(1, ageMs = 40 * day, exported = true); event(2, ageMs = 40 * day); event(3)
        zip("openrs_diag_a.zip", ageMs = 40 * day); zip("openrs_export_b.zip", ageMs = 40 * day); zip("openrs_batch_c.zip", ageMs = 40 * day)
        zip("openrs_diag_d.zip", ageMs = 29 * day)
        val removed = LogStorage.enforce(dir, Policy(30 * day, roomy), now)
        assertEquals(listOf("event session_2", "event session_3", "openrs_diag_d.zip", "raw s2", "raw s3"), left())
        assertEquals(5, removed.items)
        assertEquals(50 * kb, removed.bytes)
    }

    @Test fun `the newest session of its kind is never deleted for its age - a phone clock set far ahead keeps the last drive`() {
        raw(1, ageMs = 400 * day, exported = true); raw(2, ageMs = 399 * day, exported = true)
        event(1, ageMs = 400 * day, exported = true); event(2, ageMs = 399 * day, exported = true)
        LogStorage.enforce(dir, Policy(3 * day, roomy), now)
        assertEquals(listOf("event session_2", "raw s2"), left())
    }

    @Test fun `until-storage-is-full deletes nothing for its age`() {
        raw(1, ageMs = 400 * day, exported = true); raw(2); event(1, ageMs = 400 * day, exported = true); event(2)
        zip("openrs_diag_a.zip", ageMs = 400 * day)
        assertEquals(null, Policy.of(keepDays = 0, limitMb = 1024).keepMs)
        assertEquals(0, LogStorage.enforce(dir, Policy.of(0, 1024), now).items)
        assertEquals(5, left().size)
    }

    @Test fun `a session written to after its export counts as never exported`() {
        val d = raw(1, ageMs = 40 * day, exported = true)
        sized(File(d, "000002_5.gz"), kb, ageMs = 39 * day)             // the session went on after the export
        raw(2)
        val f = event(1, ageMs = 40 * day, exported = true); f.setLastModified(now - 39 * day)
        event(2)
        LogStorage.enforce(dir, Policy(30 * day, roomy), now)
        assertEquals(listOf("event session_1", "event session_2", "raw s1", "raw s2"), left())
        assertFalse(LogStorage.items(dir).first { it.path == d }.exported)
    }

    @Test fun `past the storage limit the oldest go until the logs fit - exported ones and ZIPs before sessions never exported`() {
        raw(1, 300 * kb, ageMs = 5 * day)                       // never exported, the oldest
        raw(2, 300 * kb, ageMs = 4 * day, exported = true)
        zip("openrs_diag_a.zip", 300 * kb, ageMs = 3 * day)
        event(1, 300 * kb, ageMs = 2 * day, exported = true)
        raw(3, 300 * kb, ageMs = 1 * day)
        // 1,500 KiB against 1,000: two must go, and the exported session and the ZIP are older than the exported event log
        LogStorage.enforce(dir, Policy(null, 1000 * kb), now)
        assertEquals(listOf("event session_1", "raw s1", "raw s3"), left())
        // 900 KiB against 500: the last exported one, then the oldest never exported
        LogStorage.enforce(dir, Policy(null, 500 * kb), now)
        assertEquals(listOf("raw s3"), left())
    }

    @Test fun `a dry run names what a check would delete and deletes nothing - the check then deletes exactly that`() {
        raw(1, 300 * kb, ageMs = 5 * day)
        raw(2, 300 * kb, ageMs = 4 * day, exported = true)
        zip("openrs_diag_a.zip", 300 * kb, ageMs = 3 * day)
        raw(3, 300 * kb, ageMs = 1 * day)
        val before = left()
        val policy = Policy(2 * day, 500 * kb)
        val would = LogStorage.wouldRemove(dir, policy, now)
        assertEquals("nothing is deleted by asking", before, left())
        assertTrue(File(dir, "${RawLogStore.DIR}/s2/${LogStorage.EXPORTED_MARK}").exists())
        val did = LogStorage.enforce(dir, policy, now)
        assertEquals(did, would)
        assertEquals(3, would.items)                       // the ZIP and the exported session by age, then the oldest for the limit
        assertEquals(LogStorage.Removed(), LogStorage.wouldRemove(dir, policy, now))
    }

    @Test fun `a policy is tighter only with a shorter time or a smaller limit`() {
        val base = Policy(30 * day, 1000 * kb)
        assertTrue(Policy(7 * day, 1000 * kb).tighterThan(base))
        assertTrue(Policy(30 * day, 500 * kb).tighterThan(base))
        assertTrue("a time where there was none", base.tighterThan(Policy(null, 1000 * kb)))
        assertFalse(base.tighterThan(base))
        assertFalse(Policy(90 * day, 2000 * kb).tighterThan(base))
        assertFalse("no time limit is the loosest", Policy(null, 1000 * kb).tighterThan(base))
        assertTrue("longer time but a smaller limit", Policy(90 * day, 500 * kb).tighterThan(base))
    }

    @Test fun `the storage limit never deletes the running session, so a limit smaller than it is exceeded`() {
        val running = raw(2, 900 * kb); raw(1, 100 * kb, ageMs = day)
        val runningEvents = event(2, 50 * kb); event(1, 50 * kb, ageMs = day)
        val removed = LogStorage.enforce(dir, Policy(null, 10 * kb), now, LogStorage.Running(running, runningEvents))
        assertEquals(listOf("event session_2", "raw s2"), left())
        assertEquals(2, removed.items)
    }

    /**
     * The running session is asked for again before each deletion. Before: it was read once, ahead of the folder's
     * listing, so a session that started between the two was listed and was not "running".
     */
    @Test fun `a session that starts while a check is under way is not deleted by it`() {
        raw(1, 100 * kb, ageMs = 5 * day, exported = true)                              // the oldest: the first to go
        val started = raw(2, 900 * kb, ageMs = 4 * day, exported = true)
        val startedEvents = event(2, 50 * kb, ageMs = 4 * day, exported = true)
        raw(3, ageMs = day); event(3, ageMs = day)
        var asked = 0
        LogStorage.enforce(dir, Policy(null, 10 * kb), now) {
            if (asked++ == 0) LogStorage.Running() else LogStorage.Running(started, startedEvents)   // it starts after the first answer
        }
        assertEquals(listOf("event session_2", "raw s2"), left())
    }

    @Test fun `a ZIP younger than an hour is never deleted automatically - it may still be uploading`() {
        zip("openrs_diag_new.zip", 900 * kb, ageMs = 59 * 60 * 1000L)
        zip("openrs_diag_old.zip", 900 * kb, ageMs = 61 * 60 * 1000L)
        zip("openrs_diag_clock.zip", 900 * kb, ageMs = -5 * 60 * 1000L)      // written "in the future": the clock was set back
        LogStorage.enforce(dir, Policy(null, 10 * kb), now)
        assertEquals(listOf("openrs_diag_clock.zip", "openrs_diag_new.zip"), left())
    }

    @Test fun `crash files are deleted by neither rule, and only the newest twenty are kept`() {
        (1..25).forEach { crash(it, ageMs = (100 - it) * day) }
        LogStorage.enforce(dir, Policy(3 * day, 0), now)
        assertEquals((6..25).map { "crash_telemetry_$it.json" }.sorted(), left())
    }

    @Test fun `usage is what each kind takes, and the exported marks are not counted`() {
        raw(1, 100 * kb, exported = true); raw(2, 50 * kb); event(1, 30 * kb, exported = true)
        zip("openrs_diag_a.zip", 20 * kb); zip("openrs_batch_b.zip", 5 * kb); crash(1)
        sized(File(dir, "not_a_log.txt"), 999 * kb, 0)
        val u = LogStorage.usage(dir)
        assertEquals(LogStorage.Usage(rawLogs = 150 * kb, eventLogs = 30 * kb, zips = 25 * kb, crashFiles = kb), u)
        assertEquals(206 * kb, u.total)
    }

    @Test fun `an event log that goes takes its exported mark with it, and a mark left alone is removed`() {
        event(1, 900 * kb, ageMs = day, exported = true); event(2)
        File(dir, "${EventLog.DIR}/session_77.exported").writeText("")     // its log was deleted by the event log's own count
        LogStorage.enforce(dir, Policy(null, 100 * kb), now)
        assertEquals(listOf("session_2.jsonl"), File(dir, EventLog.DIR).list()!!.sorted())
    }

    @Test fun `clearing deletes every saved log but the running session's, a young ZIP too, and keeps the session counters`() {
        val running = raw(2); raw(1, exported = true)
        val runningEvents = event(2); event(1)
        zip("openrs_diag_new.zip", ageMs = 1000); zip("openrs_export_a.zip"); zip("openrs_batch_b.zip"); crash(1)
        sized(File(dir, "crash_telemetry_9.json.part"), kb, 0)
        File(dir, "${RawLogStore.DIR}/next").writeText("3"); File(dir, "${EventLog.DIR}/next").writeText("3")
        val removed = LogStorage.clear(dir, LogStorage.Running(running, runningEvents))
        assertEquals(listOf("event session_2", "raw s2"), left())
        assertEquals(6, removed.items)
        assertTrue(File(dir, "${RawLogStore.DIR}/next").exists() && File(dir, "${EventLog.DIR}/next").exists())
        assertEquals(0, LogStorage.clear(dir).items - 2)        // with no session running the last two go as well
        assertEquals(emptyList<String>(), left())
    }
}

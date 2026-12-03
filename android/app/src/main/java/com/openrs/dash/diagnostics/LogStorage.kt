package com.openrs.dash.diagnostics

import java.io.File

/**
 * The saved logs on the phone as one budget (#767, Settings → "Data & logs"): what they are, how much they take, and
 * which of them leave when the user's two limits say so.
 *
 * "Logs" are four kinds of file under `filesDir/diagnostics/`: the raw logs ([RawLogStore], one folder per session),
 * the event logs ([EventLog], one file per session), the saved export ZIPs and the crash files. Saved drives are not
 * logs: they live in the database and nothing here can reach them.
 *
 * The rules, the owner's decisions:
 *  - **Keep logs for** ([Policy.keepMs]): an older ZIP goes, and an older session's log goes once it has been
 *    exported. A session that was never exported is not deleted for its age, and neither is the newest session of its
 *    kind (a phone clock set far ahead must not delete the last drive).
 *  - **Storage limit** ([Policy.limitBytes]): past it the oldest go until the logs fit, exported ones and ZIPs before
 *    sessions never exported. Recording never stops for it: the running session is never deleted, so a limit smaller
 *    than what the running session takes is simply exceeded until that session ends.
 *  - A ZIP younger than [ZIP_GRACE_MS] is never deleted automatically: it may still be uploading from the share sheet.
 *  - Crash files are small and are what a diagnosis needs most, so neither rule deletes them; the newest
 *    [MAX_CRASH_FILES] are kept.
 *
 * Everything here is plain file work with the clock passed in; [SavedLogs] is the part that knows the app.
 */
internal object LogStorage {
    const val DAY_MS = 24L * 60 * 60 * 1000
    const val MIB = 1024L * 1024
    const val ZIP_GRACE_MS = 60L * 60 * 1000
    const val MAX_CRASH_FILES = 20
    /** In a raw log session's folder, or beside an event log as `session_<n>.exported`: its time is the session's last write that an export read. */
    const val EXPORTED_MARK = "exported"
    private val ZIP_NAME = Regex("""openrs_(diag|export|batch)_.*\.zip""")

    /** The user's two limits. [keepMs] null = "Until storage is full". */
    data class Policy(val keepMs: Long?, val limitBytes: Long) {
        /** This policy can delete something [other] keeps: a shorter time, or a smaller limit. */
        fun tighterThan(other: Policy): Boolean =
            (keepMs != null && (other.keepMs == null || keepMs < other.keepMs)) || limitBytes < other.limitBytes

        companion object {
            fun of(keepDays: Int, limitMb: Int) = Policy(if (keepDays <= 0) null else keepDays * DAY_MS, limitMb * MIB)
        }
    }

    enum class Kind { RAW_LOG, EVENT_LOG, ZIP, CRASH }

    /**
     * One thing that is deleted whole: a raw log session's folder, an event log file, a ZIP or a crash file.
     * [newestMs] is its last write; [exported] says a session's log went into an export that read it up to that write (a ZIP
     * is an export, so it is always true there; a crash file's is not tracked).
     */
    class Item(val kind: Kind, val path: File, val bytes: Long, val newestMs: Long, val exported: Boolean)

    data class Usage(val rawLogs: Long = 0, val eventLogs: Long = 0, val zips: Long = 0, val crashFiles: Long = 0) {
        val total: Long get() = rawLogs + eventLogs + zips + crashFiles
    }

    /** What is being written now and must stay: the running session's raw log folder and event log file. */
    data class Running(val rawLogDir: File? = null, val eventLogFile: File? = null) {
        fun holds(item: Item) = item.path == rawLogDir || item.path == eventLogFile
    }

    data class Removed(val items: Int = 0, val bytes: Long = 0) {
        operator fun plus(o: Removed) = Removed(items + o.items, bytes + o.bytes)
    }

    private fun marker(item: File): File =
        if (item.isDirectory) File(item, EXPORTED_MARK) else File(item.parentFile, item.nameWithoutExtension + ".$EXPORTED_MARK")

    /** A session's last write: the newest file of a raw log session's folder (its mark aside), or an event log file's own time. */
    fun lastWriteMs(session: File): Long =
        if (session.isDirectory) session.listFiles { f -> f.name != EXPORTED_MARK }.orEmpty().maxOfOrNull { it.lastModified() } ?: session.lastModified()
        else session.lastModified()

    /**
     * Says [session] (a raw log session's folder or an event log file) has gone into an export that read it up to
     * [lastWriteMs], its [lastWriteMs] taken before the copy. The mark carries that time, so it is compared with the
     * session's own file times only, never with the clock.
     */
    fun markExported(session: File, lastWriteMs: Long) {
        try { marker(session).apply { writeText(""); setLastModified(lastWriteMs) } } catch (_: Exception) { }
    }

    private fun exportedSince(session: File, lastWriteMs: Long): Boolean = marker(session).let { it.exists() && it.lastModified() >= lastWriteMs }

    /** Every saved log under [dir] (`filesDir/diagnostics`), in no order. */
    fun items(dir: File): List<Item> {
        val out = ArrayList<Item>()
        for (s in RawLogStore.sessions(File(dir, RawLogStore.DIR))) {
            val files = s.dir.listFiles { f -> f.name != EXPORTED_MARK }.orEmpty()
            val newest = lastWriteMs(s.dir)
            out += Item(Kind.RAW_LOG, s.dir, files.sumOf { it.length() }, newest, exportedSince(s.dir, newest))
        }
        for (f in EventLog.savedFiles(dir)) out += Item(Kind.EVENT_LOG, f, f.length(), f.lastModified(), exportedSince(f, f.lastModified()))
        for (f in dir.listFiles { f -> f.isFile }.orEmpty()) when {
            ZIP_NAME.matches(f.name) -> out += Item(Kind.ZIP, f, f.length(), f.lastModified(), exported = true)
            f.name.startsWith("crash_telemetry_") && f.name.endsWith(".json") -> out += Item(Kind.CRASH, f, f.length(), f.lastModified(), exported = false)
        }
        return out
    }

    fun usage(dir: File): Usage = items(dir).let { all ->
        fun of(k: Kind) = all.filter { it.kind == k }.sumOf { it.bytes }
        Usage(of(Kind.RAW_LOG), of(Kind.EVENT_LOG), of(Kind.ZIP), of(Kind.CRASH))
    }

    private fun delete(item: Item): Removed {
        if (item.path.isDirectory) item.path.deleteRecursively() else { item.path.delete(); if (item.kind == Kind.EVENT_LOG) marker(item.path).delete() }
        return Removed(1, item.bytes)
    }

    /** Applies [policy] at [nowMs]: the age rule, the crash file count, then the storage limit. Returns what was deleted. */
    fun enforce(dir: File, policy: Policy, nowMs: Long, running: Running = Running()): Removed = enforce(dir, policy, nowMs) { running }

    /**
     * The same with the running session asked for again before each deletion: a session that starts while a check is
     * under way is in the folder's listing but was not the running one when the check began.
     */
    fun enforce(dir: File, policy: Policy, nowMs: Long, running: () -> Running): Removed = apply(dir, policy, nowMs, running, dryRun = false)

    /**
     * What [enforce] would delete with [policy] at [nowMs], deleting nothing: the same rules on one reading of the
     * folder. For the question SAVE asks before a tighter setting deletes logs.
     */
    fun wouldRemove(dir: File, policy: Policy, nowMs: Long, running: Running = Running()): Removed =
        apply(dir, policy, nowMs, { running }, dryRun = true)

    private fun apply(dir: File, policy: Policy, nowMs: Long, running: () -> Running, dryRun: Boolean): Removed {
        var removed = Removed()
        val all = items(dir).toMutableList()
        fun drop(item: Item) { removed += if (dryRun) Removed(1, item.bytes) else delete(item); all.remove(item) }
        val newestOfKind = listOf(Kind.RAW_LOG, Kind.EVENT_LOG).mapNotNull { k -> all.filter { it.kind == k }.maxByOrNull { it.newestMs }?.path }

        if (policy.keepMs != null) {
            for (item in all.toList()) {
                if (nowMs - item.newestMs <= policy.keepMs || running().holds(item)) continue
                val byAge = when (item.kind) {
                    Kind.ZIP -> true
                    Kind.RAW_LOG, Kind.EVENT_LOG -> item.exported && item.path !in newestOfKind
                    Kind.CRASH -> false
                }
                if (byAge) drop(item)
            }
        }

        all.filter { it.kind == Kind.CRASH }.sortedByDescending { it.newestMs }.drop(MAX_CRASH_FILES).forEach { drop(it) }

        // Past the limit: exported logs and ZIPs before logs never exported, the oldest first within each
        val candidates = all.filter { item ->
            item.kind != Kind.CRASH &&
                !(item.kind == Kind.ZIP && nowMs - item.newestMs < ZIP_GRACE_MS)        // a clock set back makes it "younger": kept
        }.sortedWith(compareBy<Item>({ !it.exported }, { it.newestMs })).toMutableList()
        while (all.sumOf { it.bytes } > policy.limitBytes && candidates.isNotEmpty()) {
            val oldest = candidates.removeAt(0)
            if (!running().holds(oldest)) drop(oldest)
        }

        if (dryRun) return removed
        // An event log deleted by its own count rule leaves its marker behind
        File(dir, EventLog.DIR).listFiles { f -> f.name.endsWith(".$EXPORTED_MARK") }.orEmpty()
            .filter { m -> !File(m.parentFile, m.nameWithoutExtension + ".jsonl").exists() }.forEach { it.delete() }
        return removed
    }

    /**
     * "Clear saved logs": every saved log but the running session's, young ZIPs included (the user asked), and the
     * crash handler's leftover `.part` files. The session counters stay, so numbers are not reused.
     */
    fun clear(dir: File, running: Running = Running()): Removed {
        var removed = Removed()
        for (item in items(dir)) if (!running.holds(item)) removed += delete(item)
        dir.listFiles { f -> f.name.startsWith("crash_telemetry_") && f.name.endsWith(".json.part") }.orEmpty().forEach { it.delete() }
        return removed
    }
}

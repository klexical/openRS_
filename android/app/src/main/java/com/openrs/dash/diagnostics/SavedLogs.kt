package com.openrs.dash.diagnostics

import android.content.Context
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.ui.AppSettings
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The app's side of [LogStorage] (#767): applies the user's "Keep logs for" and "Storage limit" (Settings → "Data &
 * logs") to the saved logs, on one background thread, whenever something may have changed what they take: the app
 * starting, the raw log growing, an export written, the settings saved.
 *
 * It never touches a saved drive: [LogStorage] only knows the log files, and [clear] deletes from the database only
 * the connection history and the fault-code scan history.
 */
internal object SavedLogs {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "saved-logs").apply { isDaemon = true } }
    private val pending = AtomicBoolean(false)
    @Volatile private var dir: File? = null
    @Volatile private var appCtx: Context? = null

    internal fun diagnosticsDir(ctx: Context) = File(ctx.filesDir, "diagnostics")

    /** Once, from the application: where the logs are, and the first check. */
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        dir = diagnosticsDir(ctx)
        DiagnosticLogger.onRawLogGrew = ::request
        request()
    }

    internal fun running() = LogStorage.Running(DiagnosticLogger.rawLogRunningDir, EventLog.runningFile)

    /**
     * The user's two limits, read from the saved settings themselves. The application starts this before any screen
     * or service has loaded the settings store, and until then the store holds the defaults: a check made on those
     * would delete what "Until storage is full" or a larger limit keeps. This thread never loads or writes the store:
     * loading it from here replaced what the app held with what this object's context had saved (a choice just stored
     * by SAVE read as the old one, `SavedLogsExportTest`). SAVE writes the saved settings before it asks for a check.
     */
    internal fun policy(ctx: Context) =
        LogStorage.Policy.of(AppSettings.getLogKeepDays(ctx), AppSettings.getLogStorageLimitMb(ctx))

    /** Tests: waits until every check asked for so far has run. */
    internal fun awaitIdle() { worker.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) }

    /** Tests: back to "not started". */
    internal fun resetForTest() { awaitIdle(); dir = null; appCtx = null; DiagnosticLogger.onRawLogGrew = {} }

    /**
     * Asks for the limits to be applied soon. Safe from any thread and never blocks (the raw log calls it from the
     * frame path); requests made while one is waiting are one check.
     */
    fun request() {
        val d = dir ?: return
        val ctx = appCtx ?: return
        if (!pending.compareAndSet(false, true)) return
        worker.execute {
            pending.set(false)
            try {
                val removed = LogStorage.enforce(d, policy(ctx), System.currentTimeMillis(), ::running)
                if (removed.items > 0) DiagnosticLogger.event("STORAGE", "${removed.items} saved log(s) deleted by the storage settings, ${removed.bytes / LogStorage.MIB} MB")
            } catch (e: Exception) {
                DiagnosticLogger.event("STORAGE", "storage check failed: ${LogText.sanitizeReason(e)}")
            }
        }
    }

    /**
     * What saving [keepDays] and [limitMb] would delete now that the saved settings keep, in bytes; 0 when nothing more
     * goes. SAVE asks before it stores a setting that deletes logs (the owner's decision). Reads the folder: call it
     * off the main thread.
     */
    fun deletedBySaving(ctx: Context, keepDays: Int, limitMb: Int): Long {
        val dir = diagnosticsDir(ctx)
        val now = System.currentTimeMillis()
        val staged = LogStorage.wouldRemove(dir, LogStorage.Policy.of(keepDays, limitMb), now, running())
        val saved = LogStorage.wouldRemove(dir, policy(ctx), now, running())
        return if (staged.bytes > saved.bytes) staged.bytes else 0L
    }

    /** What the saved logs take now. Reads the folder: call it off the main thread. */
    fun usage(ctx: Context): LogStorage.Usage = LogStorage.usage(diagnosticsDir(ctx))

    /**
     * "Clear saved logs": every saved log file but the running session's, the connection history but the newest
     * connection's row while it is open, and the fault-code scan history. Saved drives stay. Call it off the main thread.
     */
    fun clear(ctx: Context): LogStorage.Removed {
        val removed = LogStorage.clear(diagnosticsDir(ctx), running())
        val dao = DriveDatabase.getInstance(ctx).driveDao()
        dao.deleteEndedSessionSnapshots(); dao.deleteEndedSessions(); dao.deleteAllDtcScans()
        DiagnosticLogger.event("STORAGE", "saved logs cleared: ${removed.items} file(s) or session(s), ${removed.bytes / LogStorage.MIB} MB")
        return removed
    }
}

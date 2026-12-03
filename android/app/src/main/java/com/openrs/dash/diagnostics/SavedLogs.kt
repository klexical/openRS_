package com.openrs.dash.diagnostics

import android.content.Context
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.ui.UserPrefsStore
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

    internal fun diagnosticsDir(ctx: Context) = File(ctx.filesDir, "diagnostics")

    /** Once, from the application: where the logs are, and the first check. */
    fun init(ctx: Context) {
        dir = diagnosticsDir(ctx.applicationContext)
        DiagnosticLogger.onRawLogGrew = ::request
        request()
    }

    internal fun running() = LogStorage.Running(DiagnosticLogger.rawLogRunningDir, EventLog.runningFile)

    internal fun policy(): LogStorage.Policy = UserPrefsStore.prefs.value.let { LogStorage.Policy.of(it.logKeepDays, it.logStorageLimitMb) }

    /**
     * Asks for the limits to be applied soon. Safe from any thread and never blocks (the raw log calls it from the
     * frame path); requests made while one is waiting are one check.
     */
    fun request() {
        val d = dir ?: return
        if (!pending.compareAndSet(false, true)) return
        worker.execute {
            pending.set(false)
            try {
                val removed = LogStorage.enforce(d, policy(), System.currentTimeMillis(), running())
                if (removed.items > 0) DiagnosticLogger.event("STORAGE", "${removed.items} saved log(s) deleted by the storage settings, ${removed.bytes / LogStorage.MIB} MB")
            } catch (e: Exception) {
                DiagnosticLogger.event("STORAGE", "storage check failed: ${LogText.sanitizeReason(e)}")
            }
        }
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

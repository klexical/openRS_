package com.openrs.dash.diagnostics

/**
 * How much of this session's raw log an export holds (#767, the owner's choice): all of it, or the part that ends
 * with its last line and begins [ms] before it. [key] is the manifest's word for it.
 */
internal enum class RawLogWindow(val key: String, val ms: Long?) {
    WHOLE("whole", null),
    LAST_HOUR("lastHour", 60 * 60_000L),
    LAST_15_MIN("last15min", 15 * 60_000L),
}

/**
 * What the user chose for one export: the [window] of this session's raw log, and the earlier sessions (by number)
 * whose raw logs go with it, each whole. The default is what an export held before there was a choice: this session's
 * whole log and no earlier one.
 */
internal data class RawLogChoice(val window: RawLogWindow = RawLogWindow.WHOLE, val earlier: Set<Int> = emptySet())

/**
 * What an export can hold of the raw logs on the phone, with what each part takes, for the choice the user is shown
 * and for the free-space check before the ZIP is written. Sizes are the logs' compressed bytes on the phone; a ZIP
 * compresses the same text again, so they are about what each part adds to it.
 *
 * A window is offered only when it holds less than the whole log: a session shorter than 15 minutes has one option.
 * A window is whole segments ([RawLogStore.Session.since]), so it can begin up to one segment's length earlier than
 * its name says, never later.
 */
internal class RawLogOffer(
    val windows: List<WindowOption>,
    /** The earlier sessions kept on the phone, newest first. */
    val earlier: List<EarlierSession>,
    /** What the ZIP holds beside raw logs, as an upper estimate: the event logs' size on the phone plus [FIXED_BYTES]. */
    val otherBytes: Long,
    val freeBytes: Long,
) {
    /** [fromMs]: the session-clock time the part begins at; [spanMs]: from there to the log's last line. */
    class WindowOption(val window: RawLogWindow, val bytes: Long, val fromMs: Long, val spanMs: Long)

    /** [startedAtMs]: the phone-clock time its header gives, null when unreadable; [lengthMs]: its start to its last write. */
    class EarlierSession(val number: Int, val startedAtMs: Long?, val lengthMs: Long, val bytes: Long)

    /** There is something to choose: more than one window of this session's log, or an earlier session to add. */
    val needsChoice: Boolean get() = windows.size > 1 || earlier.isNotEmpty()

    /** What [choice] takes of the raw logs. A window not offered counts as the whole log, as the export writes it. */
    fun rawBytes(choice: RawLogChoice): Long =
        ((windows.firstOrNull { it.window == choice.window } ?: windows.firstOrNull())?.bytes ?: 0L) +
            earlier.filter { it.number in choice.earlier }.sumOf { it.bytes }

    /** Free storage the export of [choice] needs before it starts. */
    fun needBytes(choice: RawLogChoice): Long = needBytes(rawBytes(choice), otherBytes)

    fun fits(choice: RawLogChoice): Boolean = needBytes(choice) <= freeBytes

    companion object {
        /** The summary, the detail JSON, crash files, a drive and the manifest: small beside any raw log. */
        const val FIXED_BYTES = 8L * 1024 * 1024

        /** The text is compressed again by the ZIP, at a slightly different ratio: a tenth on top of the bytes on the phone. */
        fun needBytes(rawBytes: Long, otherBytes: Long): Long = rawBytes + rawBytes / 10 + otherBytes

        /** Where [window] of a log whose last line is at [endMs] begins; null = at the log's start. */
        fun fromMs(window: RawLogWindow, endMs: Long): Long? = window.ms?.let { (endMs - it).coerceAtLeast(0L) }

        /**
         * [current]: this session's log, null when it has none on the phone; [endMs]: the session-clock time of its
         * last line; [earlier]: every other kept session; [eventLogBytes]: the event logs an export always holds.
         */
        fun of(current: RawLogStore.Session?, endMs: Long, earlier: List<RawLogStore.Session>, eventLogBytes: Long, freeBytes: Long): RawLogOffer {
            val windows = ArrayList<WindowOption>()
            if (current != null && current.segments.isNotEmpty()) {
                val first = current.segments.first().startMs
                windows += WindowOption(RawLogWindow.WHOLE, current.bytes, first, (endMs - first).coerceAtLeast(0L))
                var smallest = current.segments.size           // an option is offered only when it holds fewer segments
                for (w in listOf(RawLogWindow.LAST_HOUR, RawLogWindow.LAST_15_MIN)) {
                    val segs = current.since(fromMs(w, endMs) ?: continue)
                    if (segs.size >= smallest) continue
                    smallest = segs.size
                    val from = segs.first().startMs
                    windows += WindowOption(w, segs.sumOf { it.bytes }, from, (endMs - from).coerceAtLeast(0L))
                }
            }
            val others = earlier.filter { it.segments.isNotEmpty() && it.dir != current?.dir }.sortedByDescending { it.number }.map { s ->
                val start = s.startedAtMs
                EarlierSession(s.number, start, if (start == null) 0L else (s.lastWriteMs - start).coerceAtLeast(0L), s.bytes)
            }
            return RawLogOffer(windows, others, eventLogBytes + FIXED_BYTES, freeBytes)
        }
    }
}

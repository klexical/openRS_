package com.openrs.dash.diagnostics

/**
 * "Press what you want found" (#708): while it is on, the watch notes which bytes of which CAN IDs change, so a button
 * pressed in the car shows up as the signal that moved, with nothing marked by hand. Passive: it reads the frames the
 * app already receives and sends nothing.
 *
 * For its first [baselineMs] nobody touches the car: every bit that changes by itself in that time (counters,
 * checksums, readings that drift) is left out afterwards. After it, a change in any other bit of an ID is counted per
 * byte, with when it last happened. It keeps positions and counts only, never a frame's bytes, so nothing it records
 * can hold an identifier a frame carries. At most [MAX_IDS] IDs are followed; one more is counted in [Snapshot.idsNotFollowed].
 */
class PressWatch(private val baselineMs: Long = BASELINE_MS) {

    enum class Phase { OFF, BASELINE, WATCHING }

    /** One byte of one ID that changed: [bits] is every bit of it seen changing, [count] the frames that changed it. */
    data class Change(val canId: Int, val byte: Int, val bits: Int, val count: Int, val lastAtMs: Long) {
        /** "0x2D8 byte 0 bit 7" for one bit, "0x080 byte 1" for a value spread over several. */
        val label: String get() {
            val one = bits.takeIf { Integer.bitCount(it) == 1 }?.let { " bit ${Integer.numberOfTrailingZeros(it)}" } ?: ""
            return "0x%03X byte %d%s".format(java.util.Locale.ROOT, canId, byte, one)
        }
    }

    data class Snapshot(val phase: Phase = Phase.OFF, val baselineLeftMs: Long = 0L, val changes: List<Change> = emptyList(),
                        val idsNotFollowed: Int = 0)

    private class Id(var last: Long, var length: Int) {
        var quiet = 0L.inv()                    // bits that stood still during the baseline
        val count = IntArray(8); val bits = IntArray(8); val lastAt = LongArray(8)
    }

    private val lock = Any()
    private val ids = HashMap<Int, Id>()
    private var notFollowed = 0
    private var startedAtMs = 0L
    @Volatile private var on = false

    val active: Boolean get() = on

    fun start(nowMs: Long) = synchronized(lock) { ids.clear(); notFollowed = 0; startedAtMs = nowMs; on = true }

    /** Ends the watch and returns what it saw; the list is also written to the session log, positions and counts only. */
    fun stop(nowMs: Long): Snapshot = synchronized(lock) {
        val seen = snapshotLocked(nowMs, MAX_LOGGED)
        if (on) {
            on = false
            DiagnosticLogger.event("PRESS", "watch ended: ${seen.changes.size} changed signals" +
                if (seen.idsNotFollowed > 0) ", ${seen.idsNotFollowed} IDs not followed" else "")
            seen.changes.forEach { DiagnosticLogger.event("PRESS", "${it.label} bits %02X changed ${it.count} times".format(java.util.Locale.ROOT, it.bits)) }
        }
        seen
    }

    /** Called for every received frame; costs one volatile read while the watch is off. */
    fun onFrame(canId: Int, data: ByteArray, nowMs: Long) {
        if (!on) return
        synchronized(lock) {
            if (!on) return
            val value = pack(data)
            val id = ids[canId] ?: run {
                if (ids.size >= MAX_IDS) { notFollowed++; return }
                Id(value, data.size).also { ids[canId] = it }
            }
            val changed = id.last xor value
            id.last = value
            if (changed == 0L) return
            if (nowMs - startedAtMs < baselineMs) { id.quiet = id.quiet and changed.inv(); return }
            val pressed = changed and id.quiet
            if (pressed == 0L) return
            for (b in 0 until minOf(id.length, 8)) {
                val byteBits = ((pressed ushr (8 * b)) and 0xFF).toInt()
                if (byteBits != 0) { id.count[b]++; id.bits[b] = id.bits[b] or byteBits; id.lastAt[b] = nowMs }
            }
        }
    }

    fun snapshot(nowMs: Long, limit: Int = MAX_SHOWN): Snapshot = synchronized(lock) { snapshotLocked(nowMs, limit) }

    private fun snapshotLocked(nowMs: Long, limit: Int): Snapshot {
        if (!on) return Snapshot()
        val left = (baselineMs - (nowMs - startedAtMs)).coerceAtLeast(0L)
        val changes = ids.flatMap { (canId, id) ->
            (0 until 8).filter { id.count[it] > 0 }.map { Change(canId, it, id.bits[it], id.count[it], id.lastAt[it]) }
        }.sortedWith(compareByDescending<Change> { it.lastAtMs }.thenBy { it.canId }.thenBy { it.byte }).take(limit)
        return Snapshot(if (left > 0) Phase.BASELINE else Phase.WATCHING, left, changes, notFollowed)
    }

    private fun pack(data: ByteArray): Long {
        var v = 0L
        for (i in 0 until minOf(data.size, 8)) v = v or ((data[i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    companion object {
        const val BASELINE_MS = 5_000L
        const val MAX_IDS = 256
        const val MAX_SHOWN = 8
        const val MAX_LOGGED = 40
        /** The process's one watch, fed by the connection's frame path. */
        val shared = PressWatch()
    }
}

package com.openrs.dash.data

import android.location.Location
import android.os.SystemClock

/**
 * The one rule for "where is the car now" (#320). Every reader goes through here: notes / MARK, the start/finish line,
 * the session knock position and event lines (placing), TRIP's live dot and its ALT / HDG readout (showing), the lap
 * timer's feed (a fix's age), and TRIP's one-shot idle fetch. None of them reads a fix's age or the drive's raw fix by
 * itself; the lap timer keeps its own [LapTimer.MAX_FIX_AGE_MS] check as a guard on what it is fed.
 *
 * A position belongs to one drive (#311): while a drive records, only that drive's own last fix, and only while it is
 * at most [MAX_FIX_AGE_MS] old, is where the car is. Before the drive's first fix, in a GPS gap and after STOP there is
 * none (#318, the owner's "hide").
 */
object CarPosition {
    /** A fix older than this is not where the car is (1 Hz requests). The lap timer's guard uses the same limit. */
    const val MAX_FIX_AGE_MS = 2_000L

    /** Acquisition and callback use the same clock across sleep. A platform fix without
     * a reliable acquisition time cannot be assigned to a recording interval. */
    internal fun acquired(location: Location): Long? = location.elapsedRealtimeNanos.takeIf { it > 0L }

    /** How old [location] is at [nowMs]: on the monotonic clock when the fix carries it, else the wall clock. */
    fun ageMs(location: Location, nowMs: Long): Long =
        if (location.elapsedRealtimeNanos > 0L) (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000L
        else nowMs - location.time

    /**
     * A position something may be placed at: [state]'s own last fix while it records, if it is at most [MAX_FIX_AGE_MS]
     * old at [nowMs]; null otherwise. Notes, the start/finish line and the knock position read this.
     */
    fun placeable(state: DriveState, nowMs: Long): Location? =
        if (!state.isRecording) null
        else state.currentLocation?.takeIf { ageMs(it, nowMs) <= MAX_FIX_AGE_MS }

    internal fun recorded(state: DriveState, nowMs: Long): Location? =
        if (state.currentLocationRecorded) placeable(state, nowMs) else null

    // Wall-clock intervals can overlap. Take the Room identity and coordinates from
    // one immutable recorder state, never from two reads straddling STOP and START.
    internal data class Owner(val driveId: Long, val startTime: Long)
    internal class LoggedFix(val owner: Owner, val lat: Double, val lng: Double)

    internal fun forLog(state: DriveState, nowMs: Long): LoggedFix? {
        if (state.driveId <= 0) return null
        val fix = recorded(state, nowMs) ?: return null
        return LoggedFix(Owner(state.driveId, state.startTime), fix.latitude, fix.longitude)
    }

    /** The platform's last-known fix and the moment TRIP ASKED for it (app wall clock), see [idleFetch]. */
    data class IdleFix(val location: Location, val askedAtMs: Long)

    /**
     * One idle fetch for TRIP's dot (#311): [lastKnown] (the platform's last-known fix) stamped with the moment it was
     * asked for. The stamp is taken before the call, so a drive that starts while the call is in flight makes this fix
     * older than that drive, and [shown] does not draw it after the drive's STOP.
     */
    suspend fun idleFetch(lastKnown: suspend () -> Location?, nowMs: () -> Long = System::currentTimeMillis): IdleFix? {
        val askedAt = nowMs()
        val loc = lastKnown() ?: return null
        return IdleFix(loc, askedAt)
    }

    /**
     * A position that may be shown as the car's (TRIP's live dot, #311 owner's option a). While recording: [placeable],
     * so no dot before the drive's first fix or in a GPS gap. Otherwise: the idle fetch, but only if it was asked for
     * strictly after the last drive started; a fetch from before that drive (or in its start millisecond, which cannot
     * be shown to be after it) is not where the car is.
     */
    fun shown(state: DriveState, idle: IdleFix?, nowMs: Long): Location? =
        if (state.isRecording) placeable(state, nowMs)
        else idle?.takeIf { it.askedAtMs > state.startTime }?.location
}

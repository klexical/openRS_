package com.openrs.dash.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.delay

/** A frozen demo frame can supply its own time for the whole composition, including scrolled pages. */
internal val LocalWallClock = staticCompositionLocalOf<() -> Long> { System::currentTimeMillis }

/**
 * Wall-clock time for freshness decisions, re-read at least every [periodMs] even when no new VehicleState arrives —
 * a stalled CAN link emits nothing, and a reading judged only on recomposition would stay "fresh" on screen (#207,
 * #217). Returns the current time on every call (recompositions from new frames are never behind). [clock]: the wall
 * clock; tests replace it.
 */
@Composable
fun wallClockMs(periodMs: Long = 1_000L, clock: () -> Long = LocalWallClock.current): Long {
    val tick = produceState(clock(), periodMs, clock) {
        while (true) { delay(periodMs); value = clock() }
    }
    // Subscribe to idle ticks, but always use the current clock. The last tick can be
    // far in the future after a rollback and must not expire a newly arrived frame.
    return tick.value.let { clock() }
}

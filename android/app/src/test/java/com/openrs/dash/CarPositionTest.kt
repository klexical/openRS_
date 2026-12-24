package com.openrs.dash

import android.location.Location
import com.openrs.dash.data.CarPosition
import com.openrs.dash.data.DrivePhase
import com.openrs.dash.data.DriveState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * #320: one rule for "where is the car now". [CarPosition] answers both questions: a position something may be placed at
 * (fresh only) and a position that may be shown (TRIP's dot and readout), and it owns a fix's age and the idle fetch.
 * Fake GPS fixes only (wall-clock aged: elapsedRealtimeNanos left at 0). The behaviour through the real recorder stays in
 * DriveStartLocationTest; this class holds the module's interface and the guard that nobody else reads the rule's parts.
 */
@RunWith(RobolectricTestRunner::class)
class CarPositionTest {
    private val t0 = 1_800_000_000_000L
    private val limit = CarPosition.MAX_FIX_AGE_MS

    private fun fix(lat: Double, time: Long) = Location("test").apply { latitude = lat; longitude = 0.0; this.time = time }
    private fun recording(fix: Location?, startTime: Long = t0 - 60_000) =
        DriveState(phase = DrivePhase.RECORDING, driveId = 7, startTime = startTime, currentLocation = fix)

    // ── placing ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun `placeable - the recording drive's fix while at most the limit old, inclusive`() {
        val s = recording(fix(30.0, t0))
        assertEquals(30.0, CarPosition.placeable(s, t0)!!.latitude, 0.0)
        assertEquals(30.0, CarPosition.placeable(s, t0 + limit)!!.latitude, 0.0)
        assertNull("a GPS gap is no position", CarPosition.placeable(s, t0 + limit + 1))
    }

    @Test fun `placeable - none before the drive's first fix, and none when not recording`() {
        assertNull(CarPosition.placeable(recording(null), t0))
        assertNull(CarPosition.placeable(DriveState(currentLocation = fix(30.0, t0)), t0))
    }

    @Test fun `the age is the wall clock against the fix time when the fix carries no monotonic stamp`() {
        assertEquals(1_500L, CarPosition.ageMs(fix(0.0, t0), t0 + 1_500))
    }

    @Test fun `the lap timer's guard uses the same limit`() {
        assertEquals(CarPosition.MAX_FIX_AGE_MS, com.openrs.dash.data.LapTimer.MAX_FIX_AGE_MS)
    }

    // ── showing ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun `shown while recording is the placeable fix - never the idle fetch, never a stale fix`() {
        val idle = CarPosition.IdleFix(fix(1.0, t0), askedAtMs = t0)
        assertEquals(30.0, CarPosition.shown(recording(fix(30.0, t0)), idle, t0)!!.latitude, 0.0)
        assertNull(CarPosition.shown(recording(fix(30.0, t0)), idle, t0 + limit + 1))
        assertNull(CarPosition.shown(recording(null), idle, t0))
    }

    @Test fun `shown when idle is the idle fetch only when asked for strictly after the last drive started`() {
        val stopped = DriveState(startTime = t0)
        assertNull(CarPosition.shown(stopped, null, t0))
        assertNull("before", CarPosition.shown(stopped, CarPosition.IdleFix(fix(1.0, t0), t0 - 1), t0))
        assertNull("a tie", CarPosition.shown(stopped, CarPosition.IdleFix(fix(1.0, t0), t0), t0))
        assertEquals(1.0, CarPosition.shown(stopped, CarPosition.IdleFix(fix(1.0, t0), t0 + 1), t0)!!.latitude, 0.0)
    }

    @Test fun `the idle fetch is stamped before the platform call, not after it`() {
        var clock = t0
        val loc = fix(1.0, t0)
        val idle = runBlocking { CarPosition.idleFetch({ clock += 5_000; loc }, { clock }) }!!
        assertSame(loc, idle.location)
        assertEquals(t0, idle.askedAtMs)
        assertNull(runBlocking { CarPosition.idleFetch({ null }, { clock }) })
    }

    // ── one rule: no reader takes the rule's parts by itself ─────────────────────────────────────────────────────

    private val root = File("src/main/java/com/openrs/dash")          // the unit-test working directory is the module (app/)

    /** Each part of the rule, and the only files that may name it. */
    private val parts = listOf(
        Regex("""\bMAX_FIX_AGE_MS\b""") to setOf("data/CarPosition.kt", "data/LapTimer.kt"),          // the timer's guard
        Regex("""\belapsedRealtimeNanos\b""") to setOf("data/CarPosition.kt"),                          // a fix's age
        Regex("""\.currentLocation\b""") to setOf("data/CarPosition.kt", "demo/TripPreview.kt"),        // the raw fix (preview re-stamps it)
        Regex("""\bgetLastKnownLocation\s*\(""") to setOf("service/DriveRecorder.kt", "ui/trip/TripPage.kt"),  // the idle fetch's source
    )

    private fun code(line: String): String {
        val t = line.trimStart()
        if (t.startsWith("*") || t.startsWith("/*") || t.startsWith("//")) return ""
        // The system clock measures elapsed time without reading a fix. Preserve any Location access
        // on the same line, including a subtraction from the current elapsed time.
        return line.substringBefore(" //").replace("android.os.SystemClock.elapsedRealtimeNanos()", "")
    }

    @Test fun `only CarPosition reads a fix's age, the age limit or the drive's raw fix`() {
        assertTrue("source root not found from ${File(".").absolutePath}", root.isDirectory)
        val found = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
            val path = f.relativeTo(root).path.replace(File.separatorChar, '/')
            f.readLines().asSequence().mapIndexedNotNull { i, line ->
                val c = code(line)
                parts.firstOrNull { (re, allowed) -> path !in allowed && re.containsMatchIn(c) }
                    ?.let { "$path:${i + 1}: ${line.trim()}" }
            }
        }.toList()
        assertEquals("position rule read outside CarPosition:\n" + found.joinToString("\n"), emptyList<String>(), found)
    }

    @Test fun `the guard sees a reader`() {
        // A guard that matches nothing passes vacuously
        val samples = listOf(
            "if (age <= LapTimer.MAX_FIX_AGE_MS) x", "val a = loc.elapsedRealtimeNanos", "state.currentLocation?.let { }",
            "recorder.getLastKnownLocation()",
        )
        samples.zip(parts).forEach { (s, p) -> assertTrue(s, p.first.containsMatchIn(code(s))) }
        val clock = "android.os.SystemClock.elapsedRealtimeNanos()"
        assertTrue(parts.none { it.first.containsMatchIn(code("val end = $clock")) })
        assertTrue(parts[1].first.containsMatchIn(code("val age = $clock - fix.elapsedRealtimeNanos")))
    }
}

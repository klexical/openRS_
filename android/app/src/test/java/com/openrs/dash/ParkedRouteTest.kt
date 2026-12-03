package com.openrs.dash

import android.Manifest
import android.app.Application
import android.location.Location
import androidx.compose.ui.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.maps.model.LatLng
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.VehicleState
import com.openrs.dash.service.DriveRecorder
import com.openrs.dash.service.WeatherRepository
import com.openrs.dash.ui.trip.ColorMode
import com.openrs.dash.ui.trip.RouteOverlay
import com.openrs.dash.ui.trip.RoutePalette
import com.openrs.dash.ui.trip.buildRouteOverlay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

/**
 * #442: while the car was parked its GPS fixes still wandered a few metres; #335 stopped them adding distance, but every
 * fix is stored on purpose and TRIP drew them all, so the route showed a knot where the car stood. While the car's speed
 * reads 0 on a current frame the drawn route does not move; the stored points stay as recorded, and a drive that never
 * received the speed is drawn as before. The real DriveRecorder on in-memory Room with a fake location source, then
 * what TRIP's map draws from the drive's points (buildRouteOverlay, DriveMap's only route input). Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
class ParkedRouteTest {

    private class FakeGps : DriveRecorder.LocationSource {
        @Volatile var current: Channel<Location>? = null
        val opened = AtomicInteger()
        override fun updates(): Flow<Location> =
            Channel<Location>(Channel.UNLIMITED).also { current = it; opened.incrementAndGet() }.receiveAsFlow()
        override suspend fun last(): Location? = null
    }

    private lateinit var app: Application
    private lateinit var db: DriveDatabase
    private val vs = MutableStateFlow(VehicleState())
    private val gps = FakeGps()
    private lateinit var rec: DriveRecorder
    private val palette = RoutePalette(accent = Color(0xFF0091EA), ok = Color(0xFF00FF88), warn = Color(0xFFFFCC00),
        orange = Color(0xFFFF4D00), dim = Color(0xFF7A9AB8))

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        db = Room.inMemoryDatabaseBuilder(app, DriveDatabase::class.java).allowMainThreadQueries().build()
        db.openHelper.writableDatabase
        rec = DriveRecorder(app, vs, WeatherRepository(""), db, db.driveDao(), { _, _ -> null }, gps, { })
    }

    @After fun tearDown() { rec.cancel(); db.close() }

    private fun waitUntil(timeoutMs: Long = 5_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(5) }
        return cond()
    }

    /** Parked GPS noise around one spot (1e-5° ≈ 1.1 m), the largest step about 8 m. */
    private val wander = listOf(2e-5 to -1e-5, -3e-5 to 4e-5, 0.0 to 0.0, 5e-5 to 2e-5, -2e-5 to -6e-5, 1e-5 to 0.0,
        -4e-5 to 3e-5, 2e-5 to 2e-5)

    private fun fix(lat: Double, lng: Double) = Location("test").apply {
        latitude = lat; longitude = lng; bearing = 0f; speed = 0f; time = System.currentTimeMillis()
    }

    /** Records [fixes] with the car's speed [speedKph] at each (a current 0x130 frame; null = no 0x130 received). */
    private fun record(fixes: List<Location>, speedKph: (Int) -> Double?): Long {
        fun state(i: Int) = speedKph(i).let { v ->
            VehicleState(isConnected = true, rpm = 850.0, speedKph = v ?: 0.0,
                fieldLastUpdateMs = if (v != null) mapOf(CanDecoder.SPEED_TAG to System.currentTimeMillis()) else emptyMap())
        }
        vs.value = state(0)
        rec.startDrive()
        check(waitUntil { rec.driveState.value.let { it.isRecording && it.driveId > 0 } && gps.opened.get() > 0 }) { "no start" }
        fixes.forEachIndexed { i, f ->
            val before = rec.driveState.value.totalPointCount
            vs.value = state(i)
            gps.current!!.trySend(f)
            check(waitUntil { rec.driveState.value.totalPointCount == before + 1 }) { "point $i not recorded" }
            Thread.sleep(2)
        }
        return rec.driveState.value.driveId
    }

    private fun stop() = runBlocking { withTimeout(15_000) { rec.stopDrive().join() } }

    /** Every drawn position in order, joins between segments collapsed (a segment repeats its predecessor's last point). */
    private fun drawn(o: RouteOverlay): List<LatLng> =
        o.segments.flatMap { it.latLngs }.fold(mutableListOf()) { acc, p -> if (acc.lastOrNull() != p) acc += p; acc }

    private val moving = (0 until 5).map { fix(51.5 + it * 1e-4, -0.1) }
    private val parkedAt = 51.5 + 4e-4 to -0.1
    private val parked get() = wander.map { (a, b) -> fix(parkedAt.first + a, parkedAt.second + b) }

    @Test fun `a drive that parks - the drawn route stops where the car stopped, the stored points keep the wander`() {
        val id = record(moving + parked) { i -> if (i < moving.size) 40.0 else 0.0 }
        val live = rec.driveState.value.recentPoints
        for (mode in ColorMode.entries) {
            val o = buildRouteOverlay(live, mode, palette)
            assertEquals("$mode: the live route", moving.map { LatLng(it.latitude, it.longitude) }, drawn(o))
            assertEquals("$mode: the current flag", LatLng(parkedAt.first, parkedAt.second), o.finish)
        }
        stop()
        val stored = runBlocking { db.driveDao().getPoints(id) }
        assertEquals("every fix is stored as reported", (moving + parked).map { it.latitude to it.longitude },
            stored.map { it.lat to it.lng })
        val saved = buildRouteOverlay(stored, ColorMode.SPEED, palette)
        assertEquals("the saved drive's route", moving.map { LatLng(it.latitude, it.longitude) }, drawn(saved))
    }

    @Test fun `a drive that moves off again - the route continues from where the car stood`() {
        val away = (1..3).map { fix(parkedAt.first + it * 1e-4, -0.1) }
        record(moving + parked + away) { i -> if (i < moving.size || i >= moving.size + wander.size) 40.0 else 0.0 }
        val o = buildRouteOverlay(rec.driveState.value.recentPoints, ColorMode.SPEED, palette)
        assertEquals((moving + away).map { LatLng(it.latitude, it.longitude) }, drawn(o))
    }

    @Test fun `control - a drive that never receives the speed draws every fix, as today`() {
        record(parked) { null }
        val pts = rec.driveState.value.recentPoints
        assertTrue("no speed stored", pts.all { it.speedKph == DrivePointEntity.NO_SPEED })
        val o = buildRouteOverlay(pts, ColorMode.SPEED, palette)
        assertEquals(parked.map { LatLng(it.latitude, it.longitude) }, drawn(o))
    }

    // ── Points recorded before #722 (noReading null): a 0 there may be "never received" ────────────────────────────

    private fun legacy(i: Int, speed: Double) = DrivePointEntity(driveId = 1, timestamp = i * 1_000L,
        lat = 51.5 + i * 1e-4, lng = -0.1, speedKph = speed)

    @Test fun `an older drive with every point at 0 (no 0x130) is drawn as recorded`() {
        val pts = (0 until 6).map { legacy(it, 0.0) }
        assertEquals(pts.map { LatLng(it.lat, it.lng) }, drawn(buildRouteOverlay(pts, ColorMode.SPEED, palette)))
    }

    @Test fun `an older drive that shows the car's speed - its points at 0 stay where the route is`() {
        val pts = (0 until 6).map { legacy(it, if (it < 3) 40.0 else 0.0) }
        assertEquals(pts.take(3).map { LatLng(it.lat, it.lng) }, drawn(buildRouteOverlay(pts, ColorMode.SPEED, palette)))
    }
}

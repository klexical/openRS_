package com.openrs.dash

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.location.Location
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.can.LinkPhase
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.AppVisibility
import com.openrs.dash.service.CanDataService
import com.openrs.dash.service.DriveRecorder
import com.openrs.dash.service.ForegroundController
import com.openrs.dash.service.LinkPresentation
import com.openrs.dash.service.WeatherRepository
import com.openrs.dash.ui.AppSettings
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * #296 production path: a real CanDataService (Robolectric, real app class) promoted as a running connection is, its link
 * published as a connection job publishes it, and a real DriveRecorder on in-memory Room. A recording's start / pause /
 * resume / stop changes the foreground's location type (#261), and each type change re-posts the foreground notification.
 * After each step the notification on show (the last one posted for the service's id) must read
 * `LinkPresentation.notificationText` for the current phase and recording state, and offer Cancel only where
 * `LinkPresentation.offersCancel` does (#212: never once connected). Red on staging a8723016: the re-type posted
 * "Connecting to vehicle…" (and, after a stop, a Cancel action) until the next phase change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = OpenRSDashApp::class)
class ForegroundNotificationTextTest {
    private class FakeGps : DriveRecorder.LocationSource {
        @Volatile var current: Channel<Location>? = null
        val opened = AtomicInteger()
        override fun updates(): Flow<Location> =
            Channel<Location>(Channel.UNLIMITED).also { current = it; opened.incrementAndGet() }.receiveAsFlow()
        override suspend fun last(): Location? = null
    }

    private val CD = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    private val CD_LOC = CD or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION

    private lateinit var app: Application
    private lateinit var db: DriveDatabase
    private lateinit var rec: DriveRecorder
    private lateinit var service: CanDataService
    private val gps = FakeGps()
    private val appVs get() = OpenRSDashApp.instance.liveTelemetry
    private val link get() = CanDataService.link
    private var gen = 0

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        app.getSharedPreferences("openrs_settings", Context.MODE_PRIVATE).edit().putBoolean(AppSettings.KEY_AUTO_RECORD_DRIVES, false).commit()
        com.openrs.dash.ui.UserPrefsStore.load(app)                      // #316: the service reads the setting from the store
        DiagnosticLogger.sessionStart("test", 0, prefs = null)
        db = Room.inMemoryDatabaseBuilder(app, DriveDatabase::class.java).allowMainThreadQueries().build()
        db.openHelper.writableDatabase      // open before any recorder (see ObserverNoteEvidenceTest)
        rec = DriveRecorder(app, appVs.readings, WeatherRepository(""), db, db.driveDao(), { _, _ -> null }, gps, { })
        CanDataService.recorderProvider = { rec }                      // #316 seam 5
        service = TestServices.create()
    }

    // The service first (its scope collects rec.driveState and AppVisibility), then the recorder; the process-wide link
    // and visibility back to their defaults
    @After fun tearDown() {
        TestServices.destroyAll(); rec.cancel(); db.close()
        AppVisibility.visible.value = false
        link.transition { link.end(LinkPhase.OFF) }
        settings().edit().remove(AppSettings.KEY_CONNECTION_METHOD).commit()
    }

    private fun settings() = app.getSharedPreferences("openrs_settings", Context.MODE_PRIVATE)

    private val fg get() = CanDataService::class.java.getDeclaredField("foreground").apply { isAccessible = true }.get(service) as ForegroundController
    private val applyPhase by lazy {
        CanDataService::class.java.getDeclaredMethod("applyPhase", LinkPhase::class.java).apply { isAccessible = true }
    }
    private val type get() = service.foregroundServiceType

    /** Promote, as beginConnection does (real host): the previous job's phase is still published. */
    private fun promote() = link.transition { fg.promote() }

    /** A connection job takes the link and publishes [phase] through the service's own applyPhase (notification included). */
    private fun publish(phase: LinkPhase) = link.transition {
        if (phase == LinkPhase.CONNECTING) gen = link.begin()
        check(link.publish(gen, phase) { applyPhase.invoke(service, it) })
    }

    /** The notification the system shows for the service: the last one posted under its id (startForeground or notify). */
    private fun shown(): Notification =
        shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(CanDataService.NOTIF_ID)
    private fun text(n: Notification = shown()) = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    private fun actions(n: Notification = shown()) = n.actions.orEmpty().map { it.title.toString() }

    private fun expected(phase: LinkPhase, bluetooth: Boolean) =
        LinkPresentation.notificationText(phase, bluetooth = bluetooth, drive = rec.driveState.value)

    /**
     * The service posts the text from its own collector, after the drive state changes; a type change seen by the caller's
     * wait does not mean that post has run (#660). So wait for the expected text first: a text that never comes still fails
     * below, with the text on show.
     */
    private fun assertShows(step: String, phase: LinkPhase, bluetooth: Boolean = false) {
        waitUntil { text() == expected(phase, bluetooth) }
        val n = shown()
        assertEquals("$step: notification text", expected(phase, bluetooth), text(n))
        val cancel = LinkPresentation.offersCancel(phase, rec.driveState.value.isRecording)
        assertEquals("$step: Cancel offered = $cancel (actions ${actions(n)})", cancel, "Cancel" in actions(n))
    }

    private fun waitUntil(timeoutMs: Long = 5_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(5) }
        return cond()
    }

    private fun startRecording() {
        appVs.showForTest(VehicleState(isConnected = true, speedKph = 50.0))
        rec.startDrive()
        check(waitUntil { rec.driveState.value.let { it.isRecording && it.driveId > 0 } && gps.opened.get() > 0 })
    }

    @Test fun `connected - start, pause, resume and stop a recording keep the connected text, and no Cancel`() {
        AppVisibility.visible.value = true
        promote()
        assertEquals("control: the attempt starting reads Connecting…", "Connecting to vehicle…", text())
        assertTrue("control: Cancel offered for the initial attempt", "Cancel" in actions())
        publish(LinkPhase.CONNECTING)
        publish(LinkPhase.CONNECTED)
        assertShows("connected", LinkPhase.CONNECTED)

        startRecording()
        assertTrue("location added on start (type $type)", waitUntil { type == CD_LOC })
        assertShows("after START", LinkPhase.CONNECTED)

        rec.pauseDrive()
        assertTrue("location dropped on pause (type $type)", waitUntil { type == CD })
        assertShows("after PAUSE", LinkPhase.CONNECTED)

        rec.resumeDrive()
        assertTrue("location added on resume (type $type)", waitUntil { type == CD_LOC })
        assertShows("after RESUME", LinkPhase.CONNECTED)

        rec.stopDrive()
        assertTrue("location dropped on stop (type $type)", waitUntil { type == CD })
        assertShows("after STOP", LinkPhase.CONNECTED)
        assertTrue("still foreground for the connection", fg.isForeground)
    }

    /**
     * #316: the notification carries the drive's label and is re-published when only the pause's reason changes — the
     * auto-record switch turning a link pause into a hand pause changes neither "recording" nor "paused".
     */
    @Test fun `a link pause turned into a hand pause re-publishes the label`() {
        promote(); publish(LinkPhase.CONNECTING); publish(LinkPhase.CONNECTED)
        startRecording()
        rec.onAutoRecordSwitched(true)
        rec.onConnectionLost(atMs = System.currentTimeMillis())
        // the message is built after the wait (QA nit on f1e8be4): a failure prints the text shown at its end
        val linkShown = waitUntil { text() == "Connected to vehicle · PAUSED · ENGINE OFF" }
        assertTrue("link pause: ${text()}", linkShown)
        rec.onAutoRecordSwitched(false)
        val handShown = waitUntil { text() == "Connected to vehicle · PAUSED" }
        assertTrue("hand pause: ${text()}", handShown)
        assertShows("after the switch", LinkPhase.CONNECTED)
    }

    @Test fun `Bluetooth - start, pause, resume and stop a recording keep "via Bluetooth" (QA F1)`() {
        settings().edit().putString(AppSettings.KEY_CONNECTION_METHOD, "BLUETOOTH").commit()
        AppVisibility.visible.value = true
        promote(); publish(LinkPhase.CONNECTING); publish(LinkPhase.CONNECTED)
        assertShows("connected over Bluetooth", LinkPhase.CONNECTED, bluetooth = true)

        startRecording()
        assertTrue("location added on start (type $type)", waitUntil { type == CD_LOC })
        assertShows("after START", LinkPhase.CONNECTED, bluetooth = true)

        rec.pauseDrive()
        assertTrue("location dropped on pause (type $type)", waitUntil { type == CD })
        assertShows("after PAUSE", LinkPhase.CONNECTED, bluetooth = true)

        rec.resumeDrive()
        assertTrue("location added on resume (type $type)", waitUntil { type == CD_LOC })
        assertShows("after RESUME", LinkPhase.CONNECTED, bluetooth = true)

        rec.stopDrive()
        assertTrue("location dropped on stop (type $type)", waitUntil { type == CD })
        assertShows("after STOP", LinkPhase.CONNECTED, bluetooth = true)
    }

    @Test fun `a recording started behind gains location when the app is opened, and the text stays the recording one`() {
        AppVisibility.visible.value = false
        promote(); publish(LinkPhase.CONNECTING); publish(LinkPhase.CONNECTED)
        startRecording()
        assertTrue("deferred while behind", waitUntil { fg.locationDeferred })
        assertShows("recording, app behind", LinkPhase.CONNECTED)
        AppVisibility.visible.value = true                                // the user opens the app: the visibility re-type
        assertTrue("location added on return (type $type)", waitUntil { type == CD_LOC })
        assertShows("after the app is opened", LinkPhase.CONNECTED)
    }

    /**
     * #660: the drive collector posts the text and re-types the foreground in one transition, each reading the drive state
     * on its own. When the state turns RECORDING between the two reads, the re-type defers location (the wait above passes)
     * while the text posted still reads STARTING, and the RECORDING text follows from the collector's next turn. CI hit that
     * window once under load. Here the STARTING post waits until the drive records, and the RECORDING post that follows is
     * held back, so the stale moment always comes: the checks must wait for the notification itself, not for the type.
     */
    @Config(shadows = [SlowNotify::class])
    @Test fun `a recording started behind - the text is checked once the recording one is posted (#660)`() {
        AppVisibility.visible.value = false
        promote(); publish(LinkPhase.CONNECTING); publish(LinkPhase.CONNECTED)
        var heldBack = false
        SlowNotify.before = { n ->
            val t = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            when {
                t.endsWith("STARTING") -> waitUntil { rec.driveState.value.isRecording }
                t.endsWith("REC") && !heldBack -> { heldBack = true; Thread.sleep(1_000) }
            }
        }
        try {
            startRecording()
            assertTrue("deferred while behind", waitUntil { fg.locationDeferred })
            assertShows("recording, app behind", LinkPhase.CONNECTED)
            AppVisibility.visible.value = true
            assertTrue("location added on return (type $type)", waitUntil { type == CD_LOC })
            assertShows("after the app is opened", LinkPhase.CONNECTED)
        } finally {
            SlowNotify.before = null
        }
    }

    @Test fun `a stop while connected offers no Cancel - checked before the text`() {
        AppVisibility.visible.value = true
        promote(); publish(LinkPhase.CONNECTING); publish(LinkPhase.CONNECTED)
        startRecording()
        assertTrue(waitUntil { type == CD_LOC })
        rec.stopDrive()
        assertTrue("location dropped on stop (type $type)", waitUntil { type == CD })
        assertTrue("no Cancel once connected (#212), actions ${actions()}", "Cancel" !in actions())
        assertShows("after STOP", LinkPhase.CONNECTED)
    }

    @Test fun `a pause while reconnecting keeps the reconnecting text`() {
        AppVisibility.visible.value = true
        promote(); publish(LinkPhase.CONNECTING); publish(LinkPhase.CONNECTED)
        startRecording()
        assertTrue(waitUntil { type == CD_LOC })
        publish(LinkPhase.RECONNECTING)                                   // the link drops; the job keeps retrying
        assertShows("reconnecting", LinkPhase.RECONNECTING)
        rec.pauseDrive()
        assertTrue("location dropped on pause (type $type)", waitUntil { type == CD })
        assertShows("pause while reconnecting", LinkPhase.RECONNECTING)
    }
}

/** [ForegroundNotificationTextTest]'s timing hook (#660): runs [before] on the posting thread ahead of every notify. */
@Implements(NotificationManager::class)
class SlowNotify : ShadowNotificationManager() {
    @Implementation
    override fun notify(tag: String?, id: Int, notification: Notification) {
        before?.invoke(notification)
        super.notify(tag, id, notification)
    }

    companion object {
        @Volatile var before: ((Notification) -> Unit)? = null
    }
}

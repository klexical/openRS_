package com.openrs.dash.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.TransportAttempt
import com.google.android.gms.location.Priority
import com.openrs.dash.data.DriveBookmarkEntity
import com.openrs.dash.data.DriveDao
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.speedReadingKph
import com.openrs.dash.data.PointGap
import com.openrs.dash.data.rpmReading
import com.openrs.dash.data.throttleReading
import com.openrs.dash.data.lateralGReading
import com.openrs.dash.data.DriveThermalSensor
import com.openrs.dash.data.DriveThermalTracker
import com.openrs.dash.data.FreshnessGate
import com.openrs.dash.data.FuelTrimAccumulator
import com.openrs.dash.data.KnockCapture
import com.openrs.dash.data.PullTracker
import com.openrs.dash.data.RecordingGapMonitor
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.DriveSnapshot
import com.openrs.dash.data.FixVerdict
import com.openrs.dash.data.LapEntity
import com.openrs.dash.data.LapFix
import com.openrs.dash.data.LapSessionEntity
import com.openrs.dash.data.CarPosition
import com.openrs.dash.data.CommandResult
import com.openrs.dash.data.DrivePhase
import com.openrs.dash.data.LapTimer
import com.openrs.dash.data.PauseReason
import com.openrs.dash.data.Refusal
import com.openrs.dash.data.PeakEvent
import com.openrs.dash.data.PeakType
import com.openrs.dash.data.ThermalPredictor
import com.openrs.dash.data.TripReading
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.AppSettings
import com.openrs.dash.ui.ThermalLimits
import com.openrs.dash.ui.ThermalReadinessSession
import com.openrs.dash.ui.ThermalVerdict
import com.openrs.dash.ui.UserPrefsStore
import com.openrs.dash.ui.sample
import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.tempAvail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Records GPS waypoints fused with live [VehicleState] telemetry at ~1 Hz.
 *
 * Replaces [TripRecorder] with Room-backed persistence, start/stop/pause/resume,
 * and connection-aware auto-record support.
 *
 * Architecture:
 *  - Owned by [CanDataService]; shares the app's [vehicleStateFlow].
 *  - Has its own [CoroutineScope] for recording independence.
 *  - [locationFlow] uses FusedLocationProviderClient at 1-second intervals.
 *  - On each GPS fix, snapshots vehicleStateFlow.value into a [DrivePointEntity].
 *  - Each accepted 0x090 can raise the trip peak independently of those fixes.
 *  - Pause keeps GPS alive (for live position dot) but stops recording points.
 */
class DriveRecorder(
    private val context: Context,
    private val vehicleStateFlow: StateFlow<VehicleState>,
    private val weatherRepo: WeatherRepository,
    private val db: DriveDatabase,
    // Seams for DriveFinalizeTest (#236); production uses the defaults.
    private val dao: DriveDao = db.driveDao(),
    private val geocode: (lat: Double, lng: Double) -> String? = platformGeocoder(context),
    locationSource: LocationSource? = null,
    onSummary: ((DriveEntity) -> Unit)? = null,
    /** Wall clock for every time the recorder takes (#316, seam 2); production uses the system clock. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** Points per insert (#512): production writes every point as it is recorded; batch tests pass a larger number. */
    private val pointsPerFlush: Int = POINTS_PER_FLUSH,
) {
    /** GPS for the recording loop + the weather lookup (fused provider in production). */
    interface LocationSource {
        fun updates(): Flow<Location>
        suspend fun last(): Location?
    }

    /** A provider with a delivery queue must capture the observation before it enters that queue. */
    interface CallbackLocations : LocationSource {
        fun <T> received(capture: (Location) -> T): Flow<T>
        override fun updates() = received { it }
    }

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(context) }
    private val platformGps = locationSource == null
    private val locations: LocationSource = locationSource ?: object : CallbackLocations {
        override fun <T> received(capture: (Location) -> T) = locationFlow(capture)
        override suspend fun last() = fusedLastLocation()
    }

    private val _driveState = MutableStateFlow(DriveState())
    // StateFlow can call an unconfined collector before the publishing CAS returns. Mark the
    // first visible RECORDING before passing it to any reader, or on return when nobody reads
    // it. One store, no relay coroutine, and no recorder lock around collector.emit.
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    val driveState: StateFlow<DriveState> = object : StateFlow<DriveState> {
        override val value: DriveState get() = published(_driveState.value)
        override val replayCache: List<DriveState> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<DriveState>): Nothing =
            _driveState.collect { collector.emit(published(it)) }
    }

    /**
     * Summary of the last finalized drive until TRIP shows it. Was a no-replay SharedFlow collected by
     * TripPage — lost when the drive ended before TRIP had been composed.
     */
    val pendingSummary = com.openrs.dash.data.PendingSummary()
    private val postSummary: (DriveEntity) -> Unit = onSummary ?: pendingSummary::post

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /**
     * The recording drive's job: insert, state, loop. Assigned in [startDrive] on the caller's thread before the job
     * runs anything, so a STOP or a second START always sees it (it used to be assigned on an IO thread after the
     * loop was already running: a STOP in that window neither cancelled nor joined the loop).
     */
    @Volatile private var recorderJob: Job? = null
    private var startAttempt = 0L

    /**
     * Everything one drive accumulates (#236). Each drive gets its own at [startDrive]; its recording loop and its
     * STOP finalization hold that instance, so a drive started while the previous one is still being finalized
     * (auto-record's finalize + start, START right after STOP) can't hand its buffer, thermal record, start temps or
     * points to the old one. These used to be recorder fields that [startDrive] reassigned under the old drive.
     */
    private class DriveRun(vs: VehicleState, startMs: Long, val logStart: DriveSnapshot.LogStart? = null) {
        /** Buffer for point writes — flushed to Room every [pointsPerFlush] points. Shared by the loop (add, batch / final
         *  drain) and the drains outside it (pause, export): every access goes through [addPoint] / [bufferedCount] /
         *  [takePoints], one monitor, so a point added during a take is never cleared unstored and two takes never
         *  hold the same points (#238 review). Nothing suspends inside it; inserts run after the take. */
        val pointsBuffer = ArrayList<DrivePointEntity>(8)
        // Set once under the command lock. An outstanding export still owns this drive after START.
        var closing: ClosingDrive? = null
        // Bookmark writes run independently. Advance only after their Room transaction returns.
        val lastBookmark = java.util.concurrent.atomic.AtomicLong()
        // A new identity for every START, RESUME and reconnect. A delayed observer can only
        // open its own recording interval. Closing one detaches its publication permanently.
        @Volatile var motionWindow: MotionWindow? = MotionWindow(0L)
        // A drain can take the latest fix before the loop flushes. Only its successful insert clears it.
        val pendingFix = AtomicReference<DrivePointEntity?>()
        fun addPoint(p: DrivePointEntity, fix: RecordedFix) = synchronized(pointsBuffer) {
            pendingFix.set(p)
            pointsBuffer.add(p)
            latest = fix
        }
        fun bufferedCount() = synchronized(pointsBuffer) { pointsBuffer.size }
        fun takePoints(): List<DrivePointEntity> =
            synchronized(pointsBuffer) { ArrayList(pointsBuffer).also { pointsBuffer.clear() } }
        /** Recent points kept in memory for live polyline rendering. */
        val recentPoints = ArrayList<DrivePointEntity>(MAX_RECENT_POINTS)
        /** Start-of-drive temps captured from VehicleState at startDrive(). */
        val startOilTempC = vs.oilTempC
        val startCoolantTempC = vs.coolantTempC
        /** Previous point for distance calculation. */
        var prevPoint: DrivePointEntity? = null
        var prevInterval: TripReading.Interval? = null
        /** Polled DIDs are recorded only once per new decode, and never from a decode that predates the drive
         *  (rc.5, #184 / #187). */
        private val startElapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val freshGate = FreshnessGate(startMs, startElapsed)
        /** STFT/LTFT averages from fresh, warm-engine polls (rc.5, roadmap 2.2). */
        val fuelTrims = FuelTrimAccumulator()
        var fuelEpoch = vs.controlReceipts.fuelEpoch
        var fuelStamp = vs.fieldLastUpdateMs["fuelLevelPct"]
        /** Pull detection for "% of pulls with KR > 0" (rc.6, #174). */
        val pulls = PullTracker()
        /** End-of-drive climb rates only. */
        val thermalPredictor = ThermalPredictor()
        /** Thermal peaks with the profile limits in effect at each sample (DriveThermalRecord). */
        val thermal = DriveThermalTracker()
        /** What the lap timer did with this drive's fixes (logged at STOP; loop thread only, read after join). */
        val lapVerdicts = java.util.EnumMap<FixVerdict, Int>(FixVerdict::class.java)
        /** Held by point writes from outside this drive's loop (pause flush, active export) while they take from
         *  [pointsBuffer] and insert. STOP's finalize takes it after the loop has ended, so the thumbnail reads every
         *  point those writes took (#241). Never another drive's — each run has its own. */
        val outsideLoopWrites = Mutex()
        /** Point inserts that failed for this drive (their points are not in Room); reported at STOP. */
        val failedPointWrites = java.util.concurrent.atomic.AtomicInteger()
        /** Point inserts of this drive under way (#262 N2): counted from before the points leave the buffer, so a
         *  [durabilityBarrier] can't miss a batch the loop has taken but Room hasn't stored yet. */
        val inFlight = MutableStateFlow(0)
        /** This drive's Room id, set once its row is inserted (0 until then; STOP may come before). */
        @Volatile var driveId = 0L
        /** One publication per fix, before the buffer can be drained or a UI observer can export. */
        @Volatile var latest = RecordedFix(null, SummaryParts.of(this, ThermalTime(startMs, startElapsed)))
        /** When the connection loss that began the current link pause happened (#316); 0 when not link-paused. */
        @Volatile var linkLostAtMs = 0L
        /** #316: the time of the last point this drive recorded (0 = none); a drive closed at its loss never ends before it. */
        @Volatile var lastPointMs = 0L
        /** #512: when the loop last wrote the drive's summary to its row while recording (0 = not yet). Loop only. */
        var lastCheckpointMs = 0L
    }

    /** The drive being recorded (or the last one); see [DriveRun]. */
    @Volatile private var run = DriveRun(VehicleState(), 0L)

    /**
     * Set by TripPage when a LapTimer is active during recording.
     * DriveRecorder flushes laps to Room on [stopDrive].
     */
    @Volatile var lapTimer: LapTimer? = null

    /**
     * The lap timer TRIP shows and STOP takes laps from: one per recorder (app-scoped), created on first use. TRIP takes
     * this one on every composition instead of installing its own — a recreated activity (rotation, "Don't keep
     * activities") used to compose a new, unarmed timer and put it here mid-drive, so the line vanished and STOP saved
     * none of the drive's laps (#238 review). The line stays across drives as before (`takeLaps` re-arms it).
     */
    @Synchronized fun lapTimerForUi(): LapTimer = lapTimer ?: LapTimer().also { lapTimer = it }

    /**
     * TRIP's SET S/F: puts the start/finish line at the drive's position, with its bearing when the fix has one (no
     * bearing ≠ 0° north: the line then takes the direction the car leaves it in, LapTimer). Only with [freshFix]
     * (#311): before the drive's first fix or in a GPS gap it returns false and sets nothing (refused, no message).
     */
    fun setStartFinishHere(): Boolean {
        val loc = freshFix() ?: return false
        lapTimerForUi().setStartFinish(loc.latitude, loc.longitude, loc.bearing.takeIf { loc.hasBearing() })
        return true
    }

    /**
     * Timestamp of the most recent [pauseDrive] call, or 0 when not paused.
     * Used by the auto-record pipeline to decide whether a resume is valid
     * (recent pause) or whether to finalize and start fresh.
     */
    @Volatile private var pausedAtMs: Long = 0L
    /** The latest STOP's save (or a cancelled start's cleanup): what a STOP with nothing to stop returns. */
    @Volatile private var finalizeJob: Job? = null

    /**
     * Every save still running: each STOP's save and each cancelled start's cleanup, added before it starts and removed when
     * it completes (#329). One wait covers all of them (SPEC-316): a later job never hides an earlier drive's save.
     */
    private val saving = mutableSetOf<Job>()

    /** Tracks [job] in [saving] until it completes. Call before starting it. */
    private fun trackSave(job: Job) {
        synchronized(saving) { saving += job }
        job.invokeOnCompletion { synchronized(saving) { saving -= job } }
    }

    /**
     * Saves not yet completed: counted from the moment they are tracked, before they start (a lazy job is not "active"
     * until started), and while a cancelled one is still finishing (#329).
     */
    private fun savesRunning(): List<Job> = synchronized(saving) { saving.filter { !it.isCompleted } }

    /** A drive is still being saved (any STOP's save or start cleanup): the process must not lose its foreground now (#212, #329). */
    val isFinalizing: Boolean get() = savesRunning().isNotEmpty()

    init {
        // Finalize any drives left with endTime=0 from a previous app session
        // (app killed mid-drive, crash, etc.). In-memory pause state is lost
        // at restart, so these cannot be resumed — close them out cleanly so
        // "endTime == 0" keeps meaning "truly in progress." Such a drive never got STOP's summary: it gets the parts
        // that follow from its stored points (#262, [closedOrphan]); the rest stays at the row's defaults.
        // Only drives started before this recorder existed are orphans: a drive this recorder starts can be inserted before
        // the query below runs, and used to be closed here at its start with no points (#262, found by its regression).
        val createdAtMs = clock()
        scope.launch(Dispatchers.IO) {
            try {
                val orphans = dao.getUnfinishedDrives().filter { it.startTime < createdAtMs }
                for (orphan in orphans) {
                    val points = dao.getPoints(orphan.id)
                    val closed = closedOrphan(orphan, points)
                    dao.updateDrive(closed)
                    Log.d(TAG, "Finalized orphan drive ${orphan.id} (endTime=${closed.endTime}, ${points.size} points)")
                    DiagnosticLogger.event("REC", "drive ${orphan.id} closed after the app ended mid-drive: " +
                        "${points.size} stored point(s), summary from those points")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Orphan drive cleanup failed", e)
            }
        }
    }

    // ── Public API ───────────────────────────────────────────────────────────

    /**
     * START (#316): refused in demo mode, while a drive is open (recording or paused) and while a start is under way;
     * allowed while the previous drive is still being saved. Otherwise the phase is STARTING at once (TRIP reads
     * STARTING), the drive's row is written, and the drive becomes RECORDING. If [sessionId] is provided, links this
     * drive to a diagnostic session.
     *
     * Lock order: callers may hold the service's link lock when they call a command; nothing in the recorder calls back
     * into the service while holding the recorder's lock.
     */
    @Synchronized fun startDrive(sessionId: Long = 0): CommandResult {
        // Simulated telemetry never enters trip history.
        if (com.openrs.dash.demo.DemoMode.isActive) return refused("START", Refusal.DEMO)
        val phase = _driveState.value.phase
        if (phase == DrivePhase.RECORDING || phase == DrivePhase.PAUSED) return refused("START", Refusal.DRIVE_OPEN)
        if (phase == DrivePhase.STARTING || recorderJob?.isActive == true) return refused("START", Refusal.STARTING)

        val vs = vehicleStateFlow.value.forRecording(clock())
        // A new instance — a drive still being saved keeps its own (#236)
        val newRun = DriveRun(vs, clock(), DriveSnapshot.LogStart())
        run = newRun
        // The start carries the START's time from here on (#311): TRIP's idle dot is drawn only for a fetch made after the
        // last START, also during the start and after a start that ends without a drive (cancelled, failed insert)
        val now = clock()
        val attempt = ++startAttempt
        pendingLossAtMs = 0L

        // One job per drive, assigned before it runs anything: a STOP or a second START during the insert sees it.
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            pruneOldDrives()
            ensureActive()                                    // STOP before the insert: no row at all
            val driveId = try {
                insertDriveRow(newRun, now, sessionId, vs)
            } catch (e: CancellationException) {
                throw e                                       // a STOP, not a failed start (the rethrow rule)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start drive", e)
                _driveState.update {
                    if (it.startAttempt == attempt) it.copy(phase = DrivePhase.IDLE, startAttempt = 0L) else it
                }
                return@launch
            }
            ensureActive()                                    // STOP during the insert: cancelStart removes the row
            try {
                val recording = DriveState(
                    phase = DrivePhase.RECORDING,
                    driveId = driveId,
                    startFuelPct = vs.fuelLevelPct,
                    startTime = now
                )
                // StateFlow can resume an observer inline. A STOP must still be able to cancel
                // this attempt or finalize the published drive while that observer is running.
                _driveState.update {
                    if (it.startAttempt != attempt) return@launch
                    recording
                }
                ensureActive()
                published(recording)
                applyLossDuringStart(driveId)
                runRecordingLoop(driveId, newRun)
            } finally {
                // Only this drive's state: a drive started since (finalize + start) is recording (#236). Here, not in
                // the loop, so a STOP between the state and the loop clears it too.
                _driveState.update {
                    if (it.driveId == driveId) it.copy(phase = DrivePhase.IDLE, pauseReason = null, currentLocation = null) else it
                }
            }
        }
        recorderJob = job
        // STARTING can run an observer inline. A reentrant STOP must own the lazy job
        // before it has a chance to cancel this attempt or to start a new one.
        _driveState.value = DriveState(phase = DrivePhase.STARTING, startTime = now, startAttempt = attempt)
        job.start()
        return CommandResult.Done
    }

    /** A refused command: dropped, with one REC line in the diagnostic log (the reason; TRIP shows START's). */
    private fun refused(command: String, reason: Refusal): CommandResult {
        Log.i(TAG, "$command refused: $reason")
        DiagnosticLogger.event("REC", "$command refused: ${reason.name.lowercase().replace('_', ' ')}")
        return CommandResult.Refused(reason)
    }

    /** Deletes the oldest drives when the saved-drives limit is reached. A failure is logged; a STOP is rethrown. */
    private fun pruneOldDrives() {
        try {
            val maxDrives = AppSettings.getMaxSavedDrives(context)
            val count = dao.getDriveCount()
            if (count >= maxDrives) {
                dao.deleteOldestDrives(count - maxDrives + 1)
                dao.deleteOrphanLapSessions()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Drive prune failed", e)
        }
    }

    /**
     * Writes the drive's row under NonCancellable, so a STOP during the insert still leaves [run] knowing the row's id
     * (STOP then removes it, see [cancelStart]).
     */
    private suspend fun insertDriveRow(run: DriveRun, startTime: Long, sessionId: Long, vs: VehicleState): Long =
        withContext(NonCancellable) {
            dao.insertDrive(
                DriveEntity(
                    startTime = startTime,
                    sessionId = sessionId,
                    startFuelPct = vs.fuelLevelPct,
                    hasGps = hasLocationPermission(),
                    boostPolicy = com.openrs.dash.data.BoostRule.POLICY,
                    oilPtuMapping = com.openrs.dash.data.OilPtuMapping.CURRENT
                )
            ).also { run.driveId = it }
        }

    /** PAUSE (#316): refused unless a drive is recording (also during a start and when already paused). */
    @Synchronized fun pauseDrive(): CommandResult {
        if (applyLossDuringStart().phase != DrivePhase.RECORDING) return refused("PAUSE", Refusal.NOT_RECORDING)
        pauseLocked(PauseReason.HAND, clock())
        return CommandResult.Done
    }

    /** Pauses the recording drive for [reason]; the buffered points are stored now. Call holding the lock. */
    private fun pauseLocked(reason: PauseReason, atMs: Long) {
        pausedAtMs = atMs
        if (reason == PauseReason.LINK) run.linkLostAtMs = atMs
        val closing = captureTrip(close = true).rpm
        _driveState.update {
            if (it.phase == DrivePhase.RECORDING) it.including(closing).copy(phase = DrivePhase.PAUSED, pauseReason = reason) else it
        }
        // Flush any buffered points immediately. flushBuffer() is suspend +
        // NonCancellable so it completes even if the scope is cancelled while
        // the pause is being handled.
        val r = run
        scope.launch { r.outsideLoopWrites.withLock { flushBuffer(r) } }
    }

    /**
     * The point at which every point the drive recorded is in Room (#262, N2): stores the buffered points now, without pausing
     * the drive (same lock as [pauseDrive]'s flush, #241), then waits for every point insert under way — the loop's 30-point
     * batch too, which takes its points from the buffer before Room stores them — and for every drive still being saved
     * (#329). The service keeps its foreground until this completes: with auto-record off a drive keeps recording through a
     * recording gap, and without the foreground nothing keeps the process alive to finish the writes. Null when there is
     * nothing to wait for. Never blocks the caller; a failed insert still completes it (the failure is counted, as before).
     */
    fun durabilityBarrier(): Job? {
        val r = run
        val recording = _driveState.value.isRecording
        val finalizing = savesRunning()                          // every save under way, not only the latest (#329)
        if (!recording && r.inFlight.value == 0 && finalizing.isEmpty()) return null
        return scope.launch {
            if (recording) r.outsideLoopWrites.withLock { flushBuffer(r) }
            r.inFlight.first { it == 0 }
            finalizing.joinAll()
        }
    }

    // ── Events (#316): the service reports these and applies no rule itself ─────────────────────────────────────

    /** Auto-record, as last reported by [onAutoRecordSwitched] (the service reports it when it binds the recorder). */
    @Volatile private var autoRecord = false

    /** Null until a link event. Independent point sources have only their frame's connection flag. */
    @Volatile private var linkUp: Boolean? = null
    // A retry holds back the final link-loss notification (#316). GPS closes immediately.
    @Volatile private var awaitingLink = false
    @Volatile private var linkAttempt: TransportAttempt? = null
    private val linkPending: Boolean get() = awaitingLink || linkAttempt?.ended == true
    internal fun onLocationLinkPending() { awaitingLink = true }
    /** The user stopped a drive since the last "connection back": auto-record starts nothing on this connection. */
    private var handStoppedOnConnection = false
    /** A loss reported while a start was under way (#316): acted on the moment the start completes. 0 = none. */
    @Volatile private var pendingLossAtMs = 0L

    /**
     * The connection to the adapter was lost at [atMs] (closed by the app, or dropped and not recovered). With auto-record
     * on, a recording drive is link-paused from [atMs]; with it off it keeps recording (a recording gap). A paused drive
     * is unchanged: a hand pause holds, a link pause keeps the moment of the loss that began it. During a start the loss
     * is held and applied when the start completes.
     */
    @Synchronized fun onConnectionLost(atMs: Long) {
        linkUp = false
        when (applyLossDuringStart().phase) {
            DrivePhase.STARTING -> if (pendingLossAtMs == 0L) pendingLossAtMs = atMs
            DrivePhase.RECORDING -> if (autoRecord) pauseLocked(PauseReason.LINK, atMs) else {
                val closing = captureTrip(close = true).rpm
                _driveState.update { it.including(closing).copy(currentLocationRecorded = false) }
            }
            else -> Unit
        }
    }

    /** A connection to the adapter is established. A link pause waits for the engine as well. */
    @Synchronized fun onConnectionBack(attempt: TransportAttempt? = null) {
        if (attempt != null && (attempt.ended || attempt === linkAttempt)) return
        linkUp = true
        linkAttempt = attempt
        handStoppedOnConnection = false
        val state = _driveState.value
        if (state.phase == DrivePhase.RECORDING) {
            run.motionWindow = MotionWindow(state.recordingInterval)
            published(state)
            _driveState.update { it.copy(currentLocationRecorded = false) }
        }
        awaitingLink = false
    }

    private class MotionWindow(val recordingInterval: Long) {
        val active = AtomicReference<TripReading.Interval?>()
    }

    private fun published(state: DriveState): DriveState {
        if (state.phase != DrivePhase.RECORDING) return state
        val owner = run
        val window = owner.motionWindow ?: return state
        if (window.active.get() == null && owner.driveId == state.driveId &&
            window.recordingInterval == state.recordingInterval) {
            window.active.compareAndSet(null, TripReading.Interval(state.driveId, System.nanoTime(),
                android.os.SystemClock.elapsedRealtimeNanos()))
        }
        return state
    }

    /**
     * One decision for the whole trip pipeline. LinkSession captures this context before decoding
     * and publishes the immutable result with the corresponding 0x090 or 0x130. Retrying a telemetry CAS
     * cannot move the time or admit the report into a different drive. No I/O or flow updates here.
     */
    internal class MotionAdmission(
        private val interval: TripReading.Interval, private val now: Long, private val elapsed: Long,
    ) {
        fun stamp(canId: Int, frame: VehicleState): VehicleState {
            val receipts = frame.controlReceipts
            val engine = canId == CanDecoder.ID_ENGINE_RPM
            val nanos = (if (engine) receipts.rpmReceiptNanos else receipts.speedReceiptNanos) ?: return frame
            if (nanos <= interval.afterNanos || !frame.acceptsReceipt(nanos) ||
                receipts.peaksResetNanos?.let { nanos <= it } == true) return frame
            val value = if (engine) frame.rpmForHistory(now, elapsed) else DriveState.freshSpeedKph(frame, now, elapsed)
            val reading = TripReading(interval, value ?: return frame)
            return frame.copy(controlReceipts = if (engine) receipts.copy(tripRpm = reading) else receipts.copy(tripSpeed = reading))
        }
    }

    internal fun motionAdmission(): MotionAdmission? {
        if (linkPending || linkUp != true || (autoRecord && pendingLossAtMs > 0L)) return null
        val active = run.motionWindow?.active?.get() ?: return null
        return MotionAdmission(active, clock(), android.os.SystemClock.elapsedRealtimeNanos())
    }

    private data class TripSnapshot(
        val frame: VehicleState, val rpm: TripReading?, val speed: TripReading?, val interval: TripReading.Interval?,
    ) {
        /** Age and reset can withdraw an admitted report at observation, never reinstate a rejected one.
         * Synthetic feeds without transport receipts retain wall-clock ordering. */
        fun motion(state: DriveState, now: Long, elapsed: Long): PointGap.Motion {
            if (state.phase != DrivePhase.RECORDING) return PointGap.Motion(null, null)
            val receipts = frame.controlReceipts
            fun inInterval(wall: Long) = wall >= state.startTime && state.resumedAtMs?.let { wall > it } != false
            fun sample(reading: TripReading?, nanos: Long?, wall: Long?, current: Double?): Double? {
                if (current == null) return null
                if (nanos == null) return current.takeIf { wall != null && inInterval(wall) }
                if (receipts.peaksResetNanos?.let { nanos <= it } == true) return null
                return reading?.value
            }
            return PointGap.motion(frame, now, elapsed,
                sample(rpm, receipts.rpmReceiptNanos, frame.baroReceiptMs, frame.rpmForHistory(now, elapsed)),
                sample(speed, receipts.speedReceiptNanos, frame.speedReceiptMs, DriveState.freshSpeedKph(frame, now, elapsed)),
            ) { report ->
                val nanos = report.receiptNanos
                if (nanos == null) inInterval(report.at)
                else interval != null && nanos > interval.afterNanos && frame.acceptsReceipt(nanos) &&
                    receipts.peaksResetNanos?.let { nanos <= it } != true
            }
        }
    }

    /**
     * Called under the command lock. The link delivers one report before publishing the next.
     * Capture that last decision BEFORE detaching the interval, while a concurrent delivery can
     * still advance the peak. Neither the callback nor a reset can invalidate the captured event.
     */
    private fun captureTrip(close: Boolean = false): TripSnapshot {
        val owner = run
        val frame = vehicleStateFlow.value
        val interval = owner.motionWindow?.active?.get()
        if (close) owner.motionWindow = null
        return TripSnapshot(frame,
            frame.controlReceipts.tripRpm?.takeIf { it.interval === interval },
            frame.controlReceipts.tripSpeed?.takeIf { it.interval === interval }, interval)
    }

    private fun DriveState.including(event: TripReading?): DriveState =
        if (event != null && phase == DrivePhase.RECORDING && driveId == event.interval.driveId && event.value > peakRpm)
            copy(peakRpm = event.value) else this

    internal fun onRpmFrame(frame: VehicleState) {
        val event = frame.controlReceipts.tripRpm ?: return
        _driveState.update {
            if (run.motionWindow?.active?.get() === event.interval) it.including(event) else it
        }
    }

    /**
     * The connection sees the engine running (RPM above the auto-record start threshold); the service reports it once per
     * established connection. Counts only with the connection up. A link pause ends ([AutoRecordPolicy]: the same drive
     * within [STALE_LINK_PAUSE_MS] of the loss, else the old drive is saved and a new one starts); with no drive open,
     * auto-record starts one with [sessionId], unless the user stopped a drive on this connection.
     */
    @Synchronized fun onEngineRunning(sessionId: Long = 0L) {
        if (linkPending || linkUp != true) return
        val s = applyLossDuringStart()
        // A loss held during a start whose end conditions now both hold (connection back, engine running) is over before
        // the drive began: drop it, so a later loss in the same start is the one applied (QA F2 / F4)
        if (s.phase == DrivePhase.STARTING) { pendingLossAtMs = 0L; return }
        val lostForMs = if (s.phase == DrivePhase.PAUSED) clock() - run.linkLostAtMs else 0L
        when (AutoRecordPolicy.onEngineRunning(s.phase, s.pauseReason, lostForMs,
            mayStart = autoRecord && !handStoppedOnConnection, staleAfterMs = STALE_LINK_PAUSE_MS)) {
            AutoRecordPolicy.Action.KEEP -> Unit
            AutoRecordPolicy.Action.RESUME -> resumeLocked()
            AutoRecordPolicy.Action.FINALIZE_AND_START -> {
                // Saved with its end at the moment of the loss, never before its last stored point (DESIGN-SUMMARY,
                // Connection lost): the retry time and the pause are not part of the drive
                stopDrive(maxOf(run.linkLostAtMs, run.lastPointMs))
                if (autoRecord) startDrive(sessionId)
            }
            AutoRecordPolicy.Action.START -> startDrive(sessionId)
        }
    }

    /**
     * Apply a held loss once RECORDING is visible. A command or engine report can arrive while
     * the start is still notifying observers. It must see the link pause before acting on it.
     * The start itself supplies [driveId] so a late notification cannot consume another drive's loss.
     */
    @Synchronized private fun applyLossDuringStart(driveId: Long? = null): DriveState {
        val s = _driveState.value
        val at = pendingLossAtMs
        if (at == 0L || s.phase != DrivePhase.RECORDING || (driveId != null && s.driveId != driveId)) return s
        pendingLossAtMs = 0L
        if (autoRecord) pauseLocked(PauseReason.LINK, at)
        return _driveState.value
    }

    /**
     * Auto-record was switched on or off (#316, SPEC stories 30–31). Switched off during a link pause, the pause becomes a
     * hand pause (only RESUME or STOP end it; it keeps its start); switched on, an open pause is left as it is. A call
     * that repeats the current setting changes nothing.
     */
    @Synchronized fun onAutoRecordSwitched(on: Boolean) {
        applyLossDuringStart()
        val wasOn = autoRecord
        autoRecord = on
        if (wasOn && !on) _driveState.update {
            if (it.phase == DrivePhase.PAUSED && it.pauseReason == PauseReason.LINK) it.copy(pauseReason = PauseReason.HAND) else it
        }
    }

    /**
     * Demo mode was entered (#316, SPEC stories 34–35): whatever the recorder is doing ends — a recording or paused drive is
     * stopped and saved (its end now), a start under way is a cancelled start. Nothing under way: nothing happens. START is
     * refused while demo mode is active ([startDrive]).
     */
    @Synchronized fun onDemoModeEntered() {
        stopDrive(endAt = null)
    }

    /** RESUME (#316): refused unless a drive is paused. */
    @Synchronized fun resumeDrive(): CommandResult {
        if (applyLossDuringStart().phase != DrivePhase.PAUSED) return refused("RESUME", Refusal.NOT_PAUSED)
        resumeLocked()
        return CommandResult.Done
    }

    /** Ends the pause, whatever its reason. Call holding the lock. */
    private fun resumeLocked() {
        pausedAtMs = 0L
        run.linkLostAtMs = 0L
        val resumedAt = clock()
        val resumedNanos = System.nanoTime()
        val resumedElapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val fuelSeq = VehicleState.currentDecodeSeq()
        run.motionWindow = MotionWindow(_driveState.value.recordingInterval + 1)
        _driveState.update { state ->
            if (state.phase != DrivePhase.PAUSED) state else state.copy(
                phase = DrivePhase.RECORDING, pauseReason = null,
                recordingInterval = state.recordingInterval + 1, resumedAtMs = resumedAt,
                resumedNanos = resumedNanos, resumedElapsedNanos = resumedElapsed, fuelSeqAtResume = fuelSeq,
                fuel = com.openrs.dash.data.FuelSpan()
            )
        }
        published(_driveState.value)
    }

    /**
     * Milliseconds elapsed since the drive was paused, or 0 when not paused.
     * Used by auto-record to decide whether a paused drive is recent enough
     * to resume or has gone stale and should be finalized.
     */
    fun pausedDurationMs(): Long =
        if (pausedAtMs > 0L) clock() - pausedAtMs else 0L

    /**
     * Ends the drive and finalizes it on IO; the returned job completes when the row, laps and summary are written
     * (tests join it). Everything the drive saves is taken from this call (#236): its [DriveRun], STOP time, end
     * temps and laps. Its own loop finishes accepted fixes before fuel and peaks are saved. The row is re-read and written in one
     * transaction, recorder-owned columns only: a rename / tag made during STOP stays, and a drive deleted during
     * STOP gets no laps, thumbnail or summary.
     */
    @Synchronized fun stopDrive(): Job {
        handStoppedOnConnection = true                        // #316: nothing restarts on this connection
        return stopDrive(endAt = null)
    }

    /** The accumulator values and summary inputs published together with a fix. */
    private class RecordedFix(val state: DriveState?, val parts: SummaryParts, val lastResearch: Long = 0L)

    /** STOP and any export which outlives it use one drive's closing state and end readings.
     * A late fix can add a point without reviving fuel from a closed interval or losing a higher RPM. */
    private class ClosingDrive(private val owner: DriveRun, val state: DriveState, frame: VehicleState, val at: Long) {
        private val elapsedAt = android.os.SystemClock.elapsedRealtimeNanos()
        private val end = frame.forRecording(at, elapsedAt)
        private val cutoff = DriveSnapshot.LogCutoff(checkNotNull(owner.logStart))
        private val lastBookmark = owner.lastBookmark.get()

        fun summary(): LiveSummary {
            val fix = owner.latest
            val late = fix.state?.takeIf { it.totalPointCount > state.totalPointCount }
            val complete = late?.copy(
                fuel = if (late.recordingInterval == state.recordingInterval) late.fuel else state.fuel,
                peakRpm = maxOf(late.peakRpm, state.peakRpm),
            ) ?: state
            return LiveSummary(complete, fix.parts, owner.startOilTempC, owner.startCoolantTempC, end, at, cutoff, elapsedAt,
                DriveSnapshot.RoomCutoff(fix.lastResearch, lastBookmark))
        }
    }

    /**
     * STOP's work, with the drive's end at [endAt] (null for now). Kept under the name stopDrive: tests
     * identify the finalize's point read by its frame (`DriveRecorder$stopDrive`, ThumbnailInputRegressionTest).
     */
    private fun stopDrive(endAt: Long?): Job {
        val jobToJoin = recorderJob
        val (snapshot, closing) = captureTrip(close = true)
        val stoppedAt = endAt ?: clock()
        // Race START's publication in a single state transition. Once cancelled, this attempt
        // cannot publish over IDLE or a newer START, even with an identical wall clock.
        val state = _driveState.getAndUpdate {
            if (it.isStarting) it.copy(phase = DrivePhase.IDLE, startAttempt = 0L) else it
        }.including(closing)
        // Not recording and no start under way: nothing to stop (a second STOP must not rewrite the drive it ended)
        if (jobToJoin == null && !state.isRecording) return finalizeJob ?: Job().apply { complete() }
        pausedAtMs = 0L
        recorderJob?.cancel()
        recorderJob = null
        // A STOP while the drive is still being created (its state not yet published): the start is cancelled and
        // nothing is finalized — the previous drive, whose id the state still holds, is never touched
        if (!state.isRecording) {
            return cancelStart(jobToJoin!!, run)
        }

        val stopped = run
        val ending = ClosingDrive(stopped, state, snapshot, stoppedAt)
        stopped.closing = ending
        val laps = lapTimer?.takeLaps(state.driveId)
        val finalize = scope.launch(start = CoroutineStart.LAZY, context = Dispatchers.IO) {
            // Wait for the recording loop's finally{} to flush buffered points
            // before we write the drive summary. This avoids racing our own
            // flush against the loop's flush (both would copy pointsBuffer
            // before either cleared it, duplicating points) and guarantees
            // the summary reflects every recorded point.
            jobToJoin?.join()
            // …and for a pause flush or an active export still writing points it took from this drive's buffer (#241).
            // Only this drive's writers; each holds the lock for one insert, completed, failed or cancelled.
            stopped.outsideLoopWrites.withLock { }

            if (state.driveId > 0) {
                try {
                    val id = state.driveId
                    val drive = dao.getDrive(id) ?: return@launch
                    // Every point of the drive, after the loop's flush and the outside writers above: the thumbnail is
                    // drawn from this read
                    val allPoints = dao.getPoints(id)

                    // Auto-name via reverse geocoder if no user name set — outside the transaction (network)
                    val autoName = if (drive.name == null) reverseGeocode(state) else null

                    // The in-memory parts (thermal record + climb rates, trims, pulls) — after join(), so the loop's last
                    // sample is in
                    val live = ending.summary()
                    if (stopped.lapVerdicts.isNotEmpty()) {
                        val counts = stopped.lapVerdicts.entries.joinToString(" ") { (v, n) -> "${v.name}=$n" }
                        Log.d(LAP_TAG, "drive $id fixes: $counts; laps saved: ${laps?.second?.size ?: 0}")
                        DiagnosticLogger.event("LAP", "drive $id fixes: $counts; laps: ${laps?.second?.size ?: 0}")
                    }

                    val finalDrive = db.runInTransaction(java.util.concurrent.Callable {
                        // The row as it is now: name / tags edited during STOP win; gone = deleted during STOP
                        val current = dao.getDrive(id) ?: return@Callable null
                        summarize(current, allPoints, live).copy(
                            endTime = stoppedAt,
                            name = current.name ?: autoName,
                        ).also { final ->
                            dao.updateDrive(final)
                            // Lap timer results completed in this drive, with the row (no FK from lap_sessions). They
                            // replace the loop's lap checkpoint (#512); none (line cleared or reset) removes it
                            replaceLaps(id, laps)
                        }
                    })
                    if (finalDrive == null) {
                        Log.d(TAG, "Drive $id deleted during STOP — nothing finalized")
                        return@launch
                    }

                    // Generate route thumbnail for history list
                    try {
                        com.openrs.dash.ui.trip.RouteThumbnail.generateAndCache(context, id, allPoints)
                    } catch (e: Exception) {
                        Log.d(TAG, "Thumbnail generation failed", e)
                    }

                    postSummary(finalDrive)
                    val failed = stopped.failedPointWrites.get()
                    if (failed > 0) {
                        Log.w(TAG, "Drive $id ended with $failed failed point write(s) — those points are not saved")
                        DiagnosticLogger.event("REC", "drive $id: $failed point write(s) failed — points not saved")
                    }
                    Log.d(TAG, "Drive $id ended (${state.totalPointCount} points)")
                } catch (e: Exception) {
                    Log.w(TAG, "Drive finalize failed", e)
                }
            }
        }
        // Tracked before the state says not recording, so a reader never sees neither (#212)
        finalizeJob = finalize
        trackSave(finalize)
        finalize.start()
        // The stopped drive's position goes with it (#311); only that drive's, as a drive started since owns its own
        _driveState.update {
            if (it.driveId == state.driveId) it.copy(phase = DrivePhase.IDLE, pauseReason = null,
                currentLocation = null, peakRpm = maxOf(it.peakRpm, state.peakRpm))
            else it.copy(phase = DrivePhase.IDLE, pauseReason = null)
        }
        return finalize
    }

    /**
     * STOP during a start: wait for the start's job (its insert completes, nothing after it runs), then remove the row
     * it may have written. No drive is shown for a start that never recorded, and the next app start does not close it
     * as "ended mid-drive". Publishes nothing to the state: the job's own finally clears its flags if it got that far.
     */
    private fun cancelStart(start: Job, cancelled: DriveRun): Job {
        val cleanup = scope.launch(start = CoroutineStart.LAZY, context = Dispatchers.IO) {
            start.join()
            val created = cancelled.driveId
            if (created <= 0) return@launch                     // stopped before its insert: no row
            try {
                dao.deleteDrive(created)
                Log.d(TAG, "Drive $created: STOP during its start — row removed")
                DiagnosticLogger.event("REC", "drive $created: start cancelled by STOP before recording, nothing kept")
            } catch (e: Exception) {
                Log.w(TAG, "Removing a drive stopped during its start failed", e)
            }
        }
        finalizeJob = cleanup
        trackSave(cleanup)                                       // isFinalizing / durabilityBarrier see it (#212), beside any save
        cleanup.start()
        return cleanup
    }

    fun cancel() {
        recorderJob?.cancel()
        scope.cancel()
    }

    // ── Internal recording loop ──────────────────────────────────────────────

    /** The callback's link, interval and telemetry stay together even while the prior insert blocks. */
    private class GpsFix(
        val location: Location, val acquired: Long?, val capture: TripSnapshot,
        val paused: Boolean, val offline: Boolean, val peakRpm: Double,
        val now: Long, val elapsed: Long,
        val limits: ThermalLimits, val verdict: ThermalVerdict?, val attempt: TransportAttempt?,
    ) {
        // Use the provider's monotonic acquisition in the drive's wall-clock time domain.
        // A synthetic source with no provider timestamp is observed at delivery.
        val pointAt = if (acquired == null) now else now - (elapsed - acquired) / 1_000_000L
    }

    private fun offline(frame: VehicleState) = linkPending || linkUp == false || !frame.isConnected

    @Synchronized private fun receiveFix(owner: DriveRun, location: Location): GpsFix? {
        val state = _driveState.value
        if (run !== owner || state.driveId != owner.driveId || !state.isRecording || owner.closing != null) return null
        val acquired = CarPosition.acquired(location)
        if (platformGps && acquired == null) return null
        val capture = captureTrip()
        val now = clock()
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        if (acquired != null && acquired > elapsed) return null
        // Freeze both decisions here. Neither a later readiness tick nor a preference change
        // during a blocked insert can describe this observation.
        val limits = ThermalLimits.from(UserPrefsStore.prefs.value)
        val verdict = ThermalReadinessSession.currentVerdict()
        return GpsFix(location, acquired, capture, state.isPaused, offline(capture.frame),
            state.including(capture.rpm).peakRpm, now, elapsed, limits, verdict, linkAttempt)
    }

    private fun fixes(owner: DriveRun): Flow<GpsFix?> =
        if (locations is CallbackLocations) locations.received { receiveFix(owner, it) }
        else locations.updates().map { receiveFix(owner, it) }

    private suspend fun runRecordingLoop(driveId: Long, run: DriveRun) = withContext(Dispatchers.Default) {
        try {
            fetchInitialWeather()
            var lastWeatherMs = clock()
            // Gap diagnostics (#221): why points stopped — never fills them in
            val gaps = RecordingGapMonitor().also { it.start(clock()) }
            launch {
                while (isActive) {
                    delay(RecordingGapMonitor.GAP_AFTER_MS)
                    val st = _driveState.value
                    if (!st.isRecording) continue
                    gaps.tick(clock(), vehicleStateFlow.value.isConnected, st.isPaused)
                        ?.let { DiagnosticLogger.event("REC_GAP", "drive $driveId: $it") }
                }
            }

            fixes(run).collect { fix ->
                if (fix == null) return@collect
                val location = fix.location
                val capture = fix.capture
                val snapshot = capture.frame
                val now = fix.now
                val elapsedNow = fix.elapsed
                val interval = capture.interval
                val state: DriveState
                // Dequeue cannot confer ownership. A packet left over from another interval
                // must not move the new dot or consume fresh data in the new interval.
                synchronized(this@DriveRecorder) {
                    if (!isActive || this@DriveRecorder.run !== run || run.closing != null) return@collect
                    state = _driveState.value.including(capture.rpm)
                    if (state.driveId != driveId || !state.isRecording || state.isPaused != fix.paused ||
                        fix.attempt !== linkAttempt || run.motionWindow?.active?.get() !== interval ||
                        offline(vehicleStateFlow.value) != fix.offline) return@collect
                    if (!fix.paused && !fix.offline &&
                        (interval == null || (fix.acquired != null && fix.acquired <= interval.afterElapsedNanos))) return@collect
                }
                _driveState.update {
                    if (it.driveId == driveId && it.isRecording && run.motionWindow?.active?.get() === interval)
                        it.copy(currentLocation = location, currentLocationRecorded = false) else it
                }

                // Skip recording when paused
                if (state.isPaused) {
                    // N1: nothing decoded before or during the pause may be stored at a fix after it
                    run.freshGate.skip(now, elapsedNow)
                    lapTimer?.breakTrack(driveId)
                    gaps.onLocation(clock(), written = false, skipped = RecordingGapMonitor.Reason.PAUSED)
                        ?.let { DiagnosticLogger.event("REC_GAP", "drive $driveId: ${it.describe()}") }
                    return@collect
                }

                // Adapter dropped (retry / IDLE, or a manually started drive): VehicleState
                // still holds the last frame. Writing it would store held values as fresh
                // samples (and feed pulls / knock / trims) — skip like a pause and break the
                // polyline. The live position dot above keeps updating; distance driven during
                // the gap is not counted.
                if (fix.offline) {
                    run.freshGate.skip(now, elapsedNow)                       // N1: the same across a link gap
                    run.prevPoint = null
                    lapTimer?.breakTrack(driveId)
                    gaps.onLocation(now, written = false, skipped = RecordingGapMonitor.Reason.DISCONNECTED)
                        ?.let { DiagnosticLogger.event("REC_GAP", "drive $driveId: ${it.describe()}") }
                    return@collect
                }

                // Periodic weather refresh
                if (now - lastWeatherMs >= WEATHER_REFRESH_MS) {
                    launch { refreshWeather(location.latitude, location.longitude) }
                    lastWeatherMs = now
                }

                val readings = snapshot.forRecording(now, elapsedNow)
                val resumedAt = state.resumedAtMs
                // Receipt time survives transport queueing and wall-clock adjustments. Simulated
                // feeds have no transport timestamp, so use their decode order.
                val beforeResume = state.resumedNanos?.let { boundary ->
                    readings.controlReceipts.fuelReceiptNanos?.let { it <= boundary }
                        ?: ((readings.decodeSeq["fuelLevelPct"] ?: 0L) <= state.fuelSeqAtResume)
                } == true
                val vs = if (beforeResume) readings.copy(fuelLevelPct = -1.0) else readings
                gaps.onLocation(now, written = true)?.let { DiagnosticLogger.event("REC_GAP", "drive $driveId: ${it.describe()}") }
                val newInterval = run.prevInterval !== interval
                if (newInterval && run.prevInterval != null) lapTimer?.breakTrack(driveId)
                val gate = run.freshGate
                // Boost-sweep DIDs: value only on a fresh decode, otherwise the
                // "absent" sentinel (0.0 kPa / -1.0 %) so stats never count a held value.
                // N1: each polled value only from a decode made after the last skipped fix and within twice its poll budget;
                // Q1: and after the last resume (a pause can pass with no fix to skip). The gate is touched only here.
                resumedAt?.let { gate.skip(it, state.resumedElapsedNanos) }
                fun freshPressure(tag: String, limitMs: Long): Boolean =
                    vs.isConnected && vs.fieldAgeMs(tag, now, elapsedNow)
                        ?.let { it in 0L..limitMs } == true && gate.takeIfCurrent(tag, vs, now, elapsedNow)
                val tipFresh    = freshPressure("tipActualKpa", com.openrs.dash.data.BoostRule.TIP_FRESH_MS)
                val targetFresh = freshPressure("tipDesiredKpa", com.openrs.dash.data.BoostRule.TIP_FRESH_MS)
                val wgdcFresh   = gate.takeIfCurrent("wgdcDesired", vs, now, elapsedNow)
                // MAP 0xF40B (#271): a value only on a fresh decode, otherwise null — never a held reading
                val mapFresh    = freshPressure(com.openrs.dash.data.MapF40b.TAG, com.openrs.dash.data.BoostRule.MAP_FRESH_MS)
                // Boost by the source rule (#207): the reading + its source; NONE = no fresh source (0.0 is not a reading)
                val boost = com.openrs.dash.data.BoostSession.read(vs, now, elapsedNow)
                // The shared verdict (DRIVE row / THERMAL card) including its holds: TEMPS READY only.
                val raceReady = fix.verdict?.readyAtFix(vs, fix.limits, now, elapsedNow, fix.acquired ?: elapsedNow) == true
                // #515: the speed only while 0x130 is current; VehicleState holds the last decode when frames stop
                val motion = capture.motion(state, now, elapsedNow)
                val speed = motion.speedKph
                // A write below can outlive the reading. Distance and fuel describe this same fix.
                val parked = DriveState.carParked(speed)
                // #722: every other car value the same way. [missing] names the values with no current reading; the point
                // stores their column's neutral value and the bit, and the drive's own figures below leave them out
                val missing = PointGap.of(vs, now, motion, elapsedNow)
                fun has(bit: Int) = missing and bit == 0
                val rpmNow = motion.rpm
                val throttleNow = vs.throttleOrPedalPct.takeIf { has(PointGap.THROTTLE) }   // pedal when 0x076 is absent
                val latGNow = vs.lateralG.takeIf { has(PointGap.LAT_G) }
                val wheels = has(PointGap.WHEELS)
                fun tyre(v: Double, tag: String, none: Double) = if (PointGap.tyreCurrent(vs, tag, now, elapsedNow)) v else none
                val point = DrivePointEntity(
                    driveId        = driveId,
                    timestamp      = fix.pointAt,
                    lat            = location.latitude,
                    lng            = location.longitude,
                    speedKph       = speed ?: DrivePointEntity.NO_SPEED,
                    rpm            = rpmNow?.toInt() ?: 0,
                    gear           = if (has(PointGap.GEAR)) vs.gearDisplay else "",
                    boostPsi       = boost.psi ?: 0.0,
                    boostSource    = boost.source.name,
                    baroKpa        = com.openrs.dash.data.BoostRule.baroKpa(vs, now, elapsedNow),
                    coolantTempC   = vs.coolantTempC,
                    oilTempC       = vs.oilTempC,
                    ambientTempC   = vs.ambientTempC,
                    rduTempC       = vs.rduTempC,
                    ptuTempC       = vs.ptuTempC,
                    fuelLevelPct   = vs.fuelLevelPct,
                    lateralG       = latGNow ?: 0.0,
                    throttlePct    = throttleNow ?: 0.0,
                    driveMode      = vs.driveMode.label,
                    wheelSpeedFL   = if (wheels) vs.wheelSpeedFL else 0.0,
                    wheelSpeedFR   = if (wheels) vs.wheelSpeedFR else 0.0,
                    wheelSpeedRL   = if (wheels) vs.wheelSpeedRL else 0.0,
                    wheelSpeedRR   = if (wheels) vs.wheelSpeedRR else 0.0,
                    tirePressLF    = tyre(vs.tirePressLF, "tirePressLF", -1.0),
                    tirePressRF    = tyre(vs.tirePressRF, "tirePressRF", -1.0),
                    tirePressLR    = tyre(vs.tirePressLR, "tirePressLR", -1.0),
                    tirePressRR    = tyre(vs.tirePressRR, "tirePressRR", -1.0),
                    tireTempLF     = tyre(vs.tireTempLF, "tireTempLF", -99.0),
                    tireTempRF     = tyre(vs.tireTempRF, "tireTempRF", -99.0),
                    tireTempLR     = tyre(vs.tireTempLR, "tireTempLR", -99.0),
                    tireTempRR     = tyre(vs.tireTempRR, "tireTempRR", -99.0),
                    longitudinalG  = if (has(PointGap.LONG_G)) vs.longitudinalG else 0.0,
                    brakePressure  = if (has(PointGap.BRAKE)) vs.brakePressure else 0.0,
                    steeringAngle  = if (has(PointGap.STEERING)) vs.steeringAngle else 0.0,
                    tipActualKpa   = if (tipFresh) vs.tipActualKpa else 0.0,
                    boostTargetKpa = if (targetFresh) vs.tipDesiredKpa else 0.0,
                    wgdcPct        = if (wgdcFresh) vs.wgdcDesired else -1.0,
                    mapKpa         = if (mapFresh) com.openrs.dash.data.MapF40b.kpa(vs) else null,
                    isRaceReady    = raceReady,
                    noReading      = missing
                )

                // Knock event capture (#174/#186) — one event per cylinder per fresh KR decode
                // showing retard (positive). Written inline under NonCancellable so a stopDrive()
                // cancel can't drop it (#193); events are rare, so the brief suspend is fine.
                if (rpmNow != null && throttleNow != null) run.pulls.update(now, rpmNow, throttleNow)   // held values feed no pull
                val knocks = KnockCapture.eventsFrom(vs, gate, driveId, now, location.latitude, location.longitude,
                    elapsedNow, motion, fix.pointAt)
                // The row IDs belong to this fix. They become exportable only with its point,
                // even if another fix has the same timestamp and the same coordinates.
                var lastResearch = run.latest.lastResearch
                if (knocks.isNotEmpty()) {
                    run.pulls.markKnock(now)
                    try {
                        lastResearch = withContext(NonCancellable + Dispatchers.IO) { dao.insertKnockEvents(knocks).last() }
                    } catch (e: Exception) {
                        Log.w(TAG, "knock insert failed (${knocks.size} events)", e)
                    }
                }

                // Fuel trim drift — fresh decodes only, warm-engine gate inside the accumulator
                run.fuelTrims.add(
                    stftFresh = gate.takeIfCurrent("shortFuelTrim", vs, now, elapsedNow), stft = vs.shortFuelTrim,
                    ltftFresh = gate.takeIfCurrent("longFuelTrim", vs, now, elapsedNow),  ltft = vs.longFuelTrim,
                    coolantC = vs.coolantTempC, rpm = rpmNow ?: 0.0
                )

                // Judge freshness at observation and place the profile segment at the saved point.
                run.thermal.sample(vs, fix.limits, now, elapsedNow, fix.pointAt)
                // Use the same clock for the fit and its later expiry. Keep wall times in the drive and CSV.
                val thermalTime = ThermalTime(now, elapsedNow, run.latest.parts.time)
                run.thermalPredictor.let { tp ->
                    tp.recordSample("Oil", thermalTime.fitMs, vs.oilTempC)
                    tp.recordSample("Coolant", thermalTime.fitMs, vs.coolantTempC)
                    tp.recordSample("RDU", thermalTime.fitMs, vs.rduTempC)
                    tp.recordSample("PTU", thermalTime.fitMs, vs.ptuTempC)
                }

                // Lap timer (#237): every recorded fix of this drive, with its own time, age and bearing (none ≠ 0°).
                // Paused / disconnected fixes returned above (and broke the track); a point still finishing after STOP
                // is not fed, and one that slips past this check is refused by the timer (drive closed at STOP).
                if (isActive) lapTimer?.let { timer ->
                    val ageMs = CarPosition.ageMs(location, now)
                    val bearing = if (location.hasBearing()) location.bearing else null
                    val report = timer.onFix(driveId, LapFix(
                        lat = location.latitude, lng = location.longitude,
                        bearing = bearing,
                        timeMs = location.time, ageMs = ageMs, receivedAtMs = now,
                        // A missing speed cannot authorize a crossing or a lap peak.
                        speedKph = speed ?: 0.0, rpm = rpmNow?.toInt() ?: 0, boostPsi = boost.psi ?: 0.0, lateralG = latGNow ?: 0.0,
                        speedIsCurrent = speed != null
                    ))
                    if (report.verdict != FixVerdict.NO_LINE) {
                        run.lapVerdicts.merge(report.verdict, 1) { a, b -> a + b }
                        // One line per fix while a line is set: provider delivery vs timer verdict (no coordinates)
                        Log.d(LAP_TAG, "drive $driveId fix t=${location.time} age=${ageMs}ms " +
                            "b=${bearing?.let { "%.0f".format(java.util.Locale.ROOT, it) } ?: "none"} " +
                            "x=${"%.1f".format(java.util.Locale.ROOT, report.xM ?: 0.0)} y=${"%.1f".format(java.util.Locale.ROOT, report.yM ?: 0.0)} " +
                            "-> ${report.verdict}${report.lap?.let { " lap ${it.lapNumber} ${it.lapTimeMs} ms" } ?: ""}")
                    }
                    // #512: a completed lap is written now, so a process death before STOP keeps the drive's laps
                    if (report.lap != null) checkpointLaps(driveId, timer)
                }

                // Update recent points list for live UI
                run.recentPoints.add(point)
                if (run.recentPoints.size > MAX_RECENT_POINTS) {
                    run.recentPoints.removeAt(0)
                }

                // Update live state
                val prev = run.prevPoint.takeUnless { newInterval }
                val segDist = if (prev != null)
                    DriveState.drivenStepKm(prev.lat, prev.lng, point.lat, point.lng, parked)   // #335
                else 0.0

                // The first point after a pause or link loss begins a new distance and fuel span.
                val epoch = vs.controlReceipts.fuelEpoch
                val stamp = vs.fieldLastUpdateMs["fuelLevelPct"]
                val fuelBreak = newInterval || (prev == null && state.totalPointCount > 0) || epoch != run.fuelEpoch ||
                    (epoch == null && run.fuelStamp?.let { stamp != null && stamp - it !in 0L..com.openrs.dash.data.BoostRule.LINK_FRESH_MS } == true)
                run.fuelEpoch = epoch
                run.fuelStamp = stamp
                val peaks = buildPeakEvents(state, rpmNow, latGNow, boost, speed, point, fix.pointAt)
                val newBoostPeak = com.openrs.dash.data.BoostRule.nextDrivePeak(state.peakBoostPsi, state.peakBoostSource, boost)
                val isRaceReady = raceReady
                val rtrPt = state.rtrAchievedPoint ?: if (isRaceReady) point else null

                // A point still in progress when STOP cancelled this loop finishes here; once another drive
                // owns the live state it isn't counted there (#236)
                val recent = run.recentPoints.toList()
                // Earlier queued points may have been sampled since this callback. Retain
                // those, but never put a later frame in the durable fix's RPM checkpoint.
                val peakAtFix = maxOf(run.latest.state?.peakRpm ?: 0.0, fix.peakRpm, rpmNow ?: 0.0)
                fun advance(s: DriveState, rpmPeak: Double = maxOf(s.peakRpm, peakAtFix)) = s.copy(
                    currentLocationRecorded = run.motionWindow?.active?.get() === interval && !linkPending,
                    recentPoints         = recent,
                    totalPointCount      = s.totalPointCount + 1,
                    cumulativeDistanceKm = s.cumulativeDistanceKm + segDist,
                    rpmSum               = if (rpmNow != null && rpmNow > 400) s.rpmSum + rpmNow else s.rpmSum,
                    rpmSamples           = if (rpmNow != null && rpmNow > 400) s.rpmSamples + 1 else s.rpmSamples,
                    speedSum             = s.speedSum + (speed ?: 0.0),        // #515: current speeds only
                    fuel                 = if (s.recordingInterval != state.recordingInterval) s.fuel else
                        s.fuelAfter(vs.fuelLevelPct, s.cumulativeDistanceKm + segDist, now, parked, fuelBreak),
                    speedSamples         = if (speed != null) s.speedSamples + 1 else s.speedSamples,
                    modeCounts           = s.modeCounts.toMutableMap().also {
                        it[vs.driveMode] = (it[vs.driveMode] ?: 0) + 1
                    },
                    maxSpeedKph          = maxOf(s.maxSpeedKph, speed ?: 0.0),
                    peakRpm              = rpmPeak,
                    peakBoostPsi         = newBoostPeak?.first ?: s.peakBoostPsi,
                    peakBoostSource      = newBoostPeak?.second ?: s.peakBoostSource,
                    peakLateralG         = maxOf(s.peakLateralG, abs(latGNow ?: 0.0)),
                    peakOilTempC         = if (vs.oilTempC > -90) maxOf(s.peakOilTempC, vs.oilTempC) else s.peakOilTempC,
                    peakCoolantTempC     = if (vs.coolantTempC > -90) maxOf(s.peakCoolantTempC, vs.coolantTempC) else s.peakCoolantTempC,
                    peakEvents           = peaks,
                    rtrAchievedPoint     = rtrPt,
                    pullCount            = run.pulls.pullCount,
                    knockPullCount       = run.pulls.knockPullCount
                )
                run.addPoint(point, RecordedFix(advance(state, peakAtFix), SummaryParts.of(run, thermalTime), lastResearch))
                _driveState.update { s -> if (s.driveId == driveId) advance(s) else s }
                run.prevInterval = interval
                run.prevPoint = point
                run.lastPointMs = point.timestamp

                // Flush to Room when the buffer is full — last, so a STOP cancellation delivered when the insert
                // returns (flushBuffer rethrows it) can't cut this point's state update short. Production flushes every
                // point (#512): a process death loses at most the point being recorded
                if (run.bufferedCount() >= pointsPerFlush) {
                    flushBuffer(run)
                }
                // #512: the summary STOP would write, kept on the open row, so a drive closed at the next launch keeps
                // what lives only in memory (fuel, thermal record, trims, pulls, boost peak, weather)
                if (now - run.lastCheckpointMs >= CHECKPOINT_MS && run.pendingFix.get() == null) {
                    run.lastCheckpointMs = now
                    // An orphan ends at its last stored fix. A newer 0x090 received during the
                    // insert belongs to the live drive and STOP, but is beyond this checkpoint.
                    checkpointSummary(driveId, run, vs, peakAtFix)
                }
            }
        } finally {
            // Ensure we flush any remaining buffered points (STOP's cancellation is rethrown after it).
            // The state is cleared by the drive's job (startDrive), after this
            flushBuffer(run)
        }
    }

    /**
     * Persists the in-memory point buffer to Room. Suspends until the write
     * completes so callers can order subsequent work against it (e.g. writing
     * the drive summary only after points land).
     *
     * Wrapped in [NonCancellable] so the write runs to completion even when
     * the recording coroutine is being cancelled from its `finally` block —
     * the common stop path. Without this, `pointsBuffer.clear()` has already
     * discarded the points by the time the IO suspension throws.
     *
     * Returns false when the insert failed (counted on the run). Callers outside the drive's loop hold
     * [DriveRun.outsideLoopWrites] around it (#241).
     *
     * The outcome is the insert's own, decided inside the NonCancellable block. A cancellation of the caller (STOP
     * cancelling the loop, an export's caller going away) is delivered only when that block returns — after the insert
     * has landed or failed — so it never counts as a failed write; it is rethrown once the outcome is recorded.
     */
    private suspend fun flushBuffer(run: DriveRun): Boolean {
        run.inFlight.update { it + 1 }                 // before the take: a barrier never sees taken-but-unstored points as done
        var failure: Exception? = null
        try {
            val toFlush = run.takePoints()
            if (toFlush.isEmpty()) return true
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        dao.insertPoints(toFlush)
                        // An older, slower drain must never acknowledge a newer fix.
                        run.pendingFix.compareAndSet(toFlush.last(), null)
                    } catch (e: Exception) { failure = e }
                }
            } finally {
                failure?.let {
                    run.failedPointWrites.incrementAndGet()
                    Log.w(TAG, "Point flush failed (${toFlush.size} points)", it)
                }
            }
        } finally {
            run.inFlight.update { it - 1 }
        }
        return failure == null
    }

    /**
     * Writes the summary STOP would write now (#512, [summarize] with the run's live parts) to the open drive's row, which
     * stays open (endTime 0). The name and tags are the row's own, read in the same transaction; a deleted row gets
     * nothing. A failed write is logged and the drive records on; STOP's own write replaces it.
     */
    private suspend fun checkpointSummary(driveId: Long, run: DriveRun, vs: VehicleState, peakRpmAtFix: Double) {
        val state = _driveState.value.takeIf { it.driveId == driveId } ?: return
        val live = LiveSummary(state.copy(peakRpm = peakRpmAtFix), run.latest.parts,
            run.startOilTempC, run.startCoolantTempC, vs, run.lastPointMs)
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                db.runInTransaction(Runnable {
                    val current = dao.getDrive(driveId) ?: return@Runnable
                    if (current.endTime != 0L) return@Runnable
                    dao.updateDrive(summarize(current, emptyList(), live).copy(endTime = 0L))
                })
            }
        } catch (e: Exception) {
            Log.w(TAG, "drive $driveId summary checkpoint failed", e)
        }
    }

    // ── Peak event tracking ──────────────────────────────────────────────────

    private fun buildPeakEvents(
        state: DriveState,
        rpm: Double?,
        lateralG: Double?,
        boost: com.openrs.dash.data.BoostReading,
        speedKph: Double?,
        point: DrivePointEntity,
        now: Long
    ): List<PeakEvent> {
        val peaks = state.peakEvents.toMutableList()
        // Map markers and exported locations describe sampled points. A higher frame between
        // fixes has no measured position and must not suppress a later, higher sampled marker.
        if (rpm != null && rpm > (peaks.firstOrNull { it.type == PeakType.RPM }?.value ?: 0.0)) {
            peaks.removeAll { it.type == PeakType.RPM }
            peaks += PeakEvent(PeakType.RPM, rpm, point.lat, point.lng, now)
        }
        com.openrs.dash.data.BoostRule.nextDrivePeak(state.peakBoostPsi, state.peakBoostSource, boost)?.let { (psi, src) ->
            peaks.removeAll { it.type == PeakType.BOOST }
            peaks += PeakEvent(PeakType.BOOST, psi, point.lat, point.lng, now, boostSource = src)
        }
        if (lateralG != null && abs(lateralG) > state.peakLateralG) {
            peaks.removeAll { it.type == PeakType.LATERAL_G }
            peaks += PeakEvent(PeakType.LATERAL_G, abs(lateralG), point.lat, point.lng, now)
        }
        if (speedKph != null && speedKph > state.maxSpeedKph) {
            peaks.removeAll { it.type == PeakType.SPEED }
            peaks += PeakEvent(PeakType.SPEED, speedKph, point.lat, point.lng, now)
        }
        return peaks
    }

    // ── Weather ──────────────────────────────────────────────────────────────

    private suspend fun fetchInitialWeather() {
        try {
            val loc = getLastKnownLocation() ?: return
            weatherRepo.fetchWeather(loc.latitude, loc.longitude)?.let { weather ->
                _driveState.update { it.copy(currentWeather = weather) }
            }
        } catch (_: Exception) {}
    }

    private suspend fun refreshWeather(lat: Double, lon: Double) {
        try {
            weatherRepo.fetchWeather(lat, lon)?.let { weather ->
                _driveState.update { it.copy(currentWeather = weather) }
            }
        } catch (_: Exception) {}
    }

    // ── Location helpers ─────────────────────────────────────────────────────

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun <T> locationFlow(capture: (Location) -> T): Flow<T> = callbackFlow {
        if (!hasLocationPermission()) {
            close(SecurityException("Location permission not granted"))
            return@callbackFlow
        }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(750L)
            .build()

        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.lastLocation?.let { trySend(capture(Location(it))) }
            }
        }

        fusedClient.requestLocationUpdates(request, callback, Looper.getMainLooper())
            .addOnFailureListener { close(it) }

        awaitClose { fusedClient.removeLocationUpdates(callback) }
    }

    suspend fun getLastKnownLocation(): Location? = locations.last()

    /**
     * The position a note, the start/finish line or a knock event may be placed at now: [CarPosition.placeable] for the
     * recording drive (#311, #320). Null before the drive's first fix, after STOP, when not recording, and during a GPS
     * gap (the last fix is then not where the car is).
     */
    fun freshFix(nowMs: Long = clock()): Location? = CarPosition.placeable(_driveState.value, nowMs)

    internal fun logPosition(): CarPosition.LoggedFix? =
        if (linkPending) null else CarPosition.forLog(_driveState.value, clock())

    @SuppressLint("MissingPermission")
    private suspend fun fusedLastLocation(): Location? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                if (!hasLocationPermission()) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                fusedClient.lastLocation
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resume(null) }
            }
        }

    /**
     * Returns a live snapshot of the active drive (drive entity + all persisted
     * points) for export. Flushes any buffered points synchronously first so the
     * caller sees up-to-the-moment data. Does NOT stop recording — safe to call
     * while a drive is in progress.
     *
     * Returns null when no drive is currently recording. The returned
     * [DriveEntity] carries the summary STOP would write at this moment ([summarize], #321), with the end time and the
     * name unset, rather than the zeroed Room record.
     */
    suspend fun snapshotActiveDrive(): DriveSnapshot? {
        // Pin the owner before switching dispatchers. A later START cannot supply its readings.
        val r = run
        val state = _driveState.value
        if (!state.isRecording || state.driveId <= 0L || r.driveId != state.driveId) return null

        return withContext(Dispatchers.IO) {
            try {
                val drive = dao.getDrive(state.driveId) ?: return@withContext null
                var allPoints: List<DrivePointEntity>
                var live: LiveSummary
                do {
                    ensureActive()
                    val before = r.latest
                    // The loop may already have taken the buffer. Wait for its insert too,
                    // without holding either the outside drain lock or the command monitor.
                    if (!r.outsideLoopWrites.withLock { flushBuffer(r) }) return@withContext null
                    r.inFlight.first { it == 0 }
                    if (r.failedPointWrites.get() != 0) return@withContext null
                    allPoints = dao.getPoints(state.driveId)
                    live = synchronized(this@DriveRecorder) {
                        r.closing?.let { return@synchronized it.summary() }
                        if (r !== run) return@withContext null
                        val (frame, event) = captureTrip()
                        val current = _driveState.value.takeIf { it.driveId == state.driveId } ?: return@withContext null
                        val now = clock()
                        ClosingDrive(r, current.including(event), frame, now).summary()
                    }
                    // Points are append-only within a run. Retry only when a new fix overtook
                    // this query. A stable mismatch is missing data, never a successful export.
                    if (allPoints.size == live.state.totalPointCount) break
                    if (r.latest === before) return@withContext null
                } while (true)
                // STOP may have finalized the row before the first read. This export
                // was requested while open. Leave the saved name and end time in Room.
                // The same locked observation supplied either this run's STOP time or its live cutoff.
                DriveSnapshot(summarize(drive.copy(endTime = 0L, name = null), allPoints, live), allPoints, live.at, live.cutoff, live.room)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e                                       // the caller went away — not a failed export
            } catch (e: Exception) {
                Log.w(TAG, "snapshotActiveDrive failed", e)
                null
            }
        }
    }

    /**
     * A drive left open by a process death, closed (#262): it ends at its last stored point (its start without one), and
     * keeps the greater of the checkpointed peak RPM and the highest stored point RPM.
     * Stored points supply max / average speed, peak |lateral G|,
     * peak / first / last oil and coolant (valid readings only), and the mode breakdown ([summarize], #321). Distance joins only consecutive stored points at most
     * [ORPHAN_SEGMENT_MAX_GAP_MS] apart: a pause or a link loss breaks the live polyline and its fixes are never stored, so
     * a longer gap is not driven distance (a late fix is left out too, and a single skipped fix can be bridged — so it can
     * differ slightly from what STOP would have written); a step at a later point with speed 0 is dropped only when some point
     * of the drive is above 0 ([DriveState.drivenStepKm], #335). Fuel, fuel economy, trims, pulls, the thermal record, the
     * boost peak, weather and the name stay at the row's values: the loop's last summary checkpoint ([checkpointSummary],
     * attempted every [CHECKPOINT_MS] on a stored fix, #512), or the defaults for a drive that never reached one. Laps lived in memory only and
     * are lost. No summary sheet is posted for it.
     */
    private fun closedOrphan(orphan: DriveEntity, points: List<DrivePointEntity>): DriveEntity {
        if (points.isEmpty()) return orphan.copy(endTime = orphan.startTime)
        return summarize(orphan, points, live = null).copy(endTime = points.last().timestamp)
    }

    /**
     * The one drive summary (#321), for STOP, the export of a drive still recording, and a drive closed at the next launch
     * ([live] null). A live summary uses the recording's accumulators. Recovery combines stored points with
     * the last checkpoint ([closedOrphan]). The caller supplies the end time and name.
     */
    private fun summarize(row: DriveEntity, points: List<DrivePointEntity>, live: LiveSummary?): DriveEntity {
        if (live == null) return fromStoredPoints(row, points)
        val state = live.state
        val modeJson = JSONObject().apply {
            val total = state.modeCounts.values.sum()
            state.modeCounts.forEach { (mode, count) -> if (total > 0) put(mode.label, count.toDouble() / total) }
        }.toString()
        // All three figures describe the same GPS-recorded fuel span, independent of the connection session.
        return row.copy(
            distanceKm = state.cumulativeDistanceKm,
            avgSpeedKph = state.avgSpeedKph,
            maxSpeedKph = state.maxSpeedKph,
            peakRpm = state.peakRpm.toInt(),
            peakBoostPsi = state.peakBoostPsi,
            peakBoostSource = state.peakBoostSource?.name,
            peakLateralG = state.peakLateralG,
            fuelUsedL = state.fuelUsedL,
            fuelSpanKm = state.fuelSpan.distanceKm(state.cumulativeDistanceKm),
            driveModeBreakdown = modeJson,
            weatherSummary = state.currentWeather?.description,
            startOilTempC = live.startOilTempC,
            endOilTempC = live.endVs.oilTempC,
            peakOilTempC = state.peakOilTempC,
            startCoolantTempC = live.startCoolantTempC,
            endCoolantTempC = live.endVs.coolantTempC,
            peakCoolantTempC = state.peakCoolantTempC,
            avgFuelL100km = state.avgFuelL100km,
            avgFuelMpg = state.avgFuelMpg,
            thermalPeaksJson = live.parts.thermalJson(live.parts.time.fitAt(live.at, live.elapsedAt)),
            avgStftPct = live.parts.trims.avgStftPct,
            avgLtftPct = live.parts.trims.avgLtftPct,
            trimSamples = live.parts.trims.samples,
            pullCount = live.parts.pullCount,
            knockPullCount = live.parts.knockPullCount,
        )
    }

    /** Rebuild from points without losing the between-fix RPM peak already saved in the row (#512). */
    private fun fromStoredPoints(orphan: DriveEntity, points: List<DrivePointEntity>): DriveEntity {
        if (points.isEmpty()) return orphan
        var distanceKm = 0.0
        // A point recorded before #515 has no "not received" speed (#335): zero-speed steps are dropped only when the drive
        // shows it had the car's speed (some point above 0); a drive with every point at 0 keeps its GPS steps, so a car
        // that never sent 0x130 keeps its distance, and a drive parked from start to finish keeps its wander. A point with
        // no current speed (NO_SPEED, #515) is never parked
        val speedSeen = points.any { it.speedKph > 0.0 }
        for (i in 1 until points.size) {
            val a = points[i - 1]; val b = points[i]
            if (b.timestamp - a.timestamp <= ORPHAN_SEGMENT_MAX_GAP_MS)
                distanceKm += DriveState.drivenStepKm(a.lat, a.lng, b.lat, b.lng, parked = speedSeen && b.speedKph == 0.0)
        }
        val speeds = points.mapNotNull { it.speedReadingKph() }
        val oil = points.filter { it.oilTempC > -90 }
        val coolant = points.filter { it.coolantTempC > -90 }
        val modes = JSONObject().apply {
            points.groupingBy { it.driveMode }.eachCount().forEach { (mode, n) -> put(mode, n.toDouble() / points.size) }
        }.toString()
        return orphan.copy(
            distanceKm = distanceKm,
            avgSpeedKph = if (speeds.isEmpty()) 0.0 else speeds.average(),
            maxSpeedKph = speeds.maxOrNull() ?: 0.0,
            peakRpm = maxOf(orphan.peakRpm, points.maxOfOrNull { it.rpmReading() ?: 0 } ?: 0),
            peakLateralG = points.maxOfOrNull { abs(it.lateralGReading() ?: 0.0) } ?: 0.0,
            peakOilTempC = oil.maxOfOrNull { it.oilTempC } ?: orphan.peakOilTempC,
            startOilTempC = oil.firstOrNull()?.oilTempC ?: orphan.startOilTempC,
            endOilTempC = oil.lastOrNull()?.oilTempC ?: orphan.endOilTempC,
            peakCoolantTempC = coolant.maxOfOrNull { it.coolantTempC } ?: orphan.peakCoolantTempC,
            startCoolantTempC = coolant.firstOrNull()?.coolantTempC ?: orphan.startCoolantTempC,
            endCoolantTempC = coolant.lastOrNull()?.coolantTempC ?: orphan.endCoolantTempC,
            driveModeBreakdown = modes,
        )
    }

    // ── Auto-naming ─────────────────────────────────────────────────────────

    /**
     * Reverse-geocodes the drive's first recorded point to produce an auto-name.
     * Returns null on failure (no network, no geocoder, etc.).
     */
    private fun reverseGeocode(state: DriveState): String? {
        val first = state.recentPoints.firstOrNull() ?: return null
        return try {
            geocode(first.lat, first.lng)
        } catch (e: Exception) {
            Log.d(TAG, "Geocode failed for (${first.lat}, ${first.lng})", e)
            null
        }
    }

    // ── Lap persistence ────────────────────────────────────────────────────

    /**
     * The lap checkpoint (#512): the laps [driveId] has completed so far, written to its open row's lap session as each
     * lap completes, so a drive closed at the next launch keeps them. A closed or deleted row gets nothing; a failed write
     * is logged and the drive records on (STOP's own write replaces it).
     */
    private suspend fun checkpointLaps(driveId: Long, timer: LapTimer) {
        val laps = timer.lapsSoFar(driveId) ?: return
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                db.runInTransaction(Runnable {
                    val current = dao.getDrive(driveId) ?: return@Runnable
                    if (current.endTime != 0L) return@Runnable
                    replaceLaps(driveId, laps)
                })
            }
        } catch (e: Exception) {
            Log.w(TAG, "drive $driveId lap checkpoint failed", e)
        }
    }

    /**
     * Makes [laps] (from the UI-scoped [LapTimer]) the drive's only lap session: the new session is written first and
     * the drive's older ones (an earlier checkpoint) removed after, so a failed write keeps the last good one. Null
     * removes them all (STOP with no laps: the line was cleared or reset).
     */
    private fun replaceLaps(driveId: Long, laps: Pair<com.openrs.dash.data.StartFinishLine, List<com.openrs.dash.data.LapResult>>?) {
        if (laps == null) {
            try { dao.deleteLapSessionsForDriveExcept(driveId, keepId = -1L) } catch (e: Exception) { Log.w(TAG, "Lap removal failed", e) }
            return
        }
        val (sf, done) = laps
        persistLaps(driveId, sf, done)?.let { kept ->
            try { dao.deleteLapSessionsForDriveExcept(driveId, kept) } catch (e: Exception) { Log.w(TAG, "Old lap session removal failed", e) }
        }
    }

    /** Writes one lap session of [driveId] with [laps]; its id, or null when nothing was written. */
    private fun persistLaps(driveId: Long, sf: com.openrs.dash.data.StartFinishLine, laps: List<com.openrs.dash.data.LapResult>): Long? {
        var sessionId: Long? = null
        try {
            val sid = dao.insertLapSession(
                LapSessionEntity(
                    driveId = driveId,
                    startFinishLat = sf.lat,
                    startFinishLng = sf.lng,
                    startFinishBearing = sf.bearing ?: return null,   // laps exist only once the line's direction is known
                    createdAt = clock()
                )
            ).also { sessionId = it }
            dao.insertLaps(laps.map { lap ->
                LapEntity(
                    sessionId = sid,
                    lapNumber = lap.lapNumber,
                    lapTimeMs = lap.lapTimeMs,
                    peakRpm = lap.peakRpm,
                    peakBoostPsi = lap.peakBoostPsi,
                    peakLateralG = lap.peakLateralG,
                    peakSpeedKph = lap.peakSpeedKph
                )
            })
            Log.d(TAG, "Persisted ${laps.size} laps for drive $driveId")
            return sid
        } catch (e: Exception) {
            Log.w(TAG, "Lap persistence failed", e)
            // A session without its laps is removed, so the drive's last good session stays its only one
            sessionId?.let { id -> try { dao.deleteLapSessionById(id) } catch (_: Exception) { } }
            return null
        }
    }

    // ── Thermal record ───────────────────────────────────────────────────

    /** Freeze both clocks with each fix. Advancing by the longer interval preserves existing wall
     * expiry and also expires pre-sleep samples when the clock is corrected during suspend. */
    private class ThermalTime(private val wallMs: Long, val elapsedNanos: Long, previous: ThermalTime? = null) {
        val fitMs: Long = previous?.fitAt(wallMs, elapsedNanos) ?: wallMs

        fun fitAt(wall: Long, elapsed: Long): Long =
            fitMs + maxOf(0L, wall - wallMs, elapsed / 1_000_000L - elapsedNanos / 1_000_000L)
    }

    /**
     * The summary's in-memory parts of one drive at one moment (#321): the thermal record (DriveThermalRecord: per-sensor
     * peaks with the limits each part of the drive was judged against) with its climb rates, the fuel trim averages and the
     * pull counts. Immutable: built by the drive's loop (the only writer of what it reads) after each
     * point. Only the frozen climb windows are aged at export or STOP.
     */
    private class SummaryParts(
        val time: ThermalTime,
        val thermalJson: (Long) -> String?, val trims: FuelTrimAccumulator.Result, val pullCount: Int, val knockPullCount: Int,
    ) {
        companion object {
            fun of(run: DriveRun, time: ThermalTime): SummaryParts {
                val encode = run.thermal.snapshot()
                val slopes = DriveThermalSensor.entries.mapNotNull { s ->
                    run.thermalPredictor.historySlope(s.key, time.fitMs)?.let { s to it }
                }
                return SummaryParts(time, { at -> encode(slopes.mapNotNull { (s, slope) -> slope(at)?.let { s to it } }.toMap()) },
                    run.fuelTrims.result(), run.pulls.pullCount, run.pulls.knockPullCount)
            }
        }
    }

    /** What [summarize] takes from a recording (STOP or an export during the drive): the live state and the run's parts. */
    private class LiveSummary(
        val state: DriveState, val parts: SummaryParts, val startOilTempC: Double, val startCoolantTempC: Double,
        val endVs: VehicleState, val at: Long, val cutoff: DriveSnapshot.LogCutoff? = null,
        val elapsedAt: Long = parts.time.elapsedNanos, // checkpoints describe the persisted fix
        val room: DriveSnapshot.RoomCutoff? = null,
    )

    // ── Event bookmarks ──────────────────────────────────────────────────

    /**
     * The moment an observer's note refers to: taken when the driver asks for the note (the long-press on MARK), used
     * when its text is saved. The note's time, place and vehicle readings are this moment's, not the save's.
     */
    class NoteMark internal constructor(
        internal val driveId: Long, val atMs: Long, internal val elapsedNanos: Long,
        internal val location: Location?, internal val vs: VehicleState,
        internal val motion: PointGap.Motion,
    )

    /** The mark for a note asked for now; null when no drive is recording. */
    @Synchronized fun markNow(): NoteMark? {
        val state = _driveState.value
        if (!state.isRecording || state.driveId <= 0L) return null
        val capture = captureTrip()
        val now = clock()
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val location = if (linkPending) null else CarPosition.recorded(state, now)
        return NoteMark(state.driveId, now, elapsed, location, capture.frame, capture.motion(state, now, elapsed))
    }

    /**
     * Records an observer's note ([com.openrs.dash.data.ObserverNote]) while a drive is recording: a session event on
     * the diagnostic timeline, always, and a GPS-tagged bookmark row with vehicle state when a location was known.
     * Everything is stamped with [at] — by default now (a tap on MARK); a note typed in the form passes the mark taken
     * when the form opened. No-op without a mark, or when its drive is no longer the one recording.
     */
    fun addBookmark(label: String = "", at: NoteMark? = markNow()) {
        val owner = run
        val state = _driveState.value
        if (at == null || !state.isRecording || state.driveId != at.driveId || owner.driveId != at.driveId) return
        val note = com.openrs.dash.data.ObserverNote.clean(label)
        val loc = at.location
        DiagnosticLogger.eventAt(com.openrs.dash.data.ObserverNote.EVENT,
            com.openrs.dash.data.ObserverNote.eventText(note, placed = loc != null), at.atMs)
        if (loc == null) return
        val vs = at.vs
        scope.launch(Dispatchers.IO) {
            try {
                val rowId = dao.insertBookmark(
                    DriveBookmarkEntity(
                        driveId = at.driveId,
                        timestamp = at.atMs,
                        lat = loc.latitude,
                        lng = loc.longitude,
                        label = note,
                        speedKph = at.motion.speedKph ?: DrivePointEntity.NO_SPEED,
                        rpm = at.motion.rpm?.toInt() ?: -1,
                        // Not shown or exported (#207): bookmarks have no source column, so a value couldn't be named
                        boostPsi = com.openrs.dash.data.BoostSession.read(vs, at.atMs, at.elapsedNanos).psi ?: 0.0
                    )
                )
                owner.lastBookmark.accumulateAndGet(rowId, ::maxOf)
                Log.d(TAG, "Bookmark added at (${loc.latitude}, ${loc.longitude})")
            } catch (e: Exception) {
                Log.w(TAG, "Bookmark insert failed", e)
            }
        }
    }

    companion object {
        private const val TAG = "DriveRecorder"

        private const val LAP_TAG = "LapTimer"

        /** Street name, else locality, else admin area of the first result; null when there is none. */
        @Suppress("DEPRECATION")
        private fun platformGeocoder(context: Context): (Double, Double) -> String? = { lat, lng ->
            Geocoder(context).getFromLocation(lat, lng, 1)?.firstOrNull()?.let { addr ->
                addr.thoroughfare ?: addr.locality ?: addr.subAdminArea ?: addr.adminArea
            }
        }
        private const val WEATHER_REFRESH_MS = 15 * 60_000L
        /** #316: a link pause older than this (from the loss) is not resumed: its drive is saved and a new one starts. */
        const val STALE_LINK_PAUSE_MS = 15 * 60_000L
        /** Points per insert in production (#512): every point, so a process death loses none already recorded. */
        const val POINTS_PER_FLUSH = 1
        /** #512: how often the loop writes the drive's summary to its open row (a drive closed at launch keeps it). */
        const val CHECKPOINT_MS = 10_000L
        /** An orphan's distance joins two stored points only this close (1 Hz fixes; see [closedOrphan], #262). */
        private const val ORPHAN_SEGMENT_MAX_GAP_MS = 2_000L
        private const val MAX_RECENT_POINTS = 3600  // ~1 hour of points for live polyline
    }
}

/** One snapshot for the point, thermal tracker, rates, averages, peaks and summary endpoints.
 * Preserve live values separately for warnings. Room and CSV already understand these absent values. */
internal fun VehicleState.forRecording(now: Long, elapsedNow: Long? = null): VehicleState {
    fun current(value: Double, tag: String) =
        if (tempAvail(value, tag, now, elapsedNow) == TempAvail.AVAILABLE) value else -99.0
    return copy(
        oilTempC = if (recordOil) current(oilTempC, "oilTempC") else -99.0,
        coolantTempC = if (recordCoolant) current(coolantTempC, "coolantTempC") else -99.0,
        intakeTempC = current(intakeTempC, "intakeTempC"),
        ambientTempC = ambientForHistory(now, elapsedNow),
        ptuTempC = current(ptuTempC, "ptuTempC"),
        rduTempC = current(rduTempC, "rduTempC"),
        fuelLevelPct = PointGap.liveFuel(this, now, elapsedNow) ?: -1.0
    )
}

/** Room uses -1 for missing nonnegative readings and -99 for missing temperatures. */
internal fun VehicleState.sessionSnapshot(sid: Long, now: Long, elapsedNow: Long? = null): com.openrs.dash.data.SnapshotEntity? {
    if (!isConnected) return null
    val saved = forRecording(now, elapsedNow)
    return com.openrs.dash.data.SnapshotEntity(
        sessionId = sid, timestamp = now,
        rpm = rpmForHistory(now, elapsedNow) ?: -1.0,
        speedKph = DriveState.freshSpeedKph(this, now, elapsedNow) ?: DrivePointEntity.NO_SPEED,
        boostKpa = if (boostSupported && com.openrs.dash.data.BoostRule.canGaugeKpa(this, now, elapsedNow) != null)
            boostKpa else -1.0,
        oilTempC = saved.oilTempC, coolantTempC = saved.coolantTempC,
        throttlePct = PointGap.liveThrottle(this, now) ?: -1.0
    )
}

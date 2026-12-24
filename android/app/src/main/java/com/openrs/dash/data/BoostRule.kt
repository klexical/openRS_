package com.openrs.dash.data

import com.openrs.dash.can.PcmPollSchedule
import com.openrs.dash.can.PcmRequestLedger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The pressure measurements the app has shown as boost (#207). Today one is shown and recorded — [MANIFOLD]; the other two
 * stay as names of what older drives recorded, and as raw readings for the diagnostic report:
 *  - [MANIFOLD] — boost as an analog boost / vacuum gauge reads it: manifold pressure against outside air. Above zero it
 *    is HS-CAN 0x0F8 byte 5 (the car's own boost broadcast, 1 kPa per bit, ~50 Hz, up to 255 kPa); that byte reads 0 at
 *    or below outside air, so below zero it is PCM DID 0xF40B (manifold absolute pressure, 1 kPa per bit) − measured baro.
 *    Labelled BOOST. Owner's decision ("Boost and vacuum"): the export evidence is in the issue this rule closes.
 *  - [CAN_0F8] — byte 5 on its own, as drives recorded under policy rc7-boost-v3 stored it when TIP wasn't fresh. BOOST.
 *  - [TIP_033E] — PCM DID 0x033E throttle inlet pressure − measured baro: the pressure before the throttle plate, far above
 *    manifold pressure at part throttle. Recorded under rc7-boost-v3; still polled for the boost sweep (target vs
 *    actual) and stored per point as `tipActualKpa`, never shown as boost. TIP.
 */
enum class BoostSource(val label: String) {
    CAN_0F8("BOOST"), TIP_033E("TIP"), MANIFOLD("BOOST"), NONE("BOOST");

    companion object {
        /** A stored source name back; null / unknown = recorded before the rule (no provenance). */
        fun parse(name: String?): BoostSource? = entries.firstOrNull { it.name == name }
    }
}

/** One boost reading: gauge kPa (relative to ambient) from [source], or none ([gaugeKpa] null, source [BoostSource.NONE]). */
data class BoostReading(val source: BoostSource, val gaugeKpa: Double?) {
    val available: Boolean get() = gaugeKpa != null
    val psi: Double? get() = gaugeKpa?.let { it * KPA_TO_PSI }
    /** In the absolute-vs-standard-atmosphere form `UserPrefs.displayBoost` expects (it subtracts 101.325 again). */
    val displayKpa: Double? get() = gaugeKpa?.let { it + STD_ATM_KPA }

    companion object {
        const val STD_ATM_KPA = 101.325
        const val KPA_TO_PSI = 0.14503773
        val NONE = BoostReading(BoostSource.NONE, null)
    }
}

/**
 * The boost rule ([POLICY]) — one function for every consumer (DRIVE, HUD, Custom Dashboard, TRIP, recorder, peaks, knock
 * events, perf runs, diagnostics). Boost is manifold pressure against outside air, as an analog boost / vacuum gauge reads
 * it ([BoostSource.MANIFOLD]):
 *  1. CAN 0x0F8 byte 5 while its last receipt (freshness stamp `boostKpa`) is ≤ [CAN_FRESH_MS] old — no fresh frame, no
 *     reading ("—"; recorded as source NONE);
 *  2. byte 5 above 0 → that value (boost);
 *  3. byte 5 at 0 (the byte has no vacuum) → MAP 0xF40B − measured baro when MAP was decoded ≤ [MAP_FRESH_MS] ago, baro
 *     was received within [LINK_FRESH_MS] (0x090, 60–115 kPa) and the result is below 0 (vacuum); otherwise 0.
 * Only recordings and peaks require a repeated extreme CAN reading (#251). TIP is never shown as boost. Freshness is judged
 * against a wall clock [nowMs] that keeps running when CAN stalls, never against `lastUpdate`. Never received = not
 * available: the 0x0F8 default (101.325) never reaches a gauge or a peak.
 */
object BoostRule {
    /** Stored on each drive recorded under this rule; older drives keep the policy they were recorded under. */
    const val POLICY = "boost-v4-manifold"
    /** The policy before this one: TIP − baro first, then CAN 0x0F8 (#207, #357, #736). */
    const val POLICY_TIP_FIRST = "rc7-boost-v3"
    const val CAN_FRESH_MS = 3_000L
    /**
     * TIP counts as fresh for two recording batches plus the slot a missed request holds on a link whose writes report
     * sent: 2 × 1.5 s + 0.3 s = 3.3 s (#357, #736). TIP is no longer boost; the limit stays for [tipGaugeKpa], which the
     * diagnostic report and the session's TIP peak read.
     */
    val TIP_FRESH_MS: Long = 2 * PcmPollSchedule.recordingBatchMs() + PcmRequestLedger.REPLY_WINDOW_MS
    /**
     * MAP 0xF40B is asked once per batch whenever the PCM is polled ([MapF40b.pollActive]); fresh for two batches plus a
     * missed request's slot, as TIP (3.3 s): one lost MAP reply never blanks the vacuum side.
     */
    val MAP_FRESH_MS: Long = TIP_FRESH_MS
    /**
     * MAP 0xF40B is whole kPa and baro 0x090 half kPa, so MAP − baro is off by up to 0.75 kPa from rounding alone: a
     * difference within one MAP step (1 kPa) is no vacuum, and reads 0 (engine off, MAP at outside air).
     */
    const val VACUUM_DEADBAND_KPA = 1.0
    const val LINK_FRESH_MS = 2_000L
    const val ENGINE_RUNNING_RPM = 400.0

    // 0x090 always decodes RPM and baro together. Use that frame's receipt, never the last
    // unrelated traffic or a change in pressure (a constant pressure may still be current).
    fun baroKpa(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): Double? =
        vs.barometricPressure.takeIf { kpa ->
            vs.isConnected && kpa in 60.0..115.0 && vs.rpmAgeMs(nowMs, elapsedNow)?.let { it in 0L..LINK_FRESH_MS } == true
        }

    /** Fresh CAN 0x0F8 gauge kPa (byte 5), or null (never received / stale). */
    fun canGaugeKpa(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): Double? {
        if (!vs.isConnected) return null
        val age = vs.fieldAgeMs(CAN_TAG, nowMs, elapsedNow) ?: return null
        if (age !in 0L..CAN_FRESH_MS) return null
        return vs.boostKpa - BoostReading.STD_ATM_KPA
    }

    /** Fresh MAP 0xF40B − measured baro (kPa, negative = vacuum), or null (no MAP decode ≤ [MAP_FRESH_MS] old, no baro). */
    fun mapGaugeKpa(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): Double? {
        val age = vs.fieldAgeMs(MapF40b.TAG, nowMs, elapsedNow) ?: return null
        if (age !in 0L..MAP_FRESH_MS) return null
        val map = MapF40b.kpa(vs) ?: return null
        val baro = baroKpa(vs, nowMs, elapsedNow) ?: return null
        return map - baro
    }

    /** Boost as a boost / vacuum gauge reads it (the rule above), kPa; null when CAN 0x0F8 isn't fresh. */
    fun manifoldGaugeKpa(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): Double? {
        val can = canGaugeKpa(vs, nowMs, elapsedNow) ?: return null
        if (can > 0.0) return can
        return mapGaugeKpa(vs, nowMs, elapsedNow)?.takeIf { it < -VACUUM_DEADBAND_KPA } ?: 0.0
    }

    /**
     * A queued TIP is eligible for a sweep or peak only with a matching 0x090 at receipt.
     * Use the reply's clock for the pair and the consumer's clock only for the reply age.
     * Simulated feeds have wall stamps only.
     */
    internal fun tipSampleTime(vs: VehicleState, nowMs: Long, elapsedNow: Long?): Long? {
        val at = vs.fieldLastUpdateMs[TIP_TAG] ?: return null
        if (nowMs - at !in 0L..TIP_FRESH_MS) return null
        val r = vs.controlReceipts
        val received = r.obdElapsedNanos
        if (received != null && (elapsedNow == null || elapsedNow - received !in 0L..TIP_FRESH_MS * 1_000_000L)) return null
        if (r.rpmElapsedNanos != null && received == null) return null
        if (r.rpmReceiptNanos != null && r.obdNanos != null &&
            r.obdNanos - r.rpmReceiptNanos !in 0L..LINK_FRESH_MS * 1_000_000L) return null
        return at.takeIf { vs.rpmForHistory(at, received) != null }
    }

    /** Fresh TIP − measured baro (pressure before the throttle; diagnostics only), or null (stale, engine off, no baro). */
    fun tipGaugeKpa(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): Double? {
        val age = vs.fieldAgeMs(TIP_TAG, nowMs, elapsedNow) ?: return null
        if (age !in 0L..TIP_FRESH_MS) return null
        return tipRelativeToBaro(vs, nowMs, elapsedNow)
    }

    /** A queued reply carries this TIP in the parser snapshot and the previous TIP in the merged field clock. */
    internal fun tipAtReceipt(vs: VehicleState, nowMs: Long, elapsedNow: Long?): Double? {
        val at = tipSampleTime(vs, nowMs, elapsedNow) ?: return null
        return tipRelativeToBaro(vs, at, vs.controlReceipts.obdElapsedNanos)
    }

    private fun tipRelativeToBaro(vs: VehicleState, nowMs: Long, elapsedNow: Long?): Double? {
        if (vs.rpm <= ENGINE_RUNNING_RPM || vs.tipActualKpa <= 50.0) return null
        val baro = baroKpa(vs, nowMs, elapsedNow) ?: return null
        return vs.tipActualKpa - baro
    }

    /** The live gauge always shows a current frame, including an unconfirmed extreme. */
    fun gauge(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): BoostReading =
        manifoldGaugeKpa(vs, nowMs, elapsedNow)?.let { BoostReading(BoostSource.MANIFOLD, it) } ?: BoostReading.NONE

    /** History, knock events and performance timing use a gap until the second extreme frame. */
    fun read(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): BoostReading =
        if (vs.boostSupported) gauge(vs, nowMs, elapsedNow) else BoostReading.NONE

    /**
     * A recorded drive's boost peak after reading [r] (DriveRecorder): the new (psi, source), or null when [r] doesn't
     * set one. A NONE reading never does; the peak keeps the source of the reading that set it.
     */
    fun nextDrivePeak(peakPsi: Double, peakSource: BoostSource?, r: BoostReading): Pair<Double, BoostSource>? {
        val psi = r.psi ?: return null
        return if (peakSource == null || psi > peakPsi) psi to r.source else null
    }

    /** Any absolute pressure (e.g. TIP desired) relative to measured baro; null without baro. */
    fun gaugeVsBaro(vs: VehicleState, absKpa: Double, nowMs: Long): Double? = baroKpa(vs, nowMs)?.let { absKpa - it }

    const val CAN_TAG = "boostKpa"
    const val TIP_TAG = "tipActualKpa"
}

/**
 * Session state of the boost rule (#207), app-level like [KnockSessionLog]; reset on every new connection, session
 * reset and demo change: the peak of each measurement (gauge kPa, whenever it is fresh), so a caption shows the peak
 * of the source it names — never one another source produced. Source changes of the reading ([read]: MANIFOLD or none)
 * are logged as "recorded source A → B" (BOOST_SOURCE, at most one line per
 * [LOG_INTERVAL_MS], with the count of changes in between). Never persisted.
 */
object BoostSession {
    const val LOG_INTERVAL_MS = 10_000L

    private var shown: BoostSource? = null
    private var lastLogMs: Long? = null
    private var unlogged = 0

    private val _peaks = MutableStateFlow<Map<BoostSource, Double>>(emptyMap())
    /** Session peak gauge kPa per source (no entry = that source gave no reading). */
    val peaks: StateFlow<Map<BoostSource, Double>> = _peaks.asStateFlow()

    /** Event sink (DiagnosticLogger.event in the app; tests capture). */
    @Volatile var log: (String) -> Unit = {}

    fun read(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): BoostReading = BoostRule.read(vs, nowMs, elapsedNow)

    /** The live gauge before the #251 history check. */
    fun gauge(vs: VehicleState, nowMs: Long): BoostReading = BoostRule.gauge(vs, nowMs)

    /** Peak gauge kPa for [source] this session, or null. */
    fun peakKpa(source: BoostSource): Double? = _peaks.value[source]

    /** Feed every live state (CAN frame side effects, OBD merges, demo ticks). Returns the recordable reading for performance timing. */
    @Synchronized fun onState(
        vs: VehicleState, nowMs: Long, canPeak: Boolean = true, tipPeak: Boolean = true,
        mapPeak: Boolean = false, tipContext: VehicleState = vs, elapsedNow: Long? = null
    ): BoostReading {
        // Each measurement's own peak, whenever it is fresh — whichever one the gauge shows
        val can = BoostRule.canGaugeKpa(vs, nowMs, elapsedNow)
        val tip = BoostRule.tipGaugeKpa(vs, nowMs, elapsedNow)
        if (canPeak && vs.boostSupported) peak(BoostSource.CAN_0F8, can)
        if (tipPeak) peak(BoostSource.TIP_033E, BoostRule.tipAtReceipt(tipContext, nowMs, elapsedNow))
        val r = read(vs, nowMs, elapsedNow)
        // A new MAP can change vacuum only while a current zero CAN reading supports it.
        // Clearing peaks also clears the evidence of a post-reset 0x0F8.
        if (canPeak || (mapPeak && can == 0.0 && peakKpa(BoostSource.CAN_0F8) != null)) {
            peak(BoostSource.MANIFOLD, r.gaugeKpa)
        }
        noteSource(r.source, can, tip, nowMs)
        return r
    }

    private fun noteSource(source: BoostSource, can: Double?, tip: Double?, nowMs: Long) {
        val previous = shown
        if (source == previous) return
        shown = source
        if (previous == null) return                                    // first reading of the session
        if (lastLogMs?.let { nowMs - it < LOG_INTERVAL_MS } == true) { unlogged++; return }
        fun kpa(v: Double?) = v?.let { "%.1f kPa".format(java.util.Locale.ROOT, it) } ?: "not fresh"
        // The reading's source (read(): MANIFOLD, or none when CAN 0x0F8 isn't fresh)
        log("recorded source ${previous.name} → ${source.name} (TIP ${kpa(tip)}, CAN 0x0F8 ${kpa(can)})" +
            (if (unlogged > 0) " · $unlogged earlier change(s) not logged" else ""))
        lastLogMs = nowMs; unlogged = 0
    }

    private fun peak(source: BoostSource, g: Double?) {
        if (g == null) return
        val cur = _peaks.value[source]
        if (cur == null || g > cur) _peaks.value = _peaks.value + (source to g)
    }

    /** PEAK reset (header long-press etc.). */
    @Synchronized fun resetPeaks() { _peaks.value = emptyMap() }

    @Synchronized fun reset() {
        shown = null; lastLogMs = null; unlogged = 0
        _peaks.value = emptyMap()
    }
}

/**
 * What a stored boost value is (#207) — for every reader of recorded drives (TRIP, exports): a reading with its source,
 * a value recorded before sources were stored (legacy: shown as recorded, "source not recorded", never given today's
 * source), or no reading. A genuine 0 from a source is a reading; "no reading" is never shown as 0.
 */
sealed interface StoredBoost {
    data class Reading(val psi: Double, val source: BoostSource) : StoredBoost
    data class Legacy(val psi: Double) : StoredBoost
    data object Unavailable : StoredBoost

    val psiOrNull: Double? get() = when (this) { is Reading -> psi; is Legacy -> psi; Unavailable -> null }
    /** TIP / BOOST (CAN 0x0F8) / BOOST for legacy values. */
    val label: String get() = when (this) { is Reading -> source.label; is Legacy -> "BOOST"; Unavailable -> "BOOST" }
    /** Readings of one kind: same source, or both legacy. */
    fun sameKind(other: StoredBoost): Boolean = when (this) {
        is Reading -> other is Reading && other.source == source
        is Legacy -> other is Legacy
        Unavailable -> false
    }

    companion object {
        /** A drive's peak. Drives recorded under a boost policy store the peak's source (none = no reading); older
         *  drives keep their value as recorded — 0 there meant no reading too, so only a positive value is shown. */
        fun drivePeak(d: DriveEntity): StoredBoost = when {
            d.boostPolicy == null -> if (d.peakBoostPsi > 0) Legacy(d.peakBoostPsi) else Unavailable
            else -> BoostSource.parse(d.peakBoostSource)?.takeIf { it != BoostSource.NONE }
                ?.let { Reading(d.peakBoostPsi, it) } ?: Unavailable
        }

        /** A recorded point: CAN / TIP = reading, "NONE" = no reading, no source column value = legacy, as recorded. */
        fun point(p: DrivePointEntity): StoredBoost = when (val s = p.boostSource) {
            null -> Legacy(p.boostPsi)
            else -> BoostSource.parse(s)?.takeIf { it != BoostSource.NONE }?.let { Reading(p.boostPsi, it) } ?: Unavailable
        }

        /**
         * The PEAK trend over [drives] (oldest first): the latest drive's kind of peak and the peaks of every drive of
         * that kind (same source, or all from before sources were stored) — drives without a reading are left out,
         * never plotted as 0. Null when the latest drive has no peak.
         */
        fun peakTrend(drives: List<DriveEntity>): Pair<StoredBoost, List<Double>>? {
            val latest = drives.lastOrNull()?.let { drivePeak(it) }?.takeIf { it != Unavailable } ?: return null
            return latest to drives.map { drivePeak(it) }.filter { it.sameKind(latest) }.map { it.psiOrNull!! }
        }

        /**
         * The one source a single-scale view of a drive's points uses (map colouring, third-party track files that
         * have one boost column): the source of the drive's highest reading — the drive peak's source. Null when
         * the points are legacy or have no reading. Points of any other source are left out, never merged in.
         */
        fun primarySource(points: List<DrivePointEntity>): BoostSource? =
            points.mapNotNull { point(it) as? Reading }.maxByOrNull { it.psi }?.source
    }
}

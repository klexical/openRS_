package com.openrs.dash.data

import kotlin.math.abs

/**
 * Rolling-window temperature predictor for time-to-critical extrapolation.
 *
 * The live forecast uses up to 120 s of observations, the current direction and
 * the operating floor. The recorder's [slopeCPerMin] remains the descriptive
 * least-squares slope over its full window. All arithmetic is in °C and °C/min.
 */
class ThermalPredictor(
    private val windowMs: Long = 120_000L,
    private val minSamples: Int = 10,
    private val minSpanMs: Long = 0L,
    private val polled: Boolean = false
) {

    data class SensorPrediction(
        val sensorLabel: String,
        val currentC: Double,
        val climbRateCPerMin: Double,
        val timeToCriticalMin: Double?,
        val critThresholdC: Double
    ) {
        /** Already at/over the threshold — a current warning, not a prediction. */
        val reached: Boolean get() = currentC >= critThresholdC

        /** Use the unrounded ETA. When a converted threshold loses precision
         * in the subtraction, resolve equality in degrees at the horizon.
         * Allow two representable steps for conversion and projection. */
        internal fun withinHorizon(minutes: Double): Boolean {
            val eta = timeToCriticalMin ?: return false
            if (eta <= minutes) return true
            if (minutes <= 0.0 || !eta.isFinite()) return false
            val projectedC = currentC + climbRateCPerMin * minutes
            return abs(critThresholdC - projectedC) <= 2 * Math.ulp(critThresholdC)
        }
    }

    enum class ClimbTrend {
        RISING, COOLING, STABLE;

        companion object {
            fun fromRate(slope: Double): ClimbTrend = when {
                slope > 0.5 -> RISING
                slope < -0.5 -> COOLING
                else -> STABLE
            }
        }
    }

    private val windows = mutableMapOf<String, ArrayDeque<Pair<Long, Double>>>()
    private data class StepLimit(val rate: Double, val atMs: Long, val firstMs: Long = atMs)

    private data class PriorPace(val shown: Double, val corrected: Double?)
    private data class Plateau(val sinceMs: Long, val byMs: Long)

    // Preserve the ceiling across the sliding window. Dropping older points can
    // otherwise turn repeated reports of the same temperature into a faster ETA.
    private class Level(
        var highC: Double,
        var ceiling: Double? = null,
        var repeatRate: Double? = null,
        var baselineC: Double = Double.NEGATIVE_INFINITY,
        var crossingRate: Double? = null,
        var stepLimit: StepLimit? = null,
        val correctedLimit: StepLimit? = null,
        var priorPace: PriorPace? = null,
        var correctedPace: Double? = null,
        var plateau: Plateau? = null,
        val correctedPlateau: Plateau? = null,
        var correctedCeiling: Double? = null,
        val followsTimedRise: Boolean = false
    ) {
        val timed: Boolean get() = crossingRate != null || correctedPace != null || stepLimit != null
    }
    // Keep the preceding level only to classify the first in-window
    // crossing. Never include its value or time in a fit.
    private class WindowStart(
        var precedingC: Double? = null,
        var precedingHigh: Pair<Long, Double>? = null,
        var skipFirst: Boolean = false,
        var liveFrom: Long = Long.MIN_VALUE
    )
    private val starts = mutableMapOf<String, WindowStart>()
    private val levels = mutableMapOf<String, Level>()
    private val dismissedUntil = mutableMapOf<String, Long>()

    /** Ignore sentinels. Use the sensor's fixed operating floor for live forecasts. */
    fun recordSample(
        label: String,
        timestampMs: Long,
        tempC: Double,
        operatingFloorC: Double = Double.NEGATIVE_INFINITY
    ) {
        if (tempC <= -90.0) return
        val window = windows.getOrPut(label) { ArrayDeque() }
        // A plateau that ended a climb remains its end as the older
        // intervals slide out. Keep the recorder's entire window intact.
        val fit = movement(label, operatingFloorC)
        val level = levels[label]
        // Remember the pace while the supporting intervals are still in the
        // window. A large step cannot set a faster pace as those intervals
        // slide out. Release it on reversal, plateau or fresh evidence.
        // Save the supported pace. The whole fit can be slower than
        // the above-floor fit after earlier disproved highs.
        // A lower reading can have a slower fallback regression as the
        // earliest crossing expires. It cannot set the ceiling on return
        // to an established high. A plateau or reversal still ends the fit.
        val dip = fit != null && fit.rate > 0.0 && level?.crossingRate != null &&
            window.lastOrNull()?.second == level.highC - 1.0
        if (!dip && fit?.fromCrossings == true) level?.crossingRate = forecastRate(label, fit)
        // A steady reading cannot start or strengthen either trend as
        // earlier reports leave the window. Include measured heat holds,
        // where the card uses the direction without a forecast.
        val repeated = window.lastOrNull()?.second == tempC
        val repeatRate = if (repeated) {
            if (fit?.size == window.size) fit.rate else liveRateCPerMin(label) ?: 0.0
        } else null
        // A second observation of the higher level rules out an
        // isolated degree, even with one intervening lower reading.
        if (level != null && tempC == level.highC) {
            level.priorPace = null
            level.correctedCeiling = null
        }
        // Keep the limit through a one-degree wobble, including its return.
        if (window.isEmpty() || level == null || tempC > level.highC || tempC < level.highC - 1.0) {
            fun limitAt(nextC: Double): StepLimit? = when {
                level == null || nextC <= level.highC || fit == null || fit.rate <= 0.0 -> null
                // AWD polls are sparse. A faster pace can be supported by
                // two successive intervals even when each spans many degrees.
                polled && (level.stepLimit != null || nextC > window.last().second + 2.0) ->
                    forecastRate(label, fit)?.takeIf { it > 0.0 }?.let { prior ->
                        pollLimit(window, timestampMs, nextC, prior)?.let { StepLimit(it, timestampMs) }
                    }
                nextC > window.last().second + 2.0 -> {
                    // Keep the first capped jump as the start of timing
                    // through later two-degree advances preceded by dips.
                    val prior = level.stepLimit?.takeIf {
                        !polled && nextC == level.highC + 2.0 && level.crossingRate == null
                    }
                    (level.correctedPace ?: forecastRate(label, fit))
                        ?.takeIf { it > 0.0 }?.let { StepLimit(it, timestampMs, prior?.firstMs ?: timestampMs) }
                }
                // Only a fresh advance can retire a previous jump. An uneven
                // climb may never fit four highs in the window. Once the jump
                // itself is outside it, use the current evidence on its own.
                level.crossingRate == null -> level.stepLimit?.takeIf { it.atMs >= timestampMs - windowMs }
                else -> null
            }
            // Two subsequent reports may disprove this high by one degree.
            // Preserve any older cap, or one still justified by the smaller
            // step. Do not keep a cap introduced by the extra degree alone.
            val limit = limitAt(tempC)
            val corrected = when {
                level == null -> null
                tempC == level.highC + 1.0 -> level.stepLimit
                tempC > level.highC + 1.0 -> limitAt(tempC - 1.0)
                else -> null
            }
            // A one-degree CAN dip still belongs to the established high.
            // If an extra degree follows it, keep the same pace on return.
            val priorPace = if (level != null && tempC == level.highC + 1.0 && fit != null &&
                (!polled || window.last().second == level.highC) &&
                (level.crossingRate != null || level.correctedPace != null)
            ) {
                forecastRate(label, fit)?.takeIf { it > 0.0 }?.let { PriorPace(it, level.correctedPace) }
            } else null
            levels[label] = Level(
                tempC, stepLimit = limit, correctedLimit = corrected, priorPace = priorPace,
                // A fresh high replaces the level, but a correction on the
                // immediately preceding timed rise still counts in the fit.
                followsTimedRise = level?.timed == true && tempC > level.highC && fit != null && fit.rate > 0.0,
                correctedPlateau = level?.plateau?.takeIf { tempC == level.highC + 1.0 },
                correctedCeiling = if (!polled && level != null && tempC == level.highC + 1.0 &&
                    priorPace == null && fit != null
                ) forecastRate(label, fit)?.takeIf { it > 0.0 } else null
            )
        } else if (level.priorPace != null && tempC == level.highC - 1.0 && window.last().second == level.highC) {
            // Returning immediately to a timed level can still support its
            // earlier pace. Do not let the single degree set a new ceiling.
            level.ceiling = level.priorPace?.shown
        } else if (!dip && level.ceiling != 0.0) {
            // Save the preceding fit before sliding the window, even if no UI
            // requested it (e.g. a measured warning was still clearing).
            // Sliding past a wobble or an unsupported step cannot create
            // evidence of a new rise on a repeated reading.
            // The starting temperature and the rate both determine whether
            // a countdown is possible. Losing an old point cannot add gain.
            if (fit != null) level.baselineC = maxOf(level.baselineC, fit.firstC)
            val prior = if (fit != null && level.highC - fit.firstC > 1.0) forecastRate(label, fit) else null
            level.ceiling = prior?.coerceAtLeast(0.0) ?: 0.0
        }
        val boundary = starts.getOrPut(label) { WindowStart() }
        fit?.plateauMs?.let { boundary.liveFrom = it }
        // A one-degree dip and return still belong to the same CAN high.
        // Neither can extend its deadline as older intervals leave the fit.
        // Round up so a fractional millisecond never expires early.
        if (!polled && fit?.peakMs != null && level != null &&
            (tempC == level.highC || tempC == level.highC - 1.0)
        ) {
            val endMs = fit.peakMs + kotlin.math.ceil(fit.timeoutMs).toLong()
            if (endMs < (level.plateau?.byMs ?: Long.MAX_VALUE)) {
                level.plateau = Plateau(fit.peakMs, endMs)
            }
        }
        if (isolatedHigh(window, window.size - 2, tempC)) {
            // An isolated early degree can be disproved once. When the previous
            // change was down from the same high, this is a return to a known
            // level. Keep its ceiling through any number of dips and returns.
            val preceding = (window.size - 3 downTo 0).firstOrNull { window[it].second != tempC }
            // A prior pace marks a new, still unconfirmed advance. It is
            // cleared when a second high establishes the level. Until then,
            // restore the previous level even after earlier isolated highs.
            if (preceding == null || window[preceding].second < tempC ||
                level?.priorPace != null || level?.correctedCeiling != null
            ) {
                levels[label]?.apply {
                    highC = tempC
                    // A disproved extra degree cannot restart the clock.
                    plateau = correctedPlateau
                    // A regression can limit the earlier rate too. Wait for
                    // both lower reports so one dip cannot cancel a new
                    // crossing. Restore a ceiling, never a crossing time.
                    correctedCeiling?.let { ceiling = minOf(ceiling ?: it, it) }
                    correctedCeiling = null
                    crossingRate = priorPace?.shown
                    correctedPace = priorPace?.corrected
                    priorPace = null
                    stepLimit = correctedLimit
                    // Use the window at the first lower report, while both
                    // intervals were still current. The second only confirms
                    // that correction. Keep the displayed pace capped until
                    // a new high, even when the corrected pace is faster.
                    if (!polled && window[window.size - 3].second < tempC) {
                        val supported = movement(label, operatingFloorC, confirmationC = tempC)
                        if (supported?.fromCrossings == true) {
                            correctedPace = forecastRate(label, supported, confirmationC = tempC)
                        }
                    }
                }
            } else if (level?.plateau?.sinceMs == window[window.size - 2].first) {
                // A repeated isolated high can still own a provisional
                // deadline. Keep the ceiling against oscillation, but never
                // expire a later real crossing on that report's clock.
                level.plateau = level.correctedPlateau
            }
        }
        levels[label]?.plateau?.let {
            if (timestampMs >= it.byMs) boundary.liveFrom = maxOf(boundary.liveFrom, it.sinceMs)
        }
        levels[label]?.repeatRate = repeatRate
        window.addLast(timestampMs to tempC)
        trim(window, boundary, timestampMs - windowMs)
    }

    private fun trim(window: ArrayDeque<Pair<Long, Double>>, boundary: WindowStart, cutoff: Long) {
        while (window.isNotEmpty() && window.first().first < cutoff) {
            // A disproved high must neither start the fit nor replace the
            // predecessor of the first corrected crossing as it slides out.
            if (!boundary.skipFirst) {
                val dropped = window.first()
                boundary.precedingC = dropped.second
                // Remember a one-degree dip as such when its return becomes
                // the first sample. A deeper reversal starts a new level.
                val high = boundary.precedingHigh
                if (high == null || high.second != dropped.second + 1.0 || dropped.first - high.first >= windowMs) {
                    boundary.precedingHigh = dropped
                }
            }
            boundary.skipFirst = isolatedHigh(window, 1)
            if (boundary.skipFirst) {
                boundary.liveFrom = maxOf(boundary.liveFrom, window[2].first)
            }
            window.removeFirst()
        }
    }

    // The first large step cannot accelerate a forecast. Two consecutive
    // poll intervals can support the slower of their two rates, still
    // limited by the regression over the available polls.
    private fun pollLimit(
        window: List<Pair<Long, Double>>,
        timeMs: Long,
        currentC: Double,
        prior: Double
    ): Double? {
        val last = window.last()
        val previous = window[window.lastIndex - 1]
        // Older steps have no bearing on a fresh run of ordinary polls.
        // Look at the latest three intervals including the new one.
        val recentJump = (maxOf(1, window.lastIndex - 1)..window.lastIndex).any { i ->
            val from = window[i - 1]
            from.first >= timeMs - windowMs && window[i].second > from.second + 2.0
        }
        if (!recentJump && currentC <= last.second + 2.0) return null
        if (currentC > last.second + 2.0 && last.second <= previous.second + 2.0) {
            // When large and small gains alternate, compare the two most
            // recent two-poll spans. Both jumps must have arrived in
            // this window. The span ending at the prior report can
            // limit the new pace but never supplies the current fit.
            val first = window.getOrNull(window.lastIndex - 2) ?: return prior
            if (previous.first < timeMs - windowMs || previous.second <= first.second + 2.0 ||
                last.second <= previous.second || last.first <= first.first || timeMs <= previous.first
            ) return prior
            val early = (last.second - first.second) * 60_000 / (last.first - first.first)
            val late = (currentC - previous.second) * 60_000 / (timeMs - previous.first)
            return maxOf(prior, minOf(early, late))
        }
        if (last.first <= previous.first || timeMs <= last.first) return prior
        val a = (last.second - previous.second) * 60_000 / (last.first - previous.first)
        val b = (currentC - last.second) * 60_000 / (timeMs - last.first)
        return maxOf(prior, minOf(a, b))
    }

    // A regular alternation of small and large gains puts extra
    // weight on whichever gain happens to be in the middle of a
    // four-poll regression. Time equal two-poll rises instead.
    private fun alternatingRate(samples: List<Pair<Long, Double>>): Double? {
        if (samples.size < 4) return null
        val first = samples[1].second - samples[0].second
        val second = samples[2].second - samples[1].second
        if (first <= 0 || second <= 0 || (first > 2) == (second > 2)) return null
        val rise = first + second
        var longest = 0L
        for (i in 2..samples.lastIndex) {
            if (samples[i].second - samples[i - 2].second != rise) return null
            val span = samples[i].first - samples[i - 2].first
            if (span <= 0) return null
            longest = maxOf(longest, span)
        }
        return rise * 60_000 / longest
    }

    /**
     * A fit describes the 120 s ending at the latest observation. Time passing can
     * retire it, but must never produce a new slope by dropping old points mid-poll.
     */
    internal fun hasEvidence(label: String, nowMs: Long): Boolean {
        val w = windows[label] ?: return false
        return w.size >= minSamples && w[w.size - minSamples].first >= nowMs - windowMs
    }

    /** A stale/invalid reading ends the live series for this sensor only. */
    internal fun forget(label: String) {
        windows.remove(label)
        levels.remove(label)
        starts.remove(label)
    }

    // At a one-degree boundary, two subsequent lower reports can establish
    // that the earlier high was transient. Keep every original measurement.
    private fun isolatedHigh(samples: List<Pair<Long, Double>>, i: Int, confirmationC: Double? = null): Boolean {
        if (i < 1 || i + 1 >= samples.size) return false
        val c = samples[i].second
        val second = samples.getOrNull(i + 2)?.second ?: confirmationC
        return samples[i - 1].second < c &&
            samples[i + 1].second == c - 1.0 && second == c - 1.0
    }

    private data class Fit(
        val firstC: Double,
        val size: Int,
        val rate: Double,
        val plateauMs: Long? = null,
        val fromCrossings: Boolean = false,
        val peakMs: Long? = null,
        val timeoutMs: Double = Double.POSITIVE_INFINITY
    )

    /**
     * Fit the current direction only. A previous climb must not predict more heat on the
     * way back down. A new climb can start below the previous peak. Include the turning
     * point and its level readings so a confirmed change after a steady period still counts.
     */
    private fun movement(
        label: String,
        floorC: Double = Double.NEGATIVE_INFINITY,
        confirmationC: Double? = null
    ): Fit? {
        val w = windows[label] ?: return null
        if (w.size < minSamples || w.last().second < floorC) return null
        var start = w.lastIndex
        var lower = w.last().second
        var upper = lower
        var direction = 0
        // A one-degree oscillation is also consistent with a single quantisation
        // boundary. It must not keep erasing an otherwise sustained approach.
        val level = levels[label]
        val timed = level != null && (level.timed || level.followsTimedRise)
        val boundary = starts[label]
        val since = boundary?.liveFrom ?: Long.MIN_VALUE
        while (start > 0 && w[start - 1].first >= since) {
            val previous = w[start - 1].second
            if (previous < floorC) break
            // A disproved degree followed by a dip below the corrected
            // level is still just a one-degree dip. Keep a true reversal.
            if (!polled && timed && previous == lower + 2 && direction >= 0 &&
                isolatedHigh(w, start - 1, confirmationC)
            ) {
                start--
                continue
            }
            // Check for a reversal first. An older reading can be more than
            // one degree away from both ends of the current movement.
            if (direction > 0 && previous > lower + 1.0) break
            if (direction < 0 && previous < upper - 1.0) break
            if (previous > lower + 1.0) direction = -1
            else if (previous < upper - 1.0) direction = 1
            lower = minOf(lower, previous)
            upper = maxOf(upper, previous)
            start--
        }
        // A lower, out-of-range predecessor can leave a disproved
        // degree as the very first warm reading. Start at the correction.
        if (start > 0 && w[start - 1].second < floorC && isolatedHigh(w, start, confirmationC)) start++
        val atEdge = start == 0 || (start == 1 && boundary?.skipFirst == true)
        if (w.size - start < minSamples) return null
        val samples = w.subList(start, w.size)
        // Whole-degree reports within one degree can be a single boundary.
        // Keep fractional inputs (e.g. simulated sensors) at their own resolution.
        if (direction == 0 && samples.all { it.second % 1.0 == 0.0 }) {
            if (samples.last().first - samples.first().first < minSpanMs) return null
            // Mark a first degree that stopped progressing while it is
            // still the current level. A later fit must not retrospectively
            // shorten this interval as its baseline leaves the window.
            val first = samples.first()
            val rest = if (upper == first.second + 1.0 && upper == samples.last().second) {
                val index = samples.indices.first {
                    samples[it].second == upper && !isolatedHigh(samples, it, confirmationC)
                }
                val high = samples[index].first
                high.takeIf { samples.last().first - it >= maxOf(10_000L, 2 * (it - first.first)) }
            } else null
            return Fit(first.second, samples.size, 0.0, rest)
        }
        if (direction == 0) direction = if (w.last().second < w[start].second) -1 else 1
        // A plateau can trim the fit before the previous report
        // expires. In either case time this crossing only when
        // both readings were on the operating side of the floor.
        val before = when {
            atEdge -> boundary?.precedingC
            isolatedHigh(w, start - 1, confirmationC) -> w[start - 2].second
            else -> w[start - 1].second
        }
        val high = boundary?.precedingHigh?.takeIf {
            atEdge && direction > 0 && samples.first().first - it.first <= windowMs
        }
        val firstC = samples.first().second
        val startsOnRise = high?.second != firstC && before != null && before >= floorC && before < firstC
        // A window can open during the dip itself. Keep those observations
        // in the regression, but do not count the return as an advance.
        var firstPeak = 0
        if (high != null && firstC == high.second - 1.0) {
            val next = samples.indexOfFirst { it.second != firstC }
            if (next > 0 && samples[next].second == high.second && samples[next].first - high.first <= windowMs) {
                firstPeak = next
            }
        }
        val leg = fit(samples, direction, level, startsOnRise, firstPeak, confirmationC) ?: return null
        val prior = level?.repeatRate ?: return leg
        val rate = leg.rate.coerceIn(minOf(prior, 0.0), maxOf(prior, 0.0))
        return if (rate == leg.rate) leg else leg.copy(rate = rate)
    }

    /**
     * One pass over new extremes determines both when a climb ends and which
     * part of the history can support the next one. A dip and return add no
     * crossing. Use the median of three intervals when available so one early
     * step cannot set the pace for the whole climb.
     */
    private fun fit(
        samples: List<Pair<Long, Double>>,
        direction: Int,
        level: Level?,
        startsOnRise: Boolean,
        firstPeak: Int,
        confirmationC: Double?
    ): Fit? {
        // Repeated dips can keep marking new highs as large steps. A
        // later advance outside the first jump's window must stand on
        // its own evidence, even when its intervals are uneven.
        val stepLimit = level?.stepLimit?.takeIf { it.atMs - it.firstMs <= windowMs }?.rate
        var base = 0
        var peak = firstPeak
        var priorPeak = firstPeak
        var timeout = Double.POSITIVE_INFINITY
        val intervals = ArrayDeque<Double>()
        val crossings = ArrayDeque<Pair<Long, Double>>()
        var disproved = 0
        if (startsOnRise && direction > 0) crossings.addLast(samples.first())
        var firstStep = 0
        // Compare against the full mean interval. Even one lost millisecond
        // can change the chosen rate at the warning boundary.
        val resolution = (samples.last().first - samples.first().first).toDouble() /
            (samples.size - 1).coerceAtLeast(1)
        for (i in (firstPeak + 1)..samples.lastIndex) {
            val previous = samples[peak]
            val current = samples[i]
            val gain = direction * (current.second - previous.second)
            if (gain <= 0.0) continue
            if (direction > 0 && isolatedHigh(samples, i, confirmationC)) {
                disproved++
                continue
            }
            val elapsed = current.first - previous.first
            // Climbing plateaus were already marked on arrival. For a
            // descent choose only the current cooling leg for the arrow.
            if (direction < 0 &&
                i - base >= minSamples && samples[i - 1].first - previous.first >= timeout
            ) {
                // The steady period supplies a baseline, not an earlier rate.
                base = peak
                intervals.clear()
                crossings.clear()
            }
            // Limit acceleration using consecutive receipts. For plateau
            // timing measure the advance between highs. A one-degree dip
            // just before a two-degree advance cannot shorten that interval.
            // A larger advance or a polling gap still counts per degree.
            val change = direction * (current.second - samples[i - 1].second)
            val large = direction > 0 && change > 2.0
            val observedStep = gain == 2.0 && i > peak + 1
            val degrees = if (large) change else gain.coerceAtLeast(1.0)
            intervals.addLast(if (observedStep) elapsed.toDouble() else elapsed / degrees)
            if (intervals.size > 3) intervals.removeFirst()
            val pace = if (intervals.size == 3) intervals.sorted()[1] else intervals.last()
            // A short intervening degree can split a regular two-degree
            // advance. Allow at least one more such pair before retiring it.
            timeout = maxOf(10_000.0, 2 * pace)
            if (direction > 0 && observedStep) {
                // After a one-degree dip the three-degree receipt can
                // limit the rate. The measured rise between highs still
                // gets the usual two-sample allowance for the next pair.
                val tolerance = if (large && !polled) 2 * resolution else 0.0
                timeout = maxOf(timeout, elapsed + tolerance)
            }
            if (direction > 0 && gain == 1.0 && previous.second == samples[priorPeak].second + 2.0 &&
                peak > priorPeak + 1
            ) {
                timeout = maxOf(timeout, (previous.first - samples[priorPeak].first).toDouble())
            }
            if (direction > 0 && gain == 1.0 && intervals.size >= 2 &&
                previous.second == samples[priorPeak].second + 1.0
            ) {
                // Before the first measured pair, a return from a lower
                // reading does not give a reliable starting time.
                val steadyStart = intervals.size == 3 ||
                    (priorPeak until peak).all {
                        samples[it].second == samples[priorPeak].second || isolatedHigh(samples, it, confirmationC)
                    }
                if (steadyStart) timeout = maxOf(timeout, (current.first - samples[priorPeak].first).toDouble())
                // The current degree may have arrived early in the next
                // pair. Allow a full preceding pair before declaring it flat.
                crossings.lastOrNull { it.second == previous.second - 2.0 }?.let { start ->
                    timeout = maxOf(timeout, (previous.first - start.first).toDouble())
                }
            }
            priorPeak = peak
            // A large step is not a timed interval, but its endpoint
            // can start a fresh pair of two-degree intervals.
            // Time full two-degree intervals after the initial jump,
            // including ones that end immediately after a one-degree dip.
            val afterJump = observedStep && !polled && level?.stepLimit?.let { it.firstMs < current.first } == true
            if ((large && !afterJump) || (gain != 1.0 && gain != 2.0)) crossings.clear()
            if (crossings.isEmpty()) firstStep = i
            crossings.addLast(current)
            // Two full two-degree intervals may include both intermediate
            // degrees. Keep the fifth high for that comparison only.
            if (crossings.size > 5) crossings.removeFirst()
            peak = i
        }

        val size = samples.size - base
        val first = samples[base]
        val last = samples.last()
        if (size < minSamples || last.first - first.first < minSpanMs) return null
        // Allow the same two observations of tolerance as crossingRate.
        // The latest high may be the intermediate degree of the next pair.
        // A jump clears the earlier crossings. Its rate cap still permits
        // the same timing tolerance for a pair starting at its endpoint.
        if (direction > 0 && !polled) {
            val top = samples[peak]
            for (end in crossings) {
                if (top.second - end.second > 1.0) continue
                val begin = crossings.firstOrNull { it.second == end.second - 2.0 } ?: continue
                val remaining = (end.first - begin.first) - (top.first - end.first)
                timeout = maxOf(timeout, remaining + 2 * resolution)
            }
        }
        if (last.first - samples[peak].first >= timeout) {
            // Expire a climb. Dropping a preceding descent here would make
            // the return to the same temperature look like fresh heating.
            return Fit(first.second, size, 0.0, samples[peak].first.takeIf { direction > 0 })
        }
        val limitedPoll = polled && stepLimit != null
        val alternating = if (polled && direction > 0) alternatingRate(samples) else null
        val timedRate = if (direction > 0 && !limitedPoll && samples.size - firstStep >= minSamples) {
            crossingRate(crossings, resolution, noisy = disproved >= 2)
        } else null
        val rate = when {
            peak == base -> 0.0
            // A single step and a wait cannot establish a rise or a fall.
            peak - base + 1 < minSamples || intervals.size < 2 -> return null
            // A one-degree rebound can be quantisation noise. While above
            // the low, do not claim cooling on a measured warning.
            direction < 0 && last.second > samples[peak].second -> return null
            alternating != null -> minOf(alternating, stepLimit ?: alternating)
            direction > 0 && limitedPoll -> linearSlopeCPerMin(samples)?.coerceAtMost(stepLimit)
            // Keep the pace until another change or a plateau. An older
            // crossing can expire while four others still support a fit.
            direction > 0 && level?.priorPace != null && last.second == level.highC - 1.0 -> level.priorPace?.shown
            // Keep the established rate on a one-degree dip too. A jump
            // after the dip must be limited by that pace, even after the
            // oldest supporting interval leaves the regression window.
            direction > 0 && level?.crossingRate != null && last.second >= level.highC - 1.0 -> level.crossingRate
            timedRate != null -> timedRate
            direction > 0 && stepLimit != null ->
                minOf(stepLimit, linearSlopeCPerMin(crossings) ?: stepLimit)
            else -> linearSlopeCPerMin(samples.subList(base, samples.size))
        } ?: return null
        // A long earlier plateau can outweigh the current reversal in the
        // regression. Do not label a measured warning with the opposite trend.
        if (direction * rate < 0.0) return null
        return Fit(
            first.second, size, rate, fromCrossings = timedRate != null,
            peakMs = samples[peak].first.takeIf { direction > 0 },
            timeoutMs = timeout
        )
    }

    /**
     * Use receipt times of consecutive new highs. If two spans of two
     * degrees agree within the sampling resolution at both ends, average
     * the spans so a short intermediate degree cannot dictate the rate.
     * Four degrees in total, divided by milliseconds and scaled to minutes.
     */
    private fun crossingRate(
        highs: List<Pair<Long, Double>>,
        resolutionMs: Double,
        noisy: Boolean
    ): Double? {
        // The last large step cleared the crossings. Two matching spans
        // after it can set a new pace without counting the step itself.
        // A fourth high may never fit in 120 s on a slower climb.
        if (highs.size < 3) return null
        fun matched(early: Long, late: Long): Double? {
            if (early <= 0 || late <= 0 || abs(early - late) > 2 * resolutionMs) return null
            return 4.0 * 60_000 / (early + late)
        }
        val last = highs.last()
        val middle = highs.lastOrNull { it.second == last.second - 2.0 }
        val first = highs.firstOrNull { it.second == last.second - 4.0 }
        if (first != null && middle != null) {
            matched(middle.first - first.first, last.first - middle.first)?.let { return it }
        }
        if (highs.size < 4) return null
        val recent = highs.subList(highs.size - 4, highs.size)
        // After two or more disproved highs, one new high alone cannot
        // justify a faster pace. Two complete matching intervals above
        // already provide independent timing evidence.
        val limit = if (noisy) linearSlopeCPerMin(highs.subList(0, highs.lastIndex)) else null
        // A degree arriving halfway through the next two-degree
        // interval supports the measured pace of the preceding span.
        if (last.second - recent.first().second == 3.0) {
            val early = recent[2].first - recent[0].first
            val next = last.first - recent[2].first
            val late = last.first - recent[1].first
            val midpointError = abs(early - 2 * next)
            // Prefer the better agreement. A full two-degree span
            // breaks a tie with a single intermediate observation.
            if (early > 0 && next > 0 && midpointError <= 2 * resolutionMs && midpointError < abs(early - late)) {
                val rate = 120_000.0 / early
                return minOf(rate, limit ?: rate)
            }
            matched(early, late)?.let { return it }
        }
        return linearSlopeCPerMin(recent)?.let { minOf(it, limit ?: it) }
    }

    // A rise can start below a previous peak after a cooldown. Repeating the
    // same range for a third time is different: without a higher reading it
    // can keep a ten-second alert active indefinitely on a stationary cycle.
    private fun repeatedRange(window: List<Pair<Long, Double>>, fit: Fit): Boolean {
        val current = window.last().second
        if (current - fit.firstC <= 1.0) return false
        var foundHigh = false
        var returnedLow = false
        for (i in window.lastIndex - fit.size downTo 0) {
            val earlier = window[i].second
            if (earlier >= current) {
                if (returnedLow) return true
                foundHigh = true
            } else if (foundHigh && earlier <= fit.firstC) returnedLow = true
        }
        return false
    }

    // A warm-up bounce cannot support a faster rate than the ongoing climb.
    private fun forecastRate(label: String, warm: Fit, confirmationC: Double? = null): Double? {
        val window = windows[label] ?: return null
        if (warm.rate > 0 && repeatedRange(window, warm)) return 0.0
        val full = if (warm.size == window.size) warm.rate
        else movement(label, confirmationC = confirmationC)?.rate ?: return null
        val pace = minOf(warm.rate, full)
        if (confirmationC != null) return pace
        return minOf(pace, levels[label]?.ceiling ?: pace)
    }

    /** Current direction for the live card. Drive history retains its full-window regression. */
    internal fun liveRateCPerMin(label: String): Double? = movement(label)?.rate

    /**
     * Predict time-to-critical for a sensor.
     *
     * @param operatingFloorC minimum temp before predictions activate (avoids
     *        false alerts during warm-up)
     * @return null below the floor or without enough evidence. A supported fit
     * without a convincing climb has no ETA. Reaching critical is immediate.
     */
    fun predict(
        label: String,
        critThresholdC: Double,
        operatingFloorC: Double
    ): SensorPrediction? {
        val window = windows[label] ?: return null
        val currentC = window.lastOrNull()?.second ?: return null
        if (currentC >= critThresholdC) {
            return SensorPrediction(label, currentC, 0.0, 0.0, critThresholdC)
        }

        val fit = movement(label, operatingFloorC) ?: return null
        val slopeCPerMin = forecastRate(label, fit) ?: return null
        // The RS signals advance in whole degrees. A single quantisation step in a short
        // window cannot establish a rate worth extrapolating all the way to critical.
        val rise = currentC - maxOf(fit.firstC, levels[label]?.baselineC ?: fit.firstC)
        val timeToCrit = if (rise > 1.0 && slopeCPerMin > 0.1) {
            (critThresholdC - currentC) / slopeCPerMin
        } else null

        return SensorPrediction(label, currentC, slopeCPerMin, timeToCrit, critThresholdC)
    }

    /** Classify the current trend for a sensor. */
    fun trend(label: String): ClimbTrend = trendOrNull(label) ?: ClimbTrend.STABLE

    /** Omit the arrow when there is insufficient evidence of the current direction. */
    fun trendOrNull(label: String): ClimbTrend? = liveRateCPerMin(label)?.let(ClimbTrend::fromRate)

    /** Regression slope in °C/min once the window holds [minSamples], else null. */
    fun slopeCPerMin(label: String, nowMs: Long? = null): Double? {
        val window = windows[label] ?: return null
        if (nowMs != null) {
            trim(window, starts.getValue(label), nowMs - windowMs)
            if (window.isEmpty()) {
                // A recorder summary may expire the last sample while GPS and
                // other sensors continue. Drop the associated fit too, so a
                // returning sensor starts with neither a pace nor a baseline.
                forget(label)
                return null
            }
            if (window.last().first > nowMs) return null
        }
        if (window.size < minSamples) return null
        return linearSlopeCPerMin(window, forHistory = true)
    }

    /** Called by the recorder loop. The exporter can age this bounded copy without
     * trimming a live window, changing predictions or touching a later drive. */
    internal fun historySlope(label: String, at: Long): ((Long) -> Double?)? {
        val initial = slopeCPerMin(label, at) ?: return null
        val samples = windows.getValue(label).toList()
        return { now ->
            val cutoff = now - windowMs
            when {
                now < samples.last().first -> null
                cutoff <= samples.first().first -> initial
                else -> samples.dropWhile { it.first < cutoff }.takeIf { it.size >= minSamples }
                    ?.let { linearSlopeCPerMin(it, forHistory = true) }
            }
        }
    }

    /** Snooze alerts for [label] for 2 minutes. */
    fun dismiss(label: String) {
        dismissedUntil[label] = System.currentTimeMillis() + 120_000L
    }

    /** Whether an alert should be shown for this sensor right now. */
    fun shouldAlert(
        label: String,
        critThresholdC: Double,
        operatingFloorC: Double,
        horizonMin: Double = 5.0
    ): Boolean {
        val snoozed = dismissedUntil[label]
        if (snoozed != null && System.currentTimeMillis() < snoozed) return false
        val pred = predict(label, critThresholdC, operatingFloorC) ?: return false
        return pred.withinHorizon(horizonMin)
    }

    /** Clear all data (e.g. on session reset). */
    fun reset() {
        windows.clear()
        levels.clear()
        starts.clear()
        dismissedUntil.clear()
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    /**
     * Least-squares linear regression slope in °C per minute.
     * Keep relative milliseconds through the live calculation and
     * scale before dividing. Rounding an intermediate rate per second
     * can move an exact five-minute forecast outside its horizon.
     * The recorder retains its original calculation in seconds.
     */
    internal fun linearSlopeCPerMin(window: List<Pair<Long, Double>>, forHistory: Boolean = false): Double? {
        val n = window.size
        if (n < 2) return null
        val t0 = window.first().first
        var sumT  = 0.0
        var sumT2 = 0.0
        var sumY  = 0.0
        var sumTY = 0.0
        for ((ms, temp) in window) {
            val t = if (forHistory) (ms - t0) / 1000.0 else (ms - t0).toDouble()
            sumT  += t
            sumT2 += t * t
            sumY  += temp
            sumTY += t * temp
        }
        val denom = n * sumT2 - sumT * sumT
        if (denom == 0.0) return null
        val numerator = n * sumTY - sumT * sumY
        return if (forHistory) numerator / denom * 60.0 else numerator * 60_000.0 / denom
    }
}

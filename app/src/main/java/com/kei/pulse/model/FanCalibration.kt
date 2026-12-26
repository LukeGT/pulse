package com.kei.pulse.model

import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One reading from an autocalibrate sweep: at [percent] duty the fan tach read [rpm]. */
data class FanCalibrationSample(val percent: Int, val rpm: Int)

/**
 * Calibrated low-end linear RPM model (`rpm ≈ slope * percent + intercept`) fitted from the accepted
 * downward sweep points, plus the empirically measured [settleLagMs] for the fan to settle after a duty step.
 * Used for closed-loop RPM-feedback kick-start and runtime stall detection.
 */
@Serializable
data class FanRpmModel(
    val slope: Double,
    val intercept: Double,
    val residualStd: Double,
    val sampleCount: Int,
    val xMean: Double,
    val sxx: Double,
    val settleLagMs: Long = DEFAULT_SETTLE_LAG_MS,
) {
    /** Predicted RPM at [percent] duty, clamped to >= 0. */
    fun expectedRpm(percent: Int): Double = (slope * percent + intercept).coerceAtLeast(0.0)

    /**
     * True if [rpm] is a hard stall (`<= 0`) or falls statistically below the linear curve at [percent]
     * under a one-sided Student's t prediction interval (`p < alpha`, `df = sampleCount - 2`).
     */
    fun isStallOutlier(percent: Int, rpm: Int, alpha: Double = FanCalibration.KNEE_ALPHA): Boolean {
        if (rpm <= 0) return true
        val df = sampleCount - 2
        if (df <= 0 || sxx <= 0.0) return false
        val pred = expectedRpm(percent)
        val sEff = max(residualStd, FanCalibration.TACH_NOISE_FLOOR_RPM)
        val dx = percent.toDouble() - xMean
        val sePred = sEff * sqrt(1.0 + 1.0 / sampleCount + (dx * dx) / sxx)
        val tStat = (pred - rpm) / sePred
        return FanCalibration.studentTSurvival(tStat, df) < alpha
    }

    /** Compute `(predictedRpm, tStat, pVal, df)` for diagnostics, or null if underdetermined. */
    internal fun evaluatePoint(percent: Int, rpm: Int): PointStats? {
        val df = sampleCount - 2
        if (df <= 0 || sxx <= 0.0) return null
        val pred = expectedRpm(percent)
        val sEff = max(residualStd, FanCalibration.TACH_NOISE_FLOOR_RPM)
        val dx = percent.toDouble() - xMean
        val sePred = sEff * sqrt(1.0 + 1.0 / sampleCount + (dx * dx) / sxx)
        val tStat = (pred - rpm) / sePred
        val pVal = FanCalibration.studentTSurvival(tStat, df)
        return PointStats(pred, tStat, pVal, df)
    }

    internal data class PointStats(val pred: Double, val tStat: Double, val pVal: Double, val df: Int)

    companion object {
        const val DEFAULT_SETTLE_LAG_MS = 1_500L
        const val MIN_SETTLE_LAG_MS = 1_200L
        const val MAX_SETTLE_LAG_MS = 4_000L

        /** Fit OLS linear model to [points]; returns null if fewer than 4 points or zero x-variance. */
        fun fit(points: List<FanCalibrationSample>, settleLagMs: Long = DEFAULT_SETTLE_LAG_MS): FanRpmModel? {
            val n = points.size
            if (n < FanCalibration.MIN_REGRESSION_POINTS) return null
            val xMean = points.sumOf { it.percent.toDouble() } / n
            val yMean = points.sumOf { it.rpm.toDouble() } / n
            val sxx = points.sumOf { val dx = it.percent - xMean; dx * dx }
            if (sxx <= 0.0) return null
            val sxy = points.sumOf { (it.percent - xMean) * (it.rpm - yMean) }
            val slope = sxy / sxx
            val intercept = yMean - slope * xMean
            val sse = points.sumOf {
                val r = it.rpm - (intercept + slope * it.percent)
                r * r
            }
            val s = sqrt(sse / (n - 2))
            return FanRpmModel(
                slope = slope,
                intercept = intercept,
                residualStd = s,
                sampleCount = n,
                xMean = xMean,
                sxx = sxx,
                settleLagMs = settleLagMs.coerceIn(MIN_SETTLE_LAG_MS, MAX_SETTLE_LAG_MS),
            )
        }
    }
}

/**
 * Result of an EVGA-style fan autocalibrate. The editor sweeps the duty from low→100% (settling at each
 * step) and records the RPM tach; [fromSweep] reduces those samples to:
 *  - [minSpinPercent] — the lowest duty that actually moves air on THIS unit (below it the fan is stalled),
 *    never below the vendor-safe [FanCurve.MIN_PERCENT] floor, and
 *  - [recommendedCurve] — a sensible temp→% curve anchored to that min-spin (cool) and ramping to 100% at
 *    the thermal trip.
 * Pure so it's unit-tested; the live sweep (writing duty / reading the tach) is the caller's job.
 */
data class FanCalibration(
    val minSpinPercent: Int,
    val maxRpm: Int,
    val comfortPercent: Int,
    val recommendedCurve: FanCurve,
    /** Calibrated minimum duty % to start the fan from a stop (includes [START_MARGIN_PERCENT] safety margin). */
    val minStartPercent: Int? = null,
    /** Calibrated minimum duty % to keep an already-spinning fan running (one step above stall / stall knee). */
    val minSustainPercent: Int? = null,
    /** Diagnostic note when statistical stall-knee rejection stopped the downward sweep early (logged in PulseCal). */
    val stallKneeDetail: String? = null,
    /** Calibrated low-end linear RPM model (null if uncalibrated or < 4 accepted downward points). */
    val rpmModel: FanRpmModel? = null,
) {
    /**
     * What to tell the user. The fan's levels, not its RPM: the sensor is too unreliable to quote. A sweep it read
     * nothing in taught PULSE nothing (the curve is the standard one), and says so.
     */
    fun message(): String =
        when {
            maxRpm <= 0 -> "The fan's sensor gave no reading, so PULSE set its standard curve."
            minStartPercent != null && minSustainPercent != null ->
                "Fan calibrated: starts at $minStartPercent %, sustains down to $minSustainPercent %, $comfortPercent % for everyday play."
            else -> "Fan calibrated: $minSpinPercent % at idle, $comfortPercent % for everyday play."
        }

    companion object {
        /** RPM must reach this fraction of the sweep's max to count the fan as "actually spinning". */
        const val RISE_FRACTION = 0.15f

        /** Safety margin (%) added on top of the first upward spinning step for reliable kick-start. */
        const val START_MARGIN_PERCENT = 2

        /** A "comfortable working RPM" — quiet-but-cooling — is this fraction of the fan's max. The curve holds
         *  at/below the duty that hits it through normal temps, only ramping past it toward full when genuinely
         *  hot. (≈0.6 of the Odin's 14700 RPM max ≈ ~50% duty, near the user's stated comfort level.) */
        const val COMFORT_RPM_FRACTION = 0.6

        /** The curve's quiet/min-spin anchor sits at the measured idle temp, clamped to this sane band. */
        const val IDLE_ANCHOR_MIN = 35
        const val IDLE_ANCHOR_MAX = 55
        private const val DEFAULT_IDLE_ANCHOR = 40
        private const val HOT_KNEE_C = 80 // reach the comfort level by here; ramp toward full above it

        /**
         * Reduce a duty→RPM sweep (and the measured [idleTempC]) to this unit's own calibration:
         *  - [minSpinPercent]: lowest duty that actually moves air,
         *  - [comfortPercent]: the duty at a comfortable working RPM (quiet-but-cooling), and
         *  - [recommendedCurve]: a CONVEX, audibility-balanced curve — quiet at idle, staying at/below comfort
         *    through normal temps, then ramping hard to full only as it nears the 90°C trip — anchored to the
         *    device's real idle temp. Different fans (different RPM ranges) yield different curves (it adapts).
         */
        fun fromSweep(samples: List<FanCalibrationSample>, idleTempC: Int? = null): FanCalibration {
            val sorted = samples.sortedBy { it.percent }
            val maxRpm = sorted.maxOfOrNull { it.rpm } ?: 0
            // No samples, or a tach we can't read (all-zero RPM) → can't characterize; hand back the safe default.
            if (sorted.isEmpty() || maxRpm <= 0) {
                return FanCalibration(FanCurve.MIN_PERCENT, maxRpm.coerceAtLeast(0), 50, FanCurve.DEFAULT)
            }
            val minSpin = (sorted.firstOrNull { it.rpm >= RISE_FRACTION * maxRpm }?.percent ?: sorted.last().percent)
                .coerceIn(FanCurve.MIN_PERCENT, 100)
            val comfort = (sorted.firstOrNull { it.rpm >= COMFORT_RPM_FRACTION * maxRpm }?.percent ?: sorted.last().percent)
                .coerceIn(minSpin, 100)
            val idle = (idleTempC ?: DEFAULT_IDLE_ANCHOR).coerceIn(IDLE_ANCHOR_MIN, IDLE_ANCHOR_MAX)
            return FanCalibration(minSpin, maxRpm, comfort, recommendedCurve(minSpin, comfort, idle))
        }

        /**
         * Reduce a two-way startup/sustain sweep (used when "Allow fan to turn off" is enabled):
         *  - [upSamples]: fine-stepped upward sweep from a stopped fan (low → high) to find [minStartPercent],
         *    taken as the first reliably spinning step (rpm > 0, not an isolated single-step glitch) plus
         *    [START_MARGIN_PERCENT].
         *  - [downSamples]: fine-stepped downward sweep from a spinning fan (high → low) to find [minSustainPercent],
         *    taken as the lowest step that stays spinning (rpm > 0) before the first stall (rpm <= 0).
         *  - [fullSweepSamples]: higher-duty points (e.g. 40..100%) to measure [maxRpm] and [comfortPercent].
         *
         * Returns null [minStartPercent]/[minSustainPercent] and [FanCurve.DEFAULT] if the tach gave no reading.
         */
        fun fromStartupSustainSweep(
            upSamples: List<FanCalibrationSample>,
            downSamples: List<FanCalibrationSample>,
            fullSweepSamples: List<FanCalibrationSample> = emptyList(),
            idleTempC: Int? = null,
            measuredSettleLagMs: Long? = null,
        ): FanCalibration {
            val allHigh = (upSamples + fullSweepSamples).sortedBy { it.percent }
            val maxRpm = (allHigh + downSamples).maxOfOrNull { it.rpm } ?: 0
            if (maxRpm <= 0) {
                return FanCalibration(FanCurve.MIN_PERCENT, 0, 50, FanCurve.DEFAULT)
            }
            val upSorted = upSamples.sortedBy { it.percent }
            // Prefer the first step where RPM > 0 AND the following step (if sampled) also stays > 0, so a
            // single transient tach glitch at a low duty doesn't masquerade as a reliable startup.
            val rawStart = upSorted.indices.firstOrNull { i ->
                upSorted[i].rpm > 0 && (i + 1 >= upSorted.size || upSorted[i + 1].rpm > 0)
            }?.let { upSorted[it].percent }
                ?: upSorted.firstOrNull { it.rpm > 0 }?.percent
                ?: allHigh.firstOrNull { it.rpm > 0 }?.percent
                ?: FanCurve.MIN_PERCENT
            val minStart = (rawStart + START_MARGIN_PERCENT).coerceIn(1, 100)

            // Walk downward from highest to lowest duty: stop at the first hard stall (rpm <= 0) OR when a
            // candidate spinning point falls statistically below the OLS linear trend of the accepted points
            // so far (stall knee, one-sided Student's t p < KNEE_ALPHA).
            val downDesc = downSamples.sortedByDescending { it.percent }
            val accepted = mutableListOf<FanCalibrationSample>()
            var kneeDetail: String? = null
            for (sample in downDesc) {
                if (sample.rpm <= 0) break
                val stats = FanRpmModel.fit(accepted)?.evaluatePoint(sample.percent, sample.rpm)
                if (stats != null && stats.pVal < KNEE_ALPHA) {
                    kneeDetail = String.format(
                        Locale.US,
                        "knee-reject: pct=%d rpm=%d pred=%.0f t=%.2f p=%.6f df=%d",
                        sample.percent, sample.rpm, stats.pred, stats.tStat, stats.pVal, stats.df,
                    )
                    break
                }
                accepted += sample
            }
            val lastSpinning = accepted.lastOrNull()?.percent
            val minSustain = (lastSpinning ?: minStart).coerceIn(1, minStart)
            val settleLag = measuredSettleLagMs ?: FanRpmModel.DEFAULT_SETTLE_LAG_MS
            val rpmModel = FanRpmModel.fit(accepted, settleLag)

            val comfort = (allHigh.firstOrNull { it.rpm >= COMFORT_RPM_FRACTION * maxRpm }?.percent
                ?: allHigh.lastOrNull()?.percent ?: 50)
                .coerceIn(minSustain, 100)
            val idle = (idleTempC ?: DEFAULT_IDLE_ANCHOR).coerceIn(IDLE_ANCHOR_MIN, IDLE_ANCHOR_MAX)
            return FanCalibration(
                minSpinPercent = minSustain,
                maxRpm = maxRpm,
                comfortPercent = comfort,
                recommendedCurve = recommendedCurve(minSustain, comfort, idle, floor = minSustain),
                minStartPercent = minStart,
                minSustainPercent = minSustain,
                stallKneeDetail = kneeDetail,
                rpmModel = rpmModel,
            )
        }

        /** Minimum accepted downward points before running OLS stall-knee detection. */
        internal const val MIN_REGRESSION_POINTS = 4

        /** Half a 300 RPM tach quantization step: prevents division by zero on colinear points. */
        internal const val TACH_NOISE_FLOOR_RPM = 150.0

        /** One-sided Student's t significance level for rejecting a stall-knee point. */
        internal const val KNEE_ALPHA = 0.01

        /**
         * Exact one-sided upper tail `P(T >= t)` for Student's t-distribution with [df] degrees of freedom,
         * computed via the regularized incomplete beta function `0.5 * I_{df / (df + t^2)}(df / 2, 1 / 2)`.
         */
        internal fun studentTSurvival(t: Double, df: Int): Double {
            if (t.isNaN() || df <= 0) return 1.0
            if (t == 0.0) return 0.5
            if (t < 0.0) return 1.0 - studentTSurvival(-t, df)
            val x = df / (df + t * t)
            return 0.5 * regularizedIncompleteBeta(x, df / 2.0, 0.5)
        }

        /** Regularized incomplete beta function `I_x(a, b)` via modified Lentz's continued fraction. */
        private fun regularizedIncompleteBeta(x: Double, a: Double, b: Double): Double {
            if (x <= 0.0) return 0.0
            if (x >= 1.0) return 1.0
            val bt = exp(lnGamma(a + b) - lnGamma(a) - lnGamma(b) + a * ln(x) + b * ln(1.0 - x))
            return if (x < (a + 1.0) / (a + b + 2.0)) {
                bt * betaContinuedFraction(x, a, b) / a
            } else {
                1.0 - bt * betaContinuedFraction(1.0 - x, b, a) / b
            }
        }

        private fun betaContinuedFraction(x: Double, a: Double, b: Double): Double {
            val eps = 1e-13
            val tiny = 1e-30
            val qab = a + b
            val qap = a + 1.0
            val qam = a - 1.0
            var c = 1.0
            var d = 1.0 - qab * x / qap
            if (abs(d) < tiny) d = tiny
            d = 1.0 / d
            var h = d
            for (m in 1..200) {
                val m2 = 2 * m
                var aa = m * (b - m) * x / ((qam + m2) * (a + m2))
                d = 1.0 + aa * d
                if (abs(d) < tiny) d = tiny
                c = 1.0 + aa / c
                if (abs(c) < tiny) c = tiny
                d = 1.0 / d
                h *= d * c
                aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
                d = 1.0 + aa * d
                if (abs(d) < tiny) d = tiny
                c = 1.0 + aa / c
                if (abs(c) < tiny) c = tiny
                d = 1.0 / d
                val del = d * c
                h *= del
                if (abs(del - 1.0) < eps) break
            }
            return h
        }

        /** Lanczos approximation to `ln(Gamma(z))` (g = 7, n = 9) — accurate to ~15 digits for `z > 0`. */
        private fun lnGamma(z: Double): Double {
            val p = doubleArrayOf(
                0.99999999999980993,
                676.5203681218851,
                -1259.1392167224028,
                771.32342877765313,
                -176.61502916214059,
                12.507343278686905,
                -0.13857109526572012,
                9.9843695780195716e-6,
                1.5056327351493116e-7,
            )
            val zm1 = z - 1.0
            var x = p[0]
            for (i in 1 until p.size) x += p[i] / (zm1 + i)
            val t = zm1 + 7.5
            return 0.5 * ln(2.0 * Math.PI) + (zm1 + 0.5) * ln(t) - t + ln(x)
        }

        /**
         * Convex, audibility-balanced curve: quiet ([minSpin]) at idle, easing gently so normal temps stay
         * at/below [comfort] (the quiet-but-cooling level), then ramping hard to full as it nears the trip.
         */
        private fun recommendedCurve(
            minSpin: Int,
            comfort: Int,
            idleAnchor: Int,
            floor: Int = FanCurve.MIN_PERCENT,
        ): FanCurve {
            val trip = FanCurve.THERMAL_OVERRIDE_C
            val span = (HOT_KNEE_C - idleAnchor).coerceAtLeast(1)
            fun easedPct(frac: Double) =
                (minSpin + (comfort - minSpin) * frac).roundToInt().coerceIn(floor, 100)
            return FanCurve(
                listOf(
                    FanCurvePoint(idleAnchor, minSpin),                                  // quiet at idle
                    FanCurvePoint((idleAnchor + span * 0.45).roundToInt(), easedPct(0.30)), // still quiet
                    FanCurvePoint((idleAnchor + span * 0.75).roundToInt(), easedPct(0.62)), // easing up
                    FanCurvePoint(HOT_KNEE_C, comfort),                                  // comfort working max
                    FanCurvePoint((HOT_KNEE_C + trip) / 2, (comfort + 100) / 2),         // ramping for cooling
                    FanCurvePoint(trip, 100),                                            // full at the trip
                ),
            )
        }
    }
}

package com.nuvio.tv.core.dub

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Explains, in Turkish, why a dub cannot be matched with one delay when it runs at another speed
 * than the video (the classic case: a dub made from a 25 fps PAL version of a 23.976 fps film is
 * 4.1% shorter and drifts away more and more). Android-free so it can be unit tested on the JVM.
 *
 * The same number of frames lasts N / fps seconds, so length(dub) / length(video) = fpsVideo / fpsDub.
 */
internal object DubSpeed {

    private class Known(val fpsVideo: Double, val fpsDub: Double) {
        val ratio: Double get() = fpsVideo / fpsDub
    }

    /** The speed differences between PAL (25) and film (23.976 / 24) that show up in real releases. */
    private val KNOWN = listOf(
        Known(23.976, 25.0),
        Known(24.0, 25.0),
        Known(25.0, 23.976),
        Known(25.0, 24.0)
    )

    /**
     * 24 <-> 23.976 fps (0.1%): too small to be told from the lengths, so it is only recognised from a
     * measured slope ([snapRatio]). The app cannot stretch by that little (see [DubStretch.isOn]); the
     * name is only used to say what the drift is.
     */
    private val SLIGHT = listOf(Known(23.976, 24.0), Known(24.0, 23.976))

    /** A measured ratio this close (absolute) to a nominal one is replaced by the nominal one. */
    private const val SNAP_TOL = 0.0003

    /** Lengths closer than this are "the same": a few seconds of extra silence do not mean another speed. */
    private const val SAME_BELOW = 0.003

    /** A length ratio this close (relative) to a known one is called that. */
    private const val MATCH_TOLERANCE = 0.004

    /**
     * A sentence for the toast when the two lengths differ clearly, null when they are alike. The
     * wording is careful: a long dub can also just have an extra part (ads, credits).
     */
    fun explain(dubMs: Long, videoMs: Long): String? {
        if (dubMs <= 0L || videoMs <= 0L) return null
        val ratio = dubMs.toDouble() / videoMs
        if (abs(ratio - 1.0) < SAME_BELOW) return null

        val shorterOrLonger = if (dubMs < videoMs) "kısa" else "uzun"
        val head = "dublaj videodan ${duration(abs(dubMs - videoMs))} $shorterOrLonger (%${percent(abs(ratio - 1.0) * 100)})"
        val known = KNOWN.minByOrNull { abs(ratio - it.ratio) }
            ?.takeIf { abs(ratio - it.ratio) / it.ratio < MATCH_TOLERANCE }
        return if (known != null) {
            "$head: video ${fps(known.fpsVideo)} fps, dublaj ${fps(known.fpsDub)} fps hızında olabilir; " +
                "böyle bir hız farkı tek bir gecikmeyle düzelmez"
        } else {
            "$head: farklı kurgu ya da fazladan giriş/çıkış bölümü olabilir"
        }
    }

    /**
     * The exact ratio (length of the dub / length of the film) when the two lengths differ by one of
     * the [KNOWN] speed changes, else null: a different cut or an extra part is never "stretched".
     * The nominal ratio of the matching pair is returned, not the measured one, which also holds
     * extra silence at the ends.
     */
    fun knownRatio(dubMs: Long, videoMs: Long): Double? {
        if (dubMs <= 0L || videoMs <= 0L) return null
        val ratio = dubMs.toDouble() / videoMs
        if (abs(ratio - 1.0) < SAME_BELOW) return null
        return KNOWN.minByOrNull { abs(ratio - it.ratio) }
            ?.takeIf { abs(ratio - it.ratio) / it.ratio < MATCH_TOLERANCE }
            ?.ratio
    }

    /** True when the two lengths differ clearly (more than [SAME_BELOW]); whether by a known speed change or not. */
    fun lengthsDiffer(dubMs: Long, videoMs: Long): Boolean =
        dubMs > 0L && videoMs > 0L && abs(dubMs.toDouble() / videoMs - 1.0) >= SAME_BELOW

    /** True when [ratio] is one of the nominal PAL <-> film ratios (these can shift the dub by more than 15 s). */
    fun isKnownRatio(ratio: Double): Boolean = KNOWN.any { abs(ratio - it.ratio) < 1e-9 }

    /**
     * The nominal ratios to try one after the other when the lengths said nothing and a wide search
     * found no shift either, the likeliest first: a dub shorter than the film is a faster one (ratio < 1).
     */
    fun trialRatios(dubShorter: Boolean): List<Double> =
        KNOWN.map { it.ratio }.sortedWith(compareBy({ (it < 1.0) != dubShorter }, { it }))

    /** [ratio] replaced by the nominal ratio when it is within [SNAP_TOL] of one; the second value names it, else null. */
    fun snapRatio(ratio: Double): Pair<Double, String?> {
        val nearest = (SLIGHT + KNOWN).minByOrNull { abs(ratio - it.ratio) } ?: return ratio to null
        return if (abs(ratio - nearest.ratio) <= SNAP_TOL) {
            nearest.ratio to "video ${fps(nearest.fpsVideo)} fps, dublaj ${fps(nearest.fpsDub)} fps"
        } else ratio to null
    }

    /**
     * [refinedRatio] snapped to a nominal ratio; null when it is no plausible stretch or the same as [current].
     * After the snap the dub is stretched by exactly 23.976/25 (or 24/25, ...) instead of a value that
     * only differs by measurement noise.
     */
    fun refinedSnapped(current: Double, slope: Double): Double? {
        val raw = refinedRatio(current, slope) ?: return null
        val snapped = snapRatio(raw).first
        return snapped.takeIf { DubStretch.isOn(it) && abs(it - current) > 1e-9 }
    }

    /**
     * A residual slope (ms of lag per ms of film) after a stretch smaller than this is measurement
     * noise: the ratio is good enough and is not touched. (Windows span about half the film; their
     * peaks are accurate to ~120 ms, so the slope itself is only known to ~4e-5.)
     */
    const val REFINE_MIN_SLOPE = 0.0002

    /**
     * A residual slope larger than this after a stretch is not "the wrong one of two close speed
     * pairs" (those differ by ~0.001) but a wrong hypothesis (another cut, an extra part): the
     * stretch is taken back instead of refined.
     */
    const val WRONG_SLOPE = 0.002

    /**
     * The ratio to use instead of [current] when, after stretching by [current], the dub still
     * drifts with [slope]. The lag at film position p is p * (rTrue / rCurrent - 1), so
     * rTrue = rCurrent * (1 + slope). Null when the slope is noise, too big to be a refinement, or
     * the result would not be a plausible stretch.
     */
    fun refinedRatio(current: Double, slope: Double): Double? {
        if (!current.isFinite() || !slope.isFinite()) return null
        if (abs(slope) < REFINE_MIN_SLOPE || abs(slope) > WRONG_SLOPE) return null
        return (current * (1.0 + slope)).takeIf { DubStretch.isOn(it) }
    }

    /** After a stretch: a slope this big means the stretch itself was a wrong guess. */
    fun isWrongHypothesis(slope: Double): Boolean = !slope.isFinite() || abs(slope) > WRONG_SLOPE

    /**
     * After the ratio was refined once: a slope that is still above the noise level means the
     * refinement did not work (the guess behind the stretch was wrong), and the stretch is taken
     * back. Deliberately the same threshold as [REFINE_MIN_SLOPE] (about 5x the measurement error
     * of the slope), so a correct stretch is never undone because of noise.
     */
    fun refinementFailed(slope: Double): Boolean = !slope.isFinite() || abs(slope) >= REFINE_MIN_SLOPE

    /** A hint for a measured slope (ms of lag per ms of film), empty when it matches nothing known. */
    fun slopeHint(slope: Double): String =
        if (abs(abs(slope) - 0.001) < 0.0004) " (24 ↔ 23.976 ya da 30 ↔ 29.97 fps farkına benziyor)" else ""

    private fun fps(x: Double): String =
        if (x == x.roundToInt().toDouble()) x.roundToInt().toString()
        else String.format(Locale.US, "%.3f", x)

    private fun percent(x: Double): String = String.format(Locale.US, "%.1f", x).replace('.', ',')

    private fun duration(ms: Long): String {
        val total = (ms / 1000.0).roundToInt()
        val m = total / 60
        val s = total % 60
        return if (m > 0) "$m dk $s sn" else "$s sn"
    }
}

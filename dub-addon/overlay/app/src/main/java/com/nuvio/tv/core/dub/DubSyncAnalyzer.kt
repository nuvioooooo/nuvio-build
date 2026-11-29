package com.nuvio.tv.core.dub

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Estimates how far a dub is shifted against the original of the same video. Android-free on
 * purpose: it is unit tested on the JVM.
 *
 * Two independent kinds of evidence, both correlated over +-[MAX_LAG] frames (the dub capture is
 * wider than the original one by [MAX_LAG] frames on each side):
 *
 *  - SUBTITLES: the cues of an EMBEDDED subtitle track (locked to the video, unlike downloaded
 *    ones) say when somebody speaks; that is matched with the speech-band loudness of the dub.
 *    Needs no decoding of the original audio, so it also works when that is TrueHD/DTS-HD.
 *    Accuracy is roughly +-150 ms: dubbed lines start and end a little away from the originals.
 *  - MUSIC/EFFECTS: music, impacts and effects are shared by the original and the dub while the
 *    dialogue is not. Loudness onsets in the bass, low-mid and treble bands are matched. Precise
 *    (tens of ms) but it needs the original audio as PCM.
 *
 * Decision ([analyze]) is a CASCADE, not a vote. The subtitles are consulted ONLY when the audio
 * (music/effects) did not give an answer:
 *
 *  1. music/effects conclusive                -> that value (precise); the subtitles are never looked at,
 *     so they can no longer veto a correct audio result
 *  2. music/effects: per-window peaks fit a line (see [fitDrift]): flat -> a result after all,
 *     sloped -> [Result.Drift] (the dub runs at another speed)
 *  3. (only when [subtitleFallback]) subtitles conclusive -> that value, refined by music/effects
 *     inside +-[REFINE_RADIUS] frames when the audio is partly readable and shows a clear peak there
 *  4. subtitles: the same line fit as in 2
 *  5. otherwise rejected and the user adjusts by hand
 *
 * [subtitleFallback] = false is for the controller's loop: while more windows are still coming, the
 * audio is given its chance first. [skipAudio] = true when the original's audio cannot be decoded at
 * all (TrueHD/DTS-HD without a decoder): stage 1 is skipped.
 *
 * "Conclusive" always means: the windows' correlation curves are averaged (the true shift adds up
 * coherently, unrelated peaks cancel), the combined peak stands out from the rest of the curve,
 * AND enough windows show that same shift on their own. A shift that is not constant (different
 * frame rate or cut) fails the second test, so it is reported instead of being "fixed" wrongly.
 */
internal object DubSyncAnalyzer {

    const val FRAME_MS = 10

    /**
     * Largest shift that is searched, in frames (1500 = +-15 s). The dub side of every window must
     * be captured [MAX_LAG] frames earlier and [MAX_LAG] frames longer than the original side, so
     * that every lag is compared over the FULL original window (see [crossCorrelate]).
     */
    const val MAX_LAG = 1500

    /**
     * Wider range (6000 = +-60 s) for the second attempt when +-15 s found nothing: a dub made from a
     * 25 fps version is off by more than 15 s from the start. Every function that takes a `maxLag`
     * uses this value instead of [MAX_LAG] then; the dub capture must be 2 * maxLag longer.
     */
    const val WIDE_MAX_LAG = 6000
    const val MIN_USABLE_FRAMES = 1000

    /** Windows needed before [analyze] can say anything. */
    const val MIN_WINDOWS = 3

    /** A band quieter than this (mean square) is digital silence/dither: it carries no information. */
    private const val MIN_BAND_ENERGY = 1e-8

    private class Tuning(
        val minPsr: Double,
        /** Frames around the peak left out when measuring the noise of the curve. */
        val exclude: Int,
        val supportZ: Double,
        val supportFraction: Double
    )

    // The onset curves are narrow, the subtitle/speech curves are wide: they need a wide exclusion
    // zone, otherwise the shoulders of the peak inflate the noise estimate and hide a correct peak.
    private val ME = Tuning(minPsr = 6.0, exclude = 50, supportZ = 2.0, supportFraction = 0.40)
    private val SUB = Tuning(minPsr = 6.0, exclude = 350, supportZ = 1.5, supportFraction = 0.50)

    /** Bands used for music/effects; the dialogue band (700-3400 Hz) and the full band are left out. */
    private val ME_BANDS = intArrayOf(ProbeCapture.BAND_LOW, ProbeCapture.BAND_LOWMID, ProbeCapture.BAND_HIGH)

    private const val SUB_SMOOTH_SIGMA = 8.0
    private const val SUB_MIN_COVERAGE = 0.08
    private const val SUB_MAX_COVERAGE = 0.92

    private const val REFINE_RADIUS = 30
    private const val REFINE_MIN_Z = 3.0
    private const val REFINE_MIN_SUPPORT = 2

    // Drift: every window's own peak is a point (film position, lag); a line through enough of them
    // says the lag is not constant. Random peaks are spread over the search range, so five of them
    // landing within a few hundred ms of one line by chance is practically impossible. The music
    // stage uses more windows (up to 25) and so asks for five points; the subtitle stage keeps four.
    private const val DRIFT_MIN_POINTS_ME = 5
    private const val DRIFT_MIN_POINTS_SUB = 4
    private const val DRIFT_MIN_SPAN_MS = 120_000.0
    private const val DRIFT_MAX_SLOPE = 0.01
    private const val DRIFT_MIN_TOTAL_MS = 300.0
    private const val DRIFT_MIN_Z_ME = 4.0
    private const val DRIFT_MIN_Z_SUB = 4.5
    private const val DRIFT_TOL_MS_ME = 120.0
    private const val DRIFT_TOL_MS_SUB = 250.0

    // Block mode (long films): one correlation per block instead of an average over windows.
    /** Blocks whose peak is below this z-score are not trusted. */
    const val BLOCK_MIN_Z = 6.0

    /** Blocks within this many ms of the median all show the same constant shift. */
    private const val BLOCK_TOL_MS = 80.0

    /** Blocks within this many ms of a line: a drift (single peaks are only accurate to ~100 ms). */
    private const val BLOCK_FIT_TOL_MS = 150.0

    /** With at least this many blocks a single outlier block (a wrong peak) may be dropped. */
    private const val BLOCK_OUTLIER_MIN_POINTS = 12

    enum class Method(val label: String) {
        MUSIC_EFFECTS("müzik/efekt"),
        MUSIC_EFFECTS_BLOCKS("müzik/efekt, bloklar"),
        SUBTITLES("gömülü altyazı – ses yetersizdi"),
        SUBTITLES_REFINED("gömülü altyazı + müzik/efekt")
    }

    sealed class Result {
        /**
         * [lagMs] > 0: the dub plays [lagMs] later than the original. [precise]: accurate to tens
         * of ms (otherwise about +-150 ms).
         */
        data class Ok(
            val lagMs: Int,
            val method: Method,
            val precise: Boolean,
            val psr: Double,
            val support: Int,
            val windows: Int
        ) : Result()

        /**
         * The lag is not constant: at film position p (ms) the dub plays [offsetMs] + [slope] * p
         * ms later than the original. slope < 0: the dub runs faster than the video and gets ahead
         * (25 fps dub on a 23.976 fps video); slope > 0: it falls behind. A single delay cannot fix
         * this, it needs a speed change of the dub (1 + slope).
         */
        data class Drift(
            val slope: Double,
            val offsetMs: Int,
            val method: Method,
            val inliers: Int,
            val windows: Int
        ) : Result() {
            fun lagAtMs(positionMs: Long): Int = Math.round(offsetMs + slope * positionMs).toInt()
        }

        data class Unreliable(val reason: String) : Result()

        /**
         * Block mode only: the lag is neither constant nor on one line over the film (a cut, a
         * logo, a different edit). [points] are the trusted blocks (film position, lag), sorted by position.
         */
        data class Jump(val points: List<BlockPoint>, val windows: Int) : Result()
    }

    /** One trusted block: its centre on the film (ms), the lag measured there (ms) and its z-score. */
    class BlockPoint(val posMs: Double, val lagMs: Double, val z: Double)

    /**
     * Correlation curves are expensive (FFTs over up to 150 s of dub) and the controller's loop
     * analyses the growing list of windows again after every window; the curve of a window never
     * changes, so it is kept here. One cache per measurement run (it belongs to one [maxLag]).
     */
    class CurveCache(val maxLag: Int) {
        internal val music = java.util.IdentityHashMap<ProbeCapture, DoubleArray?>()
    }

    /** What the loop in the controller needs to know to decide whether more windows would help. */
    fun hasOriginalAudio(windows: List<Pair<ProbeCapture, ProbeCapture>>): Boolean =
        windows.count { it.first.bands != null } >= MIN_WINDOWS

    /**
     * [windows] = (original, dub) captures for the same video stretches. [positionsMs] = the film
     * position (centre of the stretch) of each window, same order; without it a drift cannot be
     * recognised. See the class comment for [subtitleFallback] and [skipAudio].
     */
    fun analyze(
        windows: List<Pair<ProbeCapture, ProbeCapture>>,
        trace: (String) -> Unit = {},
        positionsMs: List<Long>? = null,
        subtitleFallback: Boolean = true,
        skipAudio: Boolean = false,
        maxLag: Int = MAX_LAG,
        cache: CurveCache? = null
    ): Result {
        if (windows.size < MIN_WINDOWS) return Result.Unreliable("yeterli ses penceresi yok (${windows.size}/$MIN_WINDOWS)")
        val positions = positionsMs?.takeIf { it.size == windows.size }
        val reasons = ArrayList<String>()

        // ---- stage 1: music/effects ----
        val meUsed = ArrayList<Int>()
        val me = if (skipAudio) null else musicCurves(windows, meUsed, maxLag, cache)
        if (me != null) {
            val verdict = judge(me, ME, "müzik/efekt", maxLag, trace)
            // The windows' own peaks on a sloped line = the dub runs at another speed. Even when the
            // averaged curve shows one clear shift (a sloped line also has a strongest point), the slope
            // wins when most windows sit on the line: a single delay would only be right at one spot.
            val fitted = positions?.let {
                fitDrift(
                    me, meUsed, it, ME, DRIFT_MIN_Z_ME, DRIFT_TOL_MS_ME, DRIFT_MIN_POINTS_ME,
                    Method.MUSIC_EFFECTS, windows.size, maxLag, trace
                )
            }
            val drift = fitted as? Result.Drift
            if (drift != null) {
                val need = max(DRIFT_MIN_POINTS_ME, ceil(me.size * ME.supportFraction).toInt())
                if (!verdict.ok || drift.inliers >= need) return drift
            }
            if (verdict.ok) return verdict.toOk(Method.MUSIC_EFFECTS, precise = true)
            (fitted as? Result.Ok)?.let { return it }
            reasons += verdict.reason
        } else {
            reasons += "orijinal ses çözülemedi"
        }

        if (!subtitleFallback) return Result.Unreliable(reasons.joinToString("; "))

        // ---- stage 2: embedded subtitles (only because the audio gave nothing) ----
        trace("ses yetersiz -> gömülü altyazıya geçildi")
        val subUsed = ArrayList<Int>()
        val sub = subtitleCurves(windows, subUsed, maxLag)
        if (sub == null) {
            reasons += "gömülü altyazı yok/yetersiz"
            return Result.Unreliable(reasons.joinToString("; "))
        }
        val subVerdict = judge(sub, SUB, "gömülü altyazı", maxLag, trace)
        if (subVerdict.ok) {
            // Audio that is partly readable but was not conclusive may still pin the subtitle value down.
            val refined = me?.let { refine(it, subVerdict.lagFrames, maxLag, trace) }
            return if (refined != null) {
                Result.Ok(
                    lagMs = Math.round(refined * FRAME_MS).toInt(),
                    method = Method.SUBTITLES_REFINED,
                    precise = true,
                    psr = subVerdict.psr,
                    support = subVerdict.support,
                    windows = subVerdict.windows
                )
            } else subVerdict.toOk(Method.SUBTITLES, precise = false)
        }
        reasons += subVerdict.reason
        if (positions != null) {
            fitDrift(
                sub, subUsed, positions, SUB, DRIFT_MIN_Z_SUB, DRIFT_TOL_MS_SUB, DRIFT_MIN_POINTS_SUB,
                Method.SUBTITLES, windows.size, maxLag, trace
            )?.let { return it }
        }
        return Result.Unreliable(reasons.joinToString("; ").ifEmpty { "eşleşme bulunamadı" })
    }

    // ---- curves ------------------------------------------------------------------------------

    /** One correlation curve per usable window (subtitle cues vs speech loudness of the dub). */
    private fun subtitleCurves(
        windows: List<Pair<ProbeCapture, ProbeCapture>>,
        used: MutableList<Int>,
        maxLag: Int
    ): List<DoubleArray>? {
        val curves = ArrayList<DoubleArray>()
        for ((index, window) in windows.withIndex()) {
            val (orig, dub) = window
            val cues = orig.cueActivity ?: continue
            val bands = dub.bands ?: continue
            val n = cues.size
            val m = bands[0].size
            if (n < MIN_USABLE_FRAMES || m < n) continue
            var on = 0
            for (i in 0 until n) if (cues[i] > 0f) on++
            val coverage = on.toDouble() / n
            if (coverage < SUB_MIN_COVERAGE || coverage > SUB_MAX_COVERAGE) continue
            val lowMid = bands[ProbeCapture.BAND_LOWMID]
            val mid = bands[ProbeCapture.BAND_MID]
            val a = standardize(gaussSmooth(DoubleArray(n) { cues[it].toDouble() }, SUB_SMOOTH_SIGMA)) ?: continue
            val speech = DoubleArray(m) { ln(max((lowMid[it] + mid[it]).toDouble(), MIN_BAND_ENERGY)) }
            val b = standardize(gaussSmooth(speech, SUB_SMOOTH_SIGMA)) ?: continue
            curves.add(crossCorrelate(a, b, bLead = maxLag, maxLag = maxLag))
            used.add(index)
        }
        return curves.takeIf { it.size >= MIN_WINDOWS }
    }

    /** One correlation curve per usable window (loudness onsets, mean over the bands). */
    private fun musicCurves(
        windows: List<Pair<ProbeCapture, ProbeCapture>>,
        used: MutableList<Int>,
        maxLag: Int,
        cache: CurveCache? = null
    ): List<DoubleArray>? {
        val curves = ArrayList<DoubleArray>()
        for ((index, window) in windows.withIndex()) {
            val (orig, dub) = window
            val curve = if (cache != null && cache.maxLag == maxLag) {
                if (cache.music.containsKey(orig)) cache.music[orig]
                else musicCurve(orig, dub, maxLag).also { cache.music[orig] = it }
            } else {
                musicCurve(orig, dub, maxLag)
            }
            if (curve != null) {
                curves.add(curve)
                used.add(index)
            }
        }
        return curves.takeIf { it.size >= MIN_WINDOWS }
    }

    /** The correlation curve of ONE window (loudness onsets, mean over the bands); null when unusable. */
    private fun musicCurve(orig: ProbeCapture, dub: ProbeCapture, maxLag: Int): DoubleArray? {
        val ob = orig.bands ?: return null
        val db = dub.bands ?: return null
        val n = ob[0].size
        val m = db[0].size
        if (n < MIN_USABLE_FRAMES || m < n) return null
        val perBand = ArrayList<DoubleArray>()
        for (band in ME_BANDS) {
            val a = bandFeatures(ob[band], n) ?: continue
            val b = bandFeatures(db[band], m) ?: continue
            perBand.add(crossCorrelate(a, b, bLead = maxLag, maxLag = maxLag))
        }
        return if (perBand.isNotEmpty()) mean(perBand) else null
    }

    // ---- decision ----------------------------------------------------------------------------

    private class Verdict(
        val ok: Boolean,
        val reason: String,
        val lagFrames: Double,
        val psr: Double,
        val support: Int,
        val windows: Int
    ) {
        fun toOk(method: Method, precise: Boolean) = Result.Ok(
            lagMs = Math.round(lagFrames * FRAME_MS).toInt(),
            method = method,
            precise = precise,
            psr = psr,
            support = support,
            windows = windows
        )
    }

    private fun judge(curves: List<DoubleArray>, t: Tuning, label: String, maxLag: Int, trace: (String) -> Unit): Verdict {
        val combined = mean(curves)
        val peak = argMax(combined)
        val psr = zScoreAt(combined, peak, t.exclude)
        val support = curves.count { zScoreAt(it, peak, t.exclude) >= t.supportZ }
        val needed = max(3, ceil(curves.size * t.supportFraction).toInt())
        val lag = (peak - maxLag) + interpolate(combined, peak)
        trace("$label: tepe ${(lag * FRAME_MS).toInt()}ms psr=${"%.1f".format(psr)} (eşik ${t.minPsr}) destek=$support/${curves.size} (gerek $needed)")
        val reason = when {
            psr < t.minPsr -> "$label: eşleşme belirgin değil (%.1f<%.1f)".format(psr, t.minPsr)
            support < needed -> "$label: pencereler aynı kaymayı göstermiyor ($support/${curves.size}); kayma sabit olmayabilir"
            else -> ""
        }
        return Verdict(reason.isEmpty(), reason, lag, psr, support, curves.size)
    }

    /**
     * Music/effects peak close to the subtitle estimate. Accepted only when it is clearly a peak
     * (not just the best of a few dozen noisy values) and not at the edge of the search range.
     */
    private fun refine(curves: List<DoubleArray>, centerFrames: Double, maxLag: Int, trace: (String) -> Unit): Double? {
        val combined = mean(curves)
        val center = (centerFrames + maxLag).toInt()
        val lo = max(0, center - REFINE_RADIUS)
        val hi = min(combined.size - 1, center + REFINE_RADIUS)
        var p = lo
        for (i in lo..hi) if (combined[i] > combined[p]) p = i
        val z = zScoreAt(combined, p, ME.exclude)
        val support = curves.count { zScoreAt(it, p, ME.exclude) >= ME.supportZ - 0.5 }
        trace("ince ayar: ${((p - maxLag) * FRAME_MS)}ms z=${"%.1f".format(z)} destek=$support")
        if (p == lo || p == hi || z < REFINE_MIN_Z || support < REFINE_MIN_SUPPORT) return null
        return (p - maxLag) + interpolate(combined, p)
    }

    private fun interpolate(c: DoubleArray, p: Int): Double {
        if (p !in 1 until c.size - 1) return 0.0
        val d = c[p - 1] - 2 * c[p] + c[p + 1]
        return if (d == 0.0) 0.0 else (0.5 * (c[p - 1] - c[p + 1]) / d).coerceIn(-1.0, 1.0)
    }

    // ---- drift -------------------------------------------------------------------------------

    private class LagPoint(val posMs: Double, val lagMs: Double, val z: Double)

    private class LineFit(val offsetMs: Double, val slope: Double, val inliers: List<LagPoint>) {
        fun lagAt(posMs: Double): Double = offsetMs + slope * posMs

        fun describe(): String = "n=${inliers.size} eğim=${"%.5f".format(slope)} ofset=${offsetMs.toInt()}ms"
    }

    /** The clear peak of each window's own curve, as (film position, lag). [used] maps curve -> window. */
    private fun lagPoints(
        curves: List<DoubleArray>,
        used: List<Int>,
        positionsMs: List<Long>,
        t: Tuning,
        minZ: Double,
        maxLag: Int
    ): List<LagPoint> {
        val out = ArrayList<LagPoint>()
        for (k in curves.indices) {
            val c = curves[k]
            val peak = argMax(c)
            // A peak on the edge of the range is the limit of the search, not a measurement.
            if (peak < 2 || peak > c.size - 3) continue
            val z = zScoreAt(c, peak, t.exclude)
            if (z < minZ) continue
            val lagFrames = (peak - maxLag) + interpolate(c, peak)
            out.add(LagPoint(positionsMs[used[k]].toDouble(), lagFrames * FRAME_MS, z))
        }
        return out
    }

    /**
     * Line lag = offset + slope * position through the most points (every pair of points proposes a
     * line, the one that most points sit on wins), then least squares over the points on it.
     * null when fewer than [minPoints] agree or they all come from one stretch of the film.
     */
    private fun fitLine(points: List<LagPoint>, tolMs: Double, minPoints: Int): LineFit? {
        if (points.size < minPoints) return null
        var best: List<LagPoint> = emptyList()
        for (i in points.indices) {
            for (j in i + 1 until points.size) {
                val dx = points[j].posMs - points[i].posMs
                if (abs(dx) < DRIFT_MIN_SPAN_MS) continue
                val slope = (points[j].lagMs - points[i].lagMs) / dx
                if (abs(slope) > DRIFT_MAX_SLOPE) continue
                val offset = points[i].lagMs - slope * points[i].posMs
                val onLine = points.filter { abs(it.lagMs - (offset + slope * it.posMs)) <= tolMs }
                if (onLine.size > best.size) best = onLine
            }
        }
        if (best.size < minPoints) return null
        if (best.maxOf { it.posMs } - best.minOf { it.posMs } < DRIFT_MIN_SPAN_MS) return null
        val mx = best.sumOf { it.posMs } / best.size
        val my = best.sumOf { it.lagMs } / best.size
        var sxx = 0.0
        var sxy = 0.0
        for (p in best) {
            sxx += (p.posMs - mx) * (p.posMs - mx)
            sxy += (p.posMs - mx) * (p.lagMs - my)
        }
        val slope = if (sxx > 1e-9) sxy / sxx else 0.0
        return LineFit(my - slope * mx, slope, best)
    }

    /**
     * Fits a line through ONE method's per-window peaks. Flat line (the windows that disagreed were
     * just noise): a normal result. Sloped line: [Result.Drift]. null when no line is found.
     */
    private fun fitDrift(
        curves: List<DoubleArray>,
        used: List<Int>,
        positionsMs: List<Long>,
        t: Tuning,
        minZ: Double,
        tolMs: Double,
        minPoints: Int,
        method: Method,
        windowCount: Int,
        maxLag: Int,
        trace: (String) -> Unit
    ): Result? {
        val fit = fitLine(lagPoints(curves, used, positionsMs, t, minZ, maxLag), tolMs, minPoints)
        trace("kayma doğrusu (${method.label}): ${fit?.describe()}")
        if (fit == null) return null
        val centerMs = fit.inliers.sumOf { it.posMs } / fit.inliers.size
        val spanMs = fit.inliers.maxOf { it.posMs } - fit.inliers.minOf { it.posMs }
        val meanZ = fit.inliers.sumOf { it.z } / fit.inliers.size
        return if (abs(fit.slope) * spanMs < DRIFT_MIN_TOTAL_MS) {
            Result.Ok(
                lagMs = Math.round(fit.lagAt(centerMs)).toInt(),
                method = method,
                precise = method == Method.MUSIC_EFFECTS,
                psr = meanZ,
                support = fit.inliers.size,
                windows = windowCount
            )
        } else {
            Result.Drift(
                slope = fit.slope,
                offsetMs = Math.round(fit.offsetMs).toInt(),
                method = method,
                inliers = fit.inliers.size,
                windows = windowCount
            )
        }
    }

    // ---- blocks ------------------------------------------------------------------------------

    /**
     * Block mode (long films): ONE block is a single long stretch of the original and the matching
     * (wider) stretch of the dub, correlated on its own. Its peak is the lag at that film position
     * ([centerMs]). null when the audio is unusable or the peak sits on the edge of the range (that is
     * the limit of the search, not a measurement). Weak blocks ([BlockPoint.z] < [BLOCK_MIN_Z]) are
     * returned as they are; the caller keeps only the trusted ones for [analyzeBlocks].
     */
    fun blockPoint(original: ProbeCapture, dub: ProbeCapture, centerMs: Double, maxLag: Int = MAX_LAG): BlockPoint? {
        val c = musicCurve(original, dub, maxLag) ?: return null
        val peak = argMax(c)
        if (peak < 2 || peak > c.size - 3) return null
        val z = zScoreAt(c, peak, ME.exclude)
        val lagFrames = (peak - maxLag) + interpolate(c, peak)
        return BlockPoint(centerMs, lagFrames * FRAME_MS, z)
    }

    /**
     * The trusted blocks ([points], z >= [BLOCK_MIN_Z]; [total] = blocks planned) say: one constant
     * shift ([Result.Ok]), a straight line ([Result.Drift], another speed), a single wrong block that is
     * dropped when there are many blocks, or none of these ([Result.Jump]: a cut / different edit).
     */
    fun analyzeBlocks(points: List<BlockPoint>, total: Int, trace: (String) -> Unit = {}): Result {
        if (points.size < 2) return Result.Unreliable("yeterli güvenilir blok yok (${points.size}/$total)")
        val pts = points.sortedBy { it.posMs }
        classifyBlocks(pts, total, trace)?.let { return it }
        if (pts.size >= BLOCK_OUTLIER_MIN_POINTS) {
            val (slope, icpt) = leastSquares(pts)
            val worst = pts.indices.maxByOrNull { abs(pts[it].lagMs - (icpt + slope * pts[it].posMs)) }
            if (worst != null) {
                val rest = pts.filterIndexed { i, _ -> i != worst }
                classifyBlocks(rest, total, trace)?.let {
                    trace("aykırı blok atıldı: ~${(pts[worst].posMs / 60_000).toInt()}. dk (${pts[worst].lagMs.toInt()} ms)")
                    return it
                }
            }
        }
        return Result.Jump(pts, total)
    }

    private fun classifyBlocks(pts: List<BlockPoint>, total: Int, trace: (String) -> Unit): Result? {
        val meanZ = pts.sumOf { it.z } / pts.size
        val med = median(pts.map { it.lagMs })
        if (pts.all { abs(it.lagMs - med) <= BLOCK_TOL_MS }) {
            return Result.Ok(
                lagMs = Math.round(med).toInt(),
                method = Method.MUSIC_EFFECTS_BLOCKS,
                precise = true,
                psr = meanZ,
                support = pts.size,
                windows = total
            )
        }
        if (pts.size >= 3) {
            val (slope, icpt) = leastSquares(pts)
            val worst = pts.maxOf { abs(it.lagMs - (icpt + slope * it.posMs)) }
            trace("blok doğrusu: eğim=${"%.5f".format(slope)} ofset=${icpt.toInt()}ms en büyük sapma=${worst.toInt()}ms")
            if (worst <= BLOCK_FIT_TOL_MS && abs(slope) <= DRIFT_MAX_SLOPE) {
                val span = pts.maxOf { it.posMs } - pts.minOf { it.posMs }
                if (abs(slope) * span < DRIFT_MIN_TOTAL_MS) {
                    val meanX = pts.sumOf { it.posMs } / pts.size
                    return Result.Ok(
                        lagMs = Math.round(icpt + slope * meanX).toInt(),
                        method = Method.MUSIC_EFFECTS_BLOCKS,
                        precise = true,
                        psr = meanZ,
                        support = pts.size,
                        windows = total
                    )
                }
                return Result.Drift(
                    slope = slope,
                    offsetMs = Math.round(icpt).toInt(),
                    method = Method.MUSIC_EFFECTS_BLOCKS,
                    inliers = pts.size,
                    windows = total
                )
            }
        }
        return null
    }

    /** Least-squares line lag = intercept + slope * position; returns (slope, intercept). */
    private fun leastSquares(pts: List<BlockPoint>): Pair<Double, Double> {
        val mx = pts.sumOf { it.posMs } / pts.size
        val my = pts.sumOf { it.lagMs } / pts.size
        var sxx = 0.0
        var sxy = 0.0
        for (p in pts) {
            sxx += (p.posMs - mx) * (p.posMs - mx)
            sxy += (p.posMs - mx) * (p.lagMs - my)
        }
        val slope = if (sxx > 1e-9) sxy / sxx else 0.0
        return slope to (my - slope * mx)
    }

    private fun median(values: List<Double>): Double {
        val v = values.sorted()
        val n = v.size
        return if (n % 2 == 1) v[n / 2] else (v[n / 2 - 1] + v[n / 2]) / 2.0
    }

    // ---- features ----------------------------------------------------------------------------

    private fun bandFeatures(energy: FloatArray, n: Int): DoubleArray? {
        var sum = 0.0
        for (i in 0 until n) sum += energy[i]
        if (sum / n < MIN_BAND_ENERGY) return null
        return features(energy.copyOf(n))
    }

    /** Onset flux of the log energy: log, light smoothing, positive first difference, smoothing, z-score. */
    internal fun features(meanSquares: FloatArray): DoubleArray? {
        val n = meanSquares.size
        if (n < MIN_USABLE_FRAMES) return null
        val logE = DoubleArray(n) { ln(max(meanSquares[it].toDouble(), 1e-8)) }
        val smooth = gaussSmooth(logE, 2.0)
        val onset = DoubleArray(n) { if (it == 0) 0.0 else max(smooth[it] - smooth[it - 1], 0.0) }
        val x = gaussSmooth(onset, 3.0)

        var sd = standardDeviation(x)
        if (sd < 1e-9) return null
        val mean = x.average()
        for (i in 0 until n) x[i] = ((x[i] - mean) / sd).coerceIn(-4.0, 4.0)
        val mean2 = x.average()
        for (i in 0 until n) x[i] -= mean2
        sd = standardDeviation(x)
        if (sd < 1e-9) return null
        for (i in 0 until n) x[i] /= sd
        return x
    }

    private fun standardize(x: DoubleArray): DoubleArray? {
        val sd = standardDeviation(x)
        if (sd < 1e-9) return null
        val m = x.average()
        return DoubleArray(x.size) { (x[it] - m) / sd }
    }

    private fun mean(curves: List<DoubleArray>): DoubleArray {
        val out = DoubleArray(curves[0].size)
        for (c in curves) for (i in out.indices) out[i] += c[i] / curves.size
        return out
    }

    private fun argMax(x: DoubleArray): Int {
        var best = 0
        for (i in 1 until x.size) if (x[i] > x[best]) best = i
        return best
    }

    private fun standardDeviation(x: DoubleArray): Double {
        val m = x.average()
        var s = 0.0
        for (v in x) s += (v - m) * (v - m)
        return sqrt(s / x.size)
    }

    private fun gaussSmooth(x: DoubleArray, sigma: Double): DoubleArray {
        val k = (sigma * 3).toInt()
        val kernel = DoubleArray(2 * k + 1) { val t = (it - k) / sigma; exp(-0.5 * t * t) }
        val total = kernel.sum()
        for (i in kernel.indices) kernel[i] /= total
        val n = x.size
        val out = DoubleArray(n)
        for (i in 0 until n) {
            var acc = 0.0
            for (j in -k..k) acc += x[(i + j).coerceIn(0, n - 1)] * kernel[j + k]
            out[i] = acc
        }
        return out
    }

    // ---- cross-correlation ---------------------------------------------------------------------

    /**
     * r[k + maxLag] = sum_n a[n] * b[n + k + bLead] / N, for k in -MAX_LAG..MAX_LAG, N = a.size.
     *
     * [bLead] = how many frames earlier than [a] the signal [b] starts. With the dub captured
     * MAX_LAG frames early and MAX_LAG frames long (bLead = MAX_LAG, b.size >= a.size + 2 * MAX_LAG)
     * all of [a] overlaps [b] at every lag, so large lags are as reliable as small ones. With
     * bLead = 0 and equal lengths this is the plain correlation: at large lags only a short stretch
     * overlaps, and the full-length divisor keeps the noise from blowing up there.
     */
    internal fun crossCorrelate(a: DoubleArray, b: DoubleArray, bLead: Int = 0, maxLag: Int = MAX_LAG): DoubleArray {
        var nfft = 1
        while (nfft < a.size + b.size) nfft = nfft shl 1
        val ar = a.copyOf(nfft)
        val ai = DoubleArray(nfft)
        val br = b.copyOf(nfft)
        val bi = DoubleArray(nfft)
        fft(ar, ai, inverse = false)
        fft(br, bi, inverse = false)
        // conj(A) * B
        val cr = DoubleArray(nfft)
        val ci = DoubleArray(nfft)
        for (i in 0 until nfft) {
            cr[i] = ar[i] * br[i] + ai[i] * bi[i]
            ci[i] = ar[i] * bi[i] - ai[i] * br[i]
        }
        fft(cr, ci, inverse = true)

        val norm = min(a.size, b.size).toDouble()
        val out = DoubleArray(2 * maxLag + 1)
        for (idx in out.indices) {
            val k = idx - maxLag + bLead
            out[idx] = cr[((k % nfft) + nfft) % nfft] / norm
        }
        return out
    }

    /** Peak height in standard deviations of the curve outside +-[exclude] frames around it. */
    private fun zScoreAt(r: DoubleArray, peak: Int, exclude: Int): Double {
        var count = 0
        var sum = 0.0
        for (i in r.indices) if (abs(i - peak) > exclude) { sum += r[i]; count++ }
        if (count == 0) return 0.0
        val mean = sum / count
        var sq = 0.0
        for (i in r.indices) if (abs(i - peak) > exclude) sq += (r[i] - mean) * (r[i] - mean)
        val sd = max(sqrt(sq / count), 1e-6)
        return (r[peak] - mean) / sd
    }

    /** In-place iterative radix-2 FFT. The inverse transform is scaled by 1/n. */
    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * (if (inverse) 1 else -1)
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr
                    im[i + k + len / 2] = ui - vi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) for (i in 0 until n) { re[i] /= n; im[i] /= n }
    }
}

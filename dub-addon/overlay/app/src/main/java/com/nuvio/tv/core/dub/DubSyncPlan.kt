package com.nuvio.tv.core.dub

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Where the sync measurement reads, and how much. Android-free so it is unit tested on the JVM.
 *
 * Two profiles, tried in this order (the second only when the first gave no result):
 *  - [FAST]: 5 stretches of 15 s. The whole measurement should stay around a minute.
 *  - [WIDE]: 10 stretches of 20 s.
 *
 * The positions are not fixed fractions of the film. The dub is a small audio file, so it is
 * sampled at [candidateStarts] first and each sample gets a loudness-onset density ([onsetDensity]).
 * [select] then takes the stretches from the dense places: the FIRST one at the earliest dense place
 * and the LAST one at the latest dense place (a long baseline shows a constant shift and a slope
 * best), the rest spread in between. [readingOrder] puts the two ends first.
 */
internal object DubSyncPlan {

    class Profile(val label: String, val windowMs: Long, val count: Int)

    val FAST = Profile("hızlı", windowMs = 15_000L, count = 5)
    val WIDE = Profile("geniş", windowMs = 20_000L, count = 10)

    /** How many places of the film the dub is sampled at to find the dense ones. */
    const val CANDIDATE_COUNT = 14

    /** Length of one density sample of the dub (ms). */
    const val SCAN_MS = 12_000L

    /** A place counts as dense when it is at least this fraction as dense as the densest ones are on average. */
    private const val DENSE_FRACTION = 0.5

    /** Samples read at the same time (the dub is a small file). */
    const val SCAN_PARALLEL = 4

    private const val SPAN_LOW = 0.10
    private const val SPAN_HIGH = 0.88
    private const val MIN_START_MS = 60_000L
    private const val END_MARGIN_MS = 60_000L

    /**
     * Start positions (film time, ms) the dub is sampled at: evenly spread over 10-88% of the film, far
     * enough apart that the stretches of the longest profile never overlap. Fewer on a short film;
     * never fewer than the biggest profile needs.
     */
    fun candidateStarts(durationMs: Long): List<Long> {
        val win = max(FAST.windowMs, WIDE.windowMs)
        val hi = max(MIN_START_MS, durationMs - END_MARGIN_MS - win)
        val lo = min(max((durationMs * SPAN_LOW).toLong(), MIN_START_MS), hi)
        val top = min(max((durationMs * SPAN_HIGH).toLong() - win, lo), hi)
        val fit = ((top - lo) / win).toInt() + 1
        val n = min(CANDIDATE_COUNT, max(2, fit))
        if (n < 2 || top <= lo) return listOf(lo)
        return (0 until n).map { (lo + (top - lo).toDouble() * it / (n - 1)).roundToLong() }.distinct()
    }

    /**
     * How strongly the sampled dub "hits": the mean positive jump of the log loudness (50 ms blocks) in
     * the bass, low-mid and treble bands, where music and effects live. Only comparable between
     * samples of the same dub. null when nothing was decoded or the sample is silent.
     */
    fun onsetDensity(capture: ProbeCapture?): Double? {
        val bands = capture?.bands ?: return null
        var total = 0.0
        var used = 0
        for (band in intArrayOf(ProbeCapture.BAND_LOW, ProbeCapture.BAND_LOWMID, ProbeCapture.BAND_HIGH)) {
            val e = bands.getOrNull(band) ?: continue
            val block = 5
            val blocks = e.size / block
            if (blocks < 20) continue
            var energy = 0.0
            for (v in e) energy += v
            if (energy / e.size < 1e-8) continue
            var prev = ln(max(blockMean(e, 0, block), 1e-8))
            var flux = 0.0
            for (i in 1 until blocks) {
                val cur = ln(max(blockMean(e, i, block), 1e-8))
                val d = cur - prev
                if (d > 0.0) flux += min(d, 3.0)
                prev = cur
            }
            total += flux / blocks
            used++
        }
        return if (used == 0) null else total / used
    }

    private fun blockMean(e: FloatArray, index: Int, block: Int): Double {
        var s = 0.0
        val from = index * block
        for (k in from until from + block) s += e[k]
        return s / block
    }

    /**
     * [profile].count start positions out of [starts] (ascending). [scores] (same order, null = the
     * sample failed or was silent) say how dense each place is. Only the dense places are kept
     * (see [DENSE_FRACTION]; never fewer than the profile needs), then: the earliest
     * of them first, the latest of them last, the others closest to evenly spaced points between
     * the two. Returned in reading order ([readingOrder]). Without usable scores the places are simply
     * spread over the candidates, still from the first to the last one.
     */
    fun select(starts: List<Long>, scores: List<Double?>, profile: Profile): List<Long> {
        val n = starts.size
        val count = profile.count
        if (n <= count) return readingOrder(starts)
        val ranked = (0 until n).sortedWith(compareByDescending<Int> { scores.getOrNull(it) ?: -1.0 }.thenBy { it })
        // Dense = at least half as dense as the [count] densest places are on average; never fewer than
        // [count] places. Without any usable score every candidate counts (spread from first to last).
        val dense: List<Int> = if (scores.none { it != null }) {
            (0 until n).toList()
        } else {
            val topMean = ranked.take(count).map { scores.getOrNull(it) ?: 0.0 }.average()
            val above = ranked.filter { (scores.getOrNull(it) ?: -1.0) >= DENSE_FRACTION * topMean }
            (if (above.size >= count) above else ranked.take(count)).sorted()
        }
        if (dense.size <= count) return readingOrder(dense.map { starts[it] })

        val chosen = linkedSetOf(dense.first(), dense.last())
        val firstIdx = dense.first()
        val lastIdx = dense.last()
        for (k in 1..count - 2) {
            val target = firstIdx + (lastIdx - firstIdx).toDouble() * k / (count - 1)
            val pick = dense.filter { it !in chosen }
                .minWithOrNull(compareBy<Int>({ abs(it - target) }, { -(scores.getOrNull(it) ?: 0.0) }))
                ?: break
            chosen.add(pick)
        }
        return readingOrder(chosen.sorted().map { starts[it] })
    }

    /** Extra places kept in reserve: read instead when a stretch cannot be read (a failed read must not leave too few windows). */
    const val RESERVE = 3

    /** [chosen] followed by up to [extra] more candidates, the densest first. */
    fun withReserve(starts: List<Long>, scores: List<Double?>, chosen: List<Long>, extra: Int = RESERVE): List<Long> {
        val rest = starts.indices
            .filter { starts[it] !in chosen }
            .sortedWith(compareByDescending<Int> { scores.getOrNull(it) ?: -1.0 }.thenBy { it })
            .take(extra)
            .map { starts[it] }
        return chosen + rest
    }

    /** Both ends first, then always the point farthest from all chosen so far: any prefix is spread over the film. */
    fun <T> readingOrder(items: List<T>): List<T> {
        val n = items.size
        if (n <= 2) return items
        val chosen = arrayListOf(0, n - 1)
        val rest = (1 until n - 1).toMutableList()
        while (rest.isNotEmpty()) {
            val k = rest.maxByOrNull { j -> chosen.minOf { abs(j - it) } }!!
            chosen.add(k)
            rest.remove(k)
        }
        return chosen.map { items[it] }
    }

    /** The reading of the FAST profile that is allowed to take this long before the analysis uses what it has. */
    const val FAST_BUDGET_MS = 60_000L

    /** Hard stop for a whole run (both profiles and the follow-up measurement are separate runs). */
    const val TOTAL_BUDGET_MS = 150_000L
}

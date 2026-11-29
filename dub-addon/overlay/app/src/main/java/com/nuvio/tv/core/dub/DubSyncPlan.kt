package com.nuvio.tv.core.dub

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Where and how much the sync measurement reads, and when it may stop early. Android-free so it is
 * unit tested on the JVM. Same rules as the PC script (dub_sync.py).
 *
 * Two modes:
 *  - WINDOWS: up to [MAX_WINDOWS] stretches of [WINDOW_MS] spread over 10-88% of the film, read in an
 *    order that starts at the ends and fills the gaps (an early and a late window come first, so a
 *    speed difference shows early). The loop may stop as soon as [EarlyStop] says the result is stable.
 *  - BLOCKS (films of [BLOCK_MIN_VIDEO_MS] and longer): [BLOCK_COUNT] blocks of [BLOCK_MS], one in the
 *    middle of each equal slice of the film, [BLOCK_PARALLEL] read at the same time. Each block gives
 *    its own lag, which shows a constant shift, a drift or a jump (a cut) directly.
 */
internal object DubSyncPlan {

    // ---- windows ----
    const val WINDOW_MS = 30_000L
    const val MAX_WINDOWS = 25
    private const val SPAN_LOW = 0.10
    private const val SPAN_HIGH = 0.88
    const val MIN_START_MS = 60_000L
    const val END_MARGIN_MS = 60_000L

    /** Shorter films are not measured at all (the dub side starts 15 s earlier, and there is too little music). */
    const val MIN_DURATION_MS = 8 * 60_000L

    /** An early stop needs at least this many windows ... */
    const val EARLY_MIN_WINDOWS = 6

    /** ... and this many analyses in a row ... */
    const val STABLE_RUNS = 3

    /** ... that agree within this many ms. */
    const val STABLE_TOL_MS = 60

    // ---- blocks ----
    const val BLOCK_MS = 2 * 60_000L
    const val BLOCK_COUNT = 16
    private const val BLOCK_MIN_GAP_MS = 60_000L
    const val BLOCK_PARALLEL = 4
    const val BLOCK_MIN_VIDEO_MS = 30 * 60_000L
    private const val BLOCK_MIN_START_MS = 60_000L
    private const val BLOCK_END_MARGIN_MS = 60_000L

    /** Start positions of the windows, in reading order. */
    fun windowStarts(durationMs: Long): List<Long> {
        val hi = max(MIN_START_MS, durationMs - END_MARGIN_MS - WINDOW_MS)
        val lo = min(max((durationMs * SPAN_LOW).toLong(), MIN_START_MS), hi)
        val top = min(max((durationMs * SPAN_HIGH).toLong() - WINDOW_MS, lo), hi)
        // Windows must not overlap: a narrow span means fewer windows (never fewer than the analyzer needs).
        val n = min(MAX_WINDOWS, max(DubSyncAnalyzer.MIN_WINDOWS, ((top - lo) / WINDOW_MS).toInt() + 1))
        val starts = (0 until n).map { (lo + (top - lo).toDouble() * it / (n - 1)).roundToLong() }.distinct()
        return spreadOrder(starts)
    }

    /** Both ends first, then always the point farthest from all that were chosen before. */
    fun <T> spreadOrder(items: List<T>): List<T> {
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

    /** Do the windows hold measurements from both the first and the last part of the film? */
    fun covers(positionsMs: List<Long>, videoMs: Long): Boolean =
        positionsMs.isNotEmpty() && positionsMs.minOf { it } <= 0.35 * videoMs && positionsMs.maxOf { it } >= 0.65 * videoMs

    /**
     * Stop reading windows early: at least [EARLY_MIN_WINDOWS] windows, spread over the film, and
     * [STABLE_RUNS] analyses in a row with the same result (within [tolMs], default [STABLE_TOL_MS]). Feed it after every analysis.
     */
    class EarlyStop(private val tolMs: Int = STABLE_TOL_MS) {
        private val history = ArrayList<Int>()

        /** [okLagMs] = the result of the latest analysis when it was an Ok, else null. True: stop now. */
        fun accept(okLagMs: Int?, windows: Int, covered: Boolean): Boolean {
            if (okLagMs == null || windows < EARLY_MIN_WINDOWS || !covered) {
                history.clear()
                return false
            }
            history.add(okLagMs)
            val recent = history.takeLast(STABLE_RUNS)
            return recent.size >= STABLE_RUNS && recent.maxOf { it } - recent.minOf { it } <= tolMs
        }
    }

    fun useBlocks(durationMs: Long): Boolean = durationMs >= BLOCK_MIN_VIDEO_MS && blockStarts(durationMs).size >= 2

    /** [BLOCK_COUNT] equal slices of the film, a block in the middle of each (fewer on a shorter film). */
    fun blockStarts(durationMs: Long): List<Long> {
        val lo = BLOCK_MIN_START_MS
        val hi = durationMs - BLOCK_END_MARGIN_MS
        val span = hi - lo
        if (span < 2 * BLOCK_MS) return emptyList()
        val n = max(2, min(BLOCK_COUNT, (span / (BLOCK_MS + BLOCK_MIN_GAP_MS)).toInt()))
        val step = span.toDouble() / n
        return (0 until n).map { (lo + it * step + (step - BLOCK_MS) / 2).toLong() }
    }

    /** Retry positions of a block that failed: 0 = the planned one, 1 = one block later, 2 = one block earlier. */
    fun blockAltStart(primary: Long, attempt: Int, durationMs: Long): Long? {
        val shift = longArrayOf(0L, BLOCK_MS, -BLOCK_MS)[attempt]
        val st = max(primary + shift, BLOCK_MIN_START_MS)
        return if (st + BLOCK_MS > durationMs - BLOCK_END_MARGIN_MS) null else st
    }

    const val BLOCK_ATTEMPTS = 3
}

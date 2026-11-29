package com.nuvio.tv.core.dub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests of [DubSyncPlan]: which places are read, in which order, and how the dense ones are found. */
class DubSyncPlanTest {

    private val min = 60_000L

    @Test
    fun profilesAreFiveByFifteenThenTenByTwenty() {
        assertEquals(5, DubSyncPlan.FAST.count)
        assertEquals(15_000L, DubSyncPlan.FAST.windowMs)
        assertEquals(10, DubSyncPlan.WIDE.count)
        assertEquals(20_000L, DubSyncPlan.WIDE.windowMs)
    }

    @Test
    fun candidatesDoNotOverlapAndStayInsideTheFilm() {
        for (duration in longArrayOf(8 * min, 20 * min, 95 * min, 180 * min)) {
            val c = DubSyncPlan.candidateStarts(duration)
            assertTrue("$duration: ${c.size} candidates", c.size >= DubSyncPlan.WIDE.count)
            assertTrue(c.size <= DubSyncPlan.CANDIDATE_COUNT)
            assertEquals(c, c.sorted())
            val longest = maxOf(DubSyncPlan.FAST.windowMs, DubSyncPlan.WIDE.windowMs)
            for (i in 1 until c.size) assertTrue("overlap at $i", c[i] - c[i - 1] >= longest)
            assertTrue(c.first() >= 60_000L)
            assertTrue(c.last() + longest <= duration - 60_000L)
        }
    }

    @Test
    fun firstIsTheEarliestDensePlaceAndLastTheLatest() {
        val starts = (0 until 14).map { 100_000L + it * 100_000L }
        // Dense (high score) at 3, 5, 6, 8, 9, 11; the others are quiet.
        val dense = setOf(3, 5, 6, 8, 9, 11)
        val scores = starts.indices.map { if (it in dense) 1.0 + it * 0.01 else 0.1 }
        val picked = DubSyncPlan.select(starts, scores, DubSyncPlan.FAST)
        assertEquals(5, picked.size)
        // Reading order: the earliest dense place and the latest dense place come first.
        assertEquals(starts[3], picked[0])
        assertEquals(starts[11], picked[1])
        // All of them are dense places, none repeated.
        assertTrue(picked.all { p -> starts.indexOf(p) in dense })
        assertEquals(5, picked.toSet().size)
    }

    @Test
    fun tenPlacesForTheWideProfile() {
        val starts = (0 until 14).map { 100_000L + it * 100_000L }
        val scores = starts.indices.map { (it % 5).toDouble() }
        val picked = DubSyncPlan.select(starts, scores, DubSyncPlan.WIDE)
        assertEquals(10, picked.size)
        assertEquals(10, picked.toSet().size)
        assertEquals(picked.min(), picked.sorted().first())
    }

    @Test
    fun withoutScoresThePlacesAreSpreadFromFirstToLast() {
        val starts = (0 until 14).map { 100_000L + it * 100_000L }
        val picked = DubSyncPlan.select(starts, List(14) { null }, DubSyncPlan.FAST)
        assertEquals(5, picked.size)
        assertEquals(starts.first(), picked[0])
        assertEquals(starts.last(), picked[1])
        assertEquals(5, picked.toSet().size)
    }

    @Test
    fun anyThreePicksAreSpreadOverTheFilm() {
        val starts = (0 until 14).map { 100_000L + it * 100_000L }
        val picked = DubSyncPlan.select(starts, List(14) { 1.0 }, DubSyncPlan.FAST).take(3)
        // Two ends and the middle: a drift can be fitted as soon as the third window is read.
        val sorted = picked.sorted()
        assertTrue(sorted[2] - sorted[0] >= 800_000L)
        assertTrue(sorted[1] > sorted[0] + 300_000L && sorted[1] < sorted[2] - 300_000L)
    }

    @Test
    fun fewerCandidatesThanWindowsKeepsAllOfThem() {
        val starts = listOf(100_000L, 200_000L, 300_000L)
        assertEquals(3, DubSyncPlan.select(starts, listOf(1.0, 2.0, 3.0), DubSyncPlan.FAST).size)
    }

    @Test
    fun reservePlacesAreTheDensestOnesNotChosen() {
        val starts = (0 until 14).map { 100_000L + it * 100_000L }
        val scores = starts.indices.map { it.toDouble() }
        val chosen = listOf(starts[0], starts[13], starts[6], starts[9], starts[3])
        val all = DubSyncPlan.withReserve(starts, scores, chosen)
        assertEquals(chosen, all.take(5))
        assertEquals(listOf(starts[12], starts[11], starts[10]), all.drop(5))
        assertEquals(all.size, all.toSet().size)
    }

    // ---- density ----

    private fun capture(frames: Int, hits: Boolean, silent: Boolean = false): ProbeCapture {
        val band = FloatArray(frames) { if (silent) 0f else 1e-4f }
        if (hits) {
            var i = 0
            while (i + 30 < frames) {
                for (k in 0 until 30) band[i + k] = (0.5 * Math.exp(-k / 6.0)).toFloat() + 1e-4f
                i += 120
            }
        }
        return ProbeCapture(Array(5) { band.copyOf() }, null, frames)
    }

    @Test
    fun hitsGiveAHigherDensityThanASteadyBed() {
        val steady = DubSyncPlan.onsetDensity(capture(1200, hits = false))
        val busy = DubSyncPlan.onsetDensity(capture(1200, hits = true))
        assertNotNull(steady)
        assertNotNull(busy)
        assertTrue("busy=$busy steady=$steady", busy!! > steady!! * 5 + 0.01)
    }

    @Test
    fun silenceOrNoAudioHasNoDensity() {
        assertNull(DubSyncPlan.onsetDensity(capture(1200, hits = false, silent = true)))
        assertNull(DubSyncPlan.onsetDensity(ProbeCapture(null, null, 1200)))
        assertNull(DubSyncPlan.onsetDensity(null))
    }
}

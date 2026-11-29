@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.source.MediaSource
import com.nuvio.tv.core.dub.DubAudioProbe
import com.nuvio.tv.core.dub.DubAutoSettings
import com.nuvio.tv.core.dub.DubSpeed
import com.nuvio.tv.core.dub.DubStretch
import com.nuvio.tv.core.dub.DubSyncAnalyzer
import com.nuvio.tv.core.dub.DubSyncPlan
import com.nuvio.tv.core.dub.ProbeCapture
import com.nuvio.tv.domain.model.ExternalAudio
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

private const val DUB_SYNC_TAG = "DubSync"

/**
 * After this many readable windows without ANY decodable original audio (TrueHD/DTS-HD without a
 * decoder) while an embedded subtitle track exists, the audio stage is skipped and the subtitles are used.
 */
private const val AUDIO_GIVE_UP_WINDOWS = 2

// What is read and where is in DubSyncPlan (30 s windows, or 2 min blocks on long films). The dub side
// of every stretch is read maxLag frames earlier and 2 * maxLag frames longer than the original side
// (the searched shift range, +-15 s, or +-60 s in the wide attempt): the dub is a small audio file, so
// the extra audio is cheap, while the original (the heavy one) stays as short as the window/block.

/** A window of the original that takes longer than this is given up on (slow source, stalled download). */
private const val SYNC_WINDOW_TIMEOUT_MS = 60_000L

/** The dub window is 3x longer (60 s: +-15 s of margin around 30 s), so it gets a little more time. */
private const val SYNC_DUB_TIMEOUT_MS = 60_000L

/** Wide attempt: the dub window is 150 s long (+-60 s of margin). */
private const val SYNC_DUB_TIMEOUT_WIDE_MS = 90_000L

/** A 2 min block of the original is read at 8x speed; the download is what takes time. */
private const val BLOCK_TIMEOUT_MS = 150_000L
private const val BLOCK_DUB_TIMEOUT_MS = 90_000L
private const val BLOCK_DUB_TIMEOUT_WIDE_MS = 150_000L

/** How long the first window may wait for the dub's length (a tiny header read, normally done long before). */
private const val SPEED_CHECK_WAIT_MS = 6_000L

/** The ratio is refined at most this many times per chain of runs (the measured slope is used each time). */
private const val MAX_REFINE_ROUNDS = 3

/** A drift result is stable when its lag at the start and the end of the film stays within this many ms. */
private const val DRIFT_STABLE_TOL_MS = 200

/** A shift smaller than this is below what people notice; leave the delay alone. */
private const val SYNC_IGNORE_BELOW_MS = 40

/** Subtitle-only results are accurate to roughly +-150 ms; smaller corrections would be noise. */
private const val SYNC_IGNORE_BELOW_MS_COARSE = 100

/** How long a run waits for the player to know the film's length (it is unknown right after a rebuild). */
private const val DURATION_WAIT_MS = 20_000L

/** How long a stretched run waits for the rebuilt player to be ready before it applies its result. */
private const val READY_WAIT_MS = 15_000L

/**
 * The film's length. Right after the media source is rebuilt (the dub was just stretched, a dub was
 * just attached) [Player.getDuration] is TIME_UNSET for a while; a run that started then used to give
 * up silently. [fallbackMs] (the length seen before the rebuild) is used at once when the player does
 * not know it yet, otherwise the player is waited for. Null: still unknown.
 */
private suspend fun awaitFilmDuration(player: Player, fallbackMs: Long?): Long? {
    val deadline = SystemClock.elapsedRealtime() + DURATION_WAIT_MS
    while (true) {
        val d = player.duration
        if (d != C.TIME_UNSET && d > 0L) return d
        if (fallbackMs != null && fallbackMs > 0L) return fallbackMs
        if (SystemClock.elapsedRealtime() >= deadline) return null
        delay(250)
    }
}

/** After a rebuild the new tracks are selected once the player is ready; the delay is applied to those. */
private suspend fun awaitPlayerReady(player: Player) {
    val deadline = SystemClock.elapsedRealtime() + READY_WAIT_MS
    while (player.playbackState != Player.STATE_READY && SystemClock.elapsedRealtime() < deadline) delay(250)
}

private fun directionText(lagMs: Int) = if (lagMs > 0) "geç" else "erken"

/** Audio menu entry: measures the dub that is currently selected. */
internal fun PlayerRuntimeController.syncDubAudio() {
    val player = _exoPlayer
    if (player == null) {
        Toast.makeText(context, "Senkron sadece ExoPlayer ile çalışır", Toast.LENGTH_LONG).show()
        return
    }
    // The selected audio group belongs to MergingMediaSource child N (0 = the video's own audio).
    val selectedGroup = player.currentTracks.groups
        .firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
    val child = selectedGroup?.mediaTrackGroup?.id?.substringBefore(':')?.toIntOrNull() ?: 0
    val audio = streamExternalAudios.getOrNull(child - 1)
    if (child <= 0 || audio == null) {
        Toast.makeText(context, "Önce harici dublaj sesini seçin", Toast.LENGTH_LONG).show()
        return
    }
    startDubSync(audio, silent = false)
}

/**
 * Hook for [attachExternalAudios]. A dub with a fixed delay in the recipe is left alone. A result
 * that was measured before for this exact video file and this dub is applied right away.
 * Otherwise nothing happens unless the "Dublajı otomatik senkronla" switch in the audio menu is on
 * (off by default: measuring reads several short stretches of the original stream, tens of MB each
 * for a 4K remux). The menu entry itself always works.
 */
internal fun PlayerRuntimeController.maybeAutoSyncDub(audio: ExternalAudio) {
    if (audio.audioDelayMs != null) return
    val remembered = DubSyncMemory.get(context, syncMemoryKey(audio))
    if (remembered != null) {
        Log.i(DUB_SYNC_TAG, "remembered delay for this video and dub: ${remembered}ms")
        val subtitleNote = if (remembered != 0) applyMeasuredDubDelay(remembered, audio.lang) else ""
        // The result is shown like a fresh measurement, so it is clear what was done (also in auto mode).
        Toast.makeText(
            context,
            if (remembered != 0) {
                "Dublaj ${abs(remembered)} ms ${directionText(-remembered)} kalıyordu, düzeltildi [kayıtlı sonuç]$subtitleNote"
            } else {
                "Dublaj zaten senkronda [kayıtlı sonuç]"
            },
            Toast.LENGTH_LONG
        ).show()
        return
    }
    if (DubAutoSettings.isAutoSyncEnabled(context)) startDubSync(audio, silent = true)
}

/** Same video file (name and size, because releases differ) + same dub source = same shift. */
internal fun PlayerRuntimeController.syncMemoryKey(audio: ExternalAudio): String =
    listOf(
        currentVideoId ?: contentId.orEmpty(),
        currentFilename.orEmpty(),
        (currentVideoSize ?: 0L).toString(),
        audio.sourceId ?: audio.url.substringBefore('#').substringBefore('?')
    ).joinToString("|")

private class SyncOutcome(
    val result: DubSyncAnalyzer.Result,
    /** Windows (or trusted blocks) the result is based on. */
    val windowsUsed: Int,
    /** False when not a single stretch of the sources could be read. */
    val readAny: Boolean,
    val elapsedMs: Long,
    /** Set when the first window already showed a known speed difference: the rest was skipped. */
    val earlyRatio: Double? = null,
    /** Length of the video file as the probes saw it (ms), -1 unknown. */
    val videoDurationMs: Long = -1L
)

/**
 * Reads stretches of the original and of the dub for one measurement run. [stretch] = how the dub is
 * read (its own time, put back on the film's time grid; 1.0 = not stretched), [maxLag] = the searched
 * shift range in frames ([DubSyncAnalyzer.MAX_LAG] or [DubSyncAnalyzer.WIDE_MAX_LAG]).
 */
private class SyncProbe(
    private val context: Context,
    private val newOriginal: () -> MediaSource,
    private val newDub: () -> MediaSource?,
    val stretch: Double,
    val maxLag: Int
) {
    private val marginMs: Long = maxLag.toLong() * DubSyncAnalyzer.FRAME_MS
    private val wide: Boolean = maxLag > DubSyncAnalyzer.MAX_LAG

    /** New MediaSource per probe; no cache key so nothing lands in the media cache, no side-loaded subtitles. */
    suspend fun original(startMs: Long, lengthMs: Long, withCues: Boolean): ProbeCapture? =
        DubAudioProbe.capture(
            context = context,
            source = newOriginal(),
            startMs = startMs,
            lengthMs = lengthMs,
            withCues = withCues,
            timeoutMs = if (lengthMs > DubSyncPlan.WINDOW_MS) BLOCK_TIMEOUT_MS else SYNC_WINDOW_TIMEOUT_MS
        )

    /** The dub for the film stretch [startMs, startMs + lengthMs) plus the margin on both sides, on the film's time grid. */
    suspend fun dub(startMs: Long, lengthMs: Long): ProbeCapture? {
        val source = newDub() ?: return null
        val filmLengthMs = lengthMs + 2 * marginMs
        val timeout = if (lengthMs > DubSyncPlan.WINDOW_MS) {
            if (wide) BLOCK_DUB_TIMEOUT_WIDE_MS else BLOCK_DUB_TIMEOUT_MS
        } else {
            if (wide) SYNC_DUB_TIMEOUT_WIDE_MS else SYNC_DUB_TIMEOUT_MS
        }
        return DubAudioProbe.capture(
            context,
            source,
            DubStretch.dubStartMs(startMs - marginMs, stretch),
            DubStretch.dubLengthMs(filmLengthMs, stretch),
            timeoutMs = timeout
        )?.let { DubStretch.toFilmTime(it, stretch, (filmLengthMs / DubSyncAnalyzer.FRAME_MS).toInt()) }
    }
}

/**
 * Window mode: up to [DubSyncPlan.MAX_WINDOWS] windows, audio first, subtitles only as a fallback,
 * stopped early once the result is stable (see [DubSyncPlan.EarlyStop]). [dubLengthJob] != null: the dub's
 * length is compared with the video's after the first window (a known speed difference ends the run at once).
 */
private suspend fun measureWindows(
    probe: SyncProbe,
    durationMs: Long,
    dubLengthJob: Deferred<Long?>?,
    startedAt: Long
): SyncOutcome = coroutineScope {
    val starts = DubSyncPlan.windowStarts(durationMs)
    val trace: (String) -> Unit = { Log.i(DUB_SYNC_TAG, it) }
    val cache = DubSyncAnalyzer.CurveCache(probe.maxLag)
    // The dub is a small audio file: its next window is read while the heavy original one is running.
    val dubJobs = HashMap<Int, Deferred<ProbeCapture?>>()
    fun dubWindow(i: Int): Deferred<ProbeCapture?> = dubJobs.getOrPut(i) {
        async { probe.dub(starts[i], DubSyncPlan.WINDOW_MS) }
    }

    val windows = ArrayList<Pair<ProbeCapture, ProbeCapture>>()
    // Film position (centre of the stretch) of each entry of [windows]: a drift needs it.
    val positions = ArrayList<Long>()
    var failed = 0
    var best: DubSyncAnalyzer.Result? = null
    // True once it is clear the original's audio cannot be used: only the subtitles are tried then.
    var audioSkipped = false
    var last: DubSyncAnalyzer.Result = DubSyncAnalyzer.Result.Unreliable("yeterli ses penceresi yok")
    var earlyRatio: Double? = null
    var videoDurationMs = -1L
    val stopOk = DubSyncPlan.EarlyStop()
    val stopDriftStart = DubSyncPlan.EarlyStop(DRIFT_STABLE_TOL_MS)
    val stopDriftEnd = DubSyncPlan.EarlyStop(DRIFT_STABLE_TOL_MS)

    for (i in starts.indices) {
        val original = async { probe.original(starts[i], DubSyncPlan.WINDOW_MS, withCues = true) }
        // On the first window of a speed check, the dub's length (already being read) is waited for first,
        // while the original downloads, so a known speed difference costs no dub window at all.
        var dubLen: Long? = null
        if (dubLengthJob != null && i == 0) {
            dubLen = withTimeoutOrNull(SPEED_CHECK_WAIT_MS) { dubLengthJob.await() }
        }
        dubWindow(i)
        if (i + 1 < starts.size) dubWindow(i + 1)
        val o = original.await()
        if (o != null && o.sourceDurationMs > 0L) videoDurationMs = o.sourceDurationMs
        if (dubLengthJob != null && i == 0 && dubLen != null && o != null && o.sourceDurationMs > 0L) {
            val known = DubSpeed.knownRatio(dubMs = dubLen, videoMs = o.sourceDurationMs)
            if (known != null) {
                earlyRatio = known
                break
            }
        }
        val d = dubWindow(i).await()
        dubJobs.remove(i)

        if (o != null && d != null) {
            windows.add(o to d)
            positions.add(starts[i] + DubSyncPlan.WINDOW_MS / 2)
        } else {
            failed++
        }
        Log.i(
            DUB_SYNC_TAG,
            "window ${i + 1}/${starts.size} at ${starts[i]}ms: ${if (o != null && d != null) "ok" else "failed"} " +
                "origAudio=${o?.bands != null} embeddedSubtitle=${o?.cueActivity != null} dub=${d != null} " +
                "elapsed=${SystemClock.elapsedRealtime() - startedAt}ms"
        )

        // Nothing readable at all: no point in trying further positions.
        if (windows.isEmpty() && failed >= 2) break

        // Audio first. Only when the original's audio is not decodable at all (and an embedded
        // subtitle exists) the audio stage is skipped right away instead of waiting for more windows.
        if (!audioSkipped && windows.size >= AUDIO_GIVE_UP_WINDOWS &&
            windows.none { it.first.bands != null } && windows.any { it.first.cueActivity != null }
        ) {
            audioSkipped = true
            Log.i(DUB_SYNC_TAG, "original audio not decodable, embedded subtitle present: skipping the audio stage")
        }

        if (windows.size >= DubSyncAnalyzer.MIN_WINDOWS) {
            // While more windows are coming the audio gets its chance first: no subtitle fallback yet.
            val subtitleOnly = audioSkipped
            val snapshot = windows.toList()
            val analyzed = withContext(Dispatchers.Default) {
                DubSyncAnalyzer.analyze(
                    snapshot, trace, positions.toList(),
                    subtitleFallback = subtitleOnly, skipAudio = subtitleOnly,
                    maxLag = probe.maxLag, cache = cache
                )
            }
            last = analyzed
            // Stop early: enough windows, spread over the film, and the same result several times in a row.
            val videoMs = if (videoDurationMs > 0L) videoDurationMs else durationMs
            val covered = DubSyncPlan.covers(positions, videoMs)
            val ok = analyzed as? DubSyncAnalyzer.Result.Ok
            val drift = analyzed as? DubSyncAnalyzer.Result.Drift
            val okStable = stopOk.accept(ok?.lagMs, windows.size, covered)
            val driftStartStable = stopDriftStart.accept(drift?.lagAtMs(0L), windows.size, covered)
            val driftEndStable = stopDriftEnd.accept(drift?.lagAtMs(videoMs), windows.size, covered)
            if (okStable || (driftStartStable && driftEndStable)) {
                best = analyzed
                break
            }
        }
    }
    // All windows are read and the audio gave nothing: now (and only now) the subtitles are tried,
    // on the same windows (the cues were captured with them, nothing is downloaded again).
    if (best == null && last is DubSyncAnalyzer.Result.Unreliable && !audioSkipped &&
        windows.size >= DubSyncAnalyzer.MIN_WINDOWS
    ) {
        val snapshot = windows.toList()
        last = withContext(Dispatchers.Default) {
            DubSyncAnalyzer.analyze(
                snapshot, trace, positions.toList(),
                subtitleFallback = true, maxLag = probe.maxLag, cache = cache
            )
        }
    }
    // The prefetched dub window that is not needed any more.
    coroutineContext[Job]?.children?.forEach { it.cancel() }

    SyncOutcome(
        result = best ?: last,
        windowsUsed = windows.size,
        readAny = windows.isNotEmpty(),
        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
        earlyRatio = earlyRatio,
        videoDurationMs = videoDurationMs
    )
}

/**
 * Block mode (long films): [DubSyncPlan.BLOCK_COUNT] blocks of [DubSyncPlan.BLOCK_MS] spread evenly over the
 * film, [DubSyncPlan.BLOCK_PARALLEL] read at a time, each with its own lag. A block that fails or is weak
 * is read again somewhere else in the same slice (up to [DubSyncPlan.BLOCK_ATTEMPTS] times).
 * Audio only: without decodable original audio the result is Unreliable and the caller uses windows.
 */
private suspend fun measureBlocks(
    probe: SyncProbe,
    durationMs: Long,
    dubLengthJob: Deferred<Long?>?,
    startedAt: Long
): SyncOutcome = coroutineScope {
    val trace: (String) -> Unit = { Log.i(DUB_SYNC_TAG, it) }
    val primaries = DubSyncPlan.blockStarts(durationMs)
    val good = HashMap<Int, DubSyncAnalyzer.BlockPoint>()
    val videoLength = AtomicLong(-1L)
    val anyRead = AtomicBoolean(false)
    val gate = Semaphore(DubSyncPlan.BLOCK_PARALLEL)

    // One block: original and dub side by side. null = unusable (unreadable, no audio, peak on the range's edge).
    suspend fun readBlock(st: Long): DubSyncAnalyzer.BlockPoint? = coroutineScope {
        val original = async { probe.original(st, DubSyncPlan.BLOCK_MS, withCues = false) }
        val dubCapture = async { probe.dub(st, DubSyncPlan.BLOCK_MS) }
        val o = original.await()
        val d = dubCapture.await()
        if (o != null && o.sourceDurationMs > 0L) videoLength.set(o.sourceDurationMs)
        if (o == null || d == null) {
            trace("block at ${st / 60_000} min: not readable (original=${o != null} dub=${d != null})")
            return@coroutineScope null
        }
        anyRead.set(true)
        withContext(Dispatchers.Default) {
            DubSyncAnalyzer.blockPoint(o, d, st + DubSyncPlan.BLOCK_MS / 2.0, probe.maxLag)
        }
    }

    fun record(idx: Int, st: Long, pt: DubSyncAnalyzer.BlockPoint?) {
        if (pt == null) {
            trace("block at ${st / 60_000} min: no measurement")
            return
        }
        val trusted = pt.z >= DubSyncAnalyzer.BLOCK_MIN_Z
        trace("block at ${st / 60_000} min: lag ${pt.lagMs.toInt()}ms z=${"%.1f".format(pt.z)}" + if (trusted) "" else " (weak, skipped)")
        if (trusted) good[idx] = pt
    }

    // A manual run on a dub that is not stretched yet: the first block is read alone and the dub's
    // length is compared with the video's length it reports, so a known speed difference (PAL 25 fps vs
    // 23.976 fps) is found after ONE block instead of after all of them have failed.
    var firstBlockRead = false
    if (dubLengthJob != null && primaries.isNotEmpty()) {
        val st = DubSyncPlan.blockAltStart(primaries[0], 0, durationMs)
        if (st != null) {
            record(0, st, readBlock(st))
            firstBlockRead = true
            val dubLen = withTimeoutOrNull(SPEED_CHECK_WAIT_MS) { dubLengthJob.await() }
            val vid = videoLength.get()
            if (dubLen != null && vid > 0L) {
                val known = DubSpeed.knownRatio(dubMs = dubLen, videoMs = vid)
                if (known != null) {
                    return@coroutineScope SyncOutcome(
                        result = DubSyncAnalyzer.Result.Unreliable("hız farkı"),
                        windowsUsed = 0,
                        readAny = true,
                        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                        earlyRatio = known,
                        videoDurationMs = vid
                    )
                }
            }
        }
    }

    for (attempt in 0 until DubSyncPlan.BLOCK_ATTEMPTS) {
        val jobs = primaries.indices
            .filter { it !in good && !(attempt == 0 && firstBlockRead && it == 0) }
            .mapNotNull { idx -> DubSyncPlan.blockAltStart(primaries[idx], attempt, durationMs)?.let { idx to it } }
        if (jobs.isEmpty()) break
        val read = jobs.map { (idx, st) ->
            async { gate.withPermit { Triple(idx, st, readBlock(st)) } }
        }.awaitAll()
        for ((idx, st, pt) in read) record(idx, st, pt)
        Log.i(
            DUB_SYNC_TAG,
            "blocks: ${good.size}/${primaries.size} trusted after attempt ${attempt + 1} " +
                "elapsed=${SystemClock.elapsedRealtime() - startedAt}ms"
        )
        if (good.size == primaries.size) break
    }

    SyncOutcome(
        result = DubSyncAnalyzer.analyzeBlocks(good.values.toList(), primaries.size, trace),
        windowsUsed = good.size,
        readAny = anyRead.get(),
        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
        videoDurationMs = videoLength.get()
    )
}

/**
 * Block mode on films of 30 min and longer; when it gives nothing (no decodable audio, too few trusted
 * blocks) the window mode is tried, which also has the embedded-subtitle fallback.
 */
private suspend fun runMeasurement(
    probe: SyncProbe,
    durationMs: Long,
    dubLengthJob: Deferred<Long?>?,
    startedAt: Long
): SyncOutcome {
    if (DubSyncPlan.useBlocks(durationMs)) {
        val blocks = measureBlocks(probe, durationMs, dubLengthJob, startedAt)
        if (blocks.earlyRatio != null || blocks.result !is DubSyncAnalyzer.Result.Unreliable) return blocks
        Log.i(DUB_SYNC_TAG, "block mode gave nothing (${blocks.result}): trying windows")
        // The speed check was already done by the first block when it could read the video's length.
        val check = dubLengthJob.takeIf { blocks.videoDurationMs <= 0L }
        return measureWindows(probe, durationMs, check, startedAt)
    }
    return measureWindows(probe, durationMs, dubLengthJob, startedAt)
}

/** Stretches the dub by [known] and measures what is left (a plain constant shift again). */
private fun PlayerRuntimeController.stretchAndResync(
    audio: ExternalAudio,
    known: Double,
    dubMs: Long?,
    videoMs: Long?,
    refineRound: Int = 0,
    wide: Boolean = false
) {
    Log.i(
        DUB_SYNC_TAG,
        "speed difference: dub=${dubMs}ms video=${videoMs}ms ratio=$known refineRound=$refineRound wide=$wide -> stretching the dub"
    )
    val shorter = known < 1.0
    Toast.makeText(
        context,
        if (refineRound > 0) {
            "Hız oranı inceltiliyor (%${DubStretch.percentText(known)}), kalan kayma yeniden ölçülecek…"
        } else {
            "Dublaj videodan %${DubStretch.percentText(known)} ${if (shorter) "kısa" else "uzun"}: " +
                "hız farkı bulundu. Dublaj ${if (shorter) "yavaşlatılıyor" else "hızlandırılıyor"}, " +
                "kalan kayma ölçülecek…"
        },
        Toast.LENGTH_LONG
    ).show()
    // Taken BEFORE the rebuild: right after it the player does not know the length for a while, and the
    // follow-up measurement used to give up on that without a word (until it was started by hand again).
    val filmMs = _exoPlayer?.duration?.takeIf { it != C.TIME_UNSET && it > 0L }
    val stretched = applyDubStretch(audio, known)
    if (stretched != null) {
        // This job is done; a new one measures the stretched dub.
        dubSyncJob = null
        startDubSync(
            stretched, silent = false, autoStretched = true, knownDurationMs = filmMs,
            refineRound = refineRound, wide = wide
        )
    }
}

private fun PlayerRuntimeController.startDubSync(
    audio: ExternalAudio,
    silent: Boolean,
    autoStretched: Boolean = false,
    knownDurationMs: Long? = null,
    /** How often the ratio was refined in this chain of runs (0 = not yet); refined at most [MAX_REFINE_ROUNDS] times. */
    refineRound: Int = 0,
    /** Search +-60 s instead of +-15 s: a 25 fps dub is off by more than 15 s (known ratio, or nothing found at +-15 s). */
    wide: Boolean = false
) {
    val player = _exoPlayer ?: return
    if (dubSyncJob?.isActive == true) {
        if (!silent) Toast.makeText(context, "Senkron ölçümü zaten çalışıyor…", Toast.LENGTH_SHORT).show()
        return
    }
    // Everything the probes need is captured now: the user may change stream while this runs.
    val streamUrl = currentStreamUrl
    val headers = currentHeaders
    val filename = currentFilename
    val responseHeaders = currentStreamResponseHeaders
    val mimeType = currentStreamMimeType
    val memoryKey = syncMemoryKey(audio)
    Toast.makeText(
        context,
        if (silent) "Dublaj otomatik senkronlanıyor… (filme göre 1-5 dk)" else "Dublaj senkronu ölçülüyor… (filme göre 1-5 dk)",
        Toast.LENGTH_LONG
    ).show()

    dubSyncJob = scope.launch {
        val durationMs = awaitFilmDuration(player, knownDurationMs)
        if (durationMs == null || durationMs < DubSyncPlan.MIN_DURATION_MS) {
            Log.i(DUB_SYNC_TAG, "not measured: film duration=$durationMs")
            if (!silent) Toast.makeText(context, "Otomatik senkron için içerik çok kısa ya da süre bilinmiyor", Toast.LENGTH_LONG).show()
            return@launch
        }
        // A manual run on a dub that is not stretched yet: its length (a tiny header read, in parallel
        // with the first window) is compared with the video's length the first window reports. A known
        // speed difference (PAL 25 fps vs 23.976 fps) is then found after ONE window, instead of after
        // all windows have failed. Only a KNOWN speed pair is ever stretched, in automatic runs too.
        val speedCheck = !DubStretch.isOn(audio.stretchRatio)
        val dubLengthJob: Deferred<Long?>? = if (speedCheck) {
            async {
                mediaSourceFactory.createExternalAudioSource(context, audio)
                    ?.let { DubAudioProbe.durationMs(context, it, timeoutMs = 15_000L) }
            }
        } else null
        val trace: (String) -> Unit = { Log.i(DUB_SYNC_TAG, it) }

        fun newOriginal(): MediaSource = mediaSourceFactory.createMediaSource(
            context = context,
            url = streamUrl,
            headers = headers,
            filename = filename,
            responseHeaders = responseHeaders,
            mimeTypeOverride = mimeType,
            cacheKey = null,
            externalAudios = emptyList(),
            useDiskCache = false
        )

        // [stretchRatio]: how the dub is read (not necessarily what is applied to the player: see the trials below).
        fun probe(stretchRatio: Double, wideRange: Boolean) = SyncProbe(
            context = context,
            newOriginal = { newOriginal() },
            newDub = { mediaSourceFactory.createExternalAudioSource(context, audio) },
            stretch = stretchRatio,
            maxLag = if (wideRange) DubSyncAnalyzer.WIDE_MAX_LAG else DubSyncAnalyzer.MAX_LAG
        )

        // The user may have switched stream or dub while we were measuring.
        fun userSwitched() = currentStreamUrl != streamUrl || streamExternalAudios.none { it.url == audio.url }

        val outcome = runMeasurement(
            probe(audio.stretchRatio, wide), durationMs, dubLengthJob, SystemClock.elapsedRealtime()
        )
        Log.i(
            DUB_SYNC_TAG,
            "done: used=${outcome.windowsUsed} elapsed=${outcome.elapsedMs}ms wide=$wide result=${outcome.result}"
        )

        if (userSwitched()) return@launch

        val early = outcome.earlyRatio
        if (early != null) {
            // A known PAL <-> film ratio: the shift can be larger than 15 s right from the start.
            stretchAndResync(audio, early, dubLengthJob?.await(), outcome.videoDurationMs, wide = true)
            return@launch
        }

        // Nothing found within +-15 s: once more with +-60 s (a 25 fps dub is off by more than 15 s).
        if (!wide && outcome.readAny &&
            (outcome.result is DubSyncAnalyzer.Result.Unreliable || outcome.result is DubSyncAnalyzer.Result.Jump)
        ) {
            Log.i(DUB_SYNC_TAG, "nothing within +-${DubSyncAnalyzer.MAX_LAG * DubSyncAnalyzer.FRAME_MS / 1000}s: widening to +-60s")
            if (!silent) {
                Toast.makeText(
                    context,
                    "Sonuç ±15 sn içinde bulunamadı, arama ±60 sn'ye genişletiliyor…",
                    Toast.LENGTH_LONG
                ).show()
            }
            dubSyncJob = null
            startDubSync(audio, silent, autoStretched, durationMs, refineRound, wide = true)
            return@launch
        }

        // A run that follows a stretch: the player was rebuilt a moment ago. Let it settle (and select
        // the dub again) so the delay lands on the right track.
        if (autoStretched) awaitPlayerReady(player)
        // What the stretch did, said once more together with the result so it is confirmed on screen.
        val stretchNote = if (autoStretched && DubStretch.isOn(audio.stretchRatio)) {
            "Hız farkı giderildi (dublaj %${DubStretch.percentText(audio.stretchRatio)} " +
                "${if (audio.stretchRatio < 1.0) "yavaşlatıldı" else "hızlandırıldı"}). "
        } else ""

        when (val r = outcome.result) {
            is DubSyncAnalyzer.Result.Ok -> {
                val ignoreBelow = if (r.precise) SYNC_IGNORE_BELOW_MS else SYNC_IGNORE_BELOW_MS_COARSE
                if (abs(r.lagMs) < ignoreBelow) {
                    DubSyncMemory.put(context, memoryKey, 0)
                    Toast.makeText(context, "${stretchNote}Dublaj zaten senkronda (${r.lagMs} ms)", Toast.LENGTH_LONG).show()
                } else {
                    // Dub plays later than the original -> the audio has to come earlier: negative delay.
                    val subtitleNote = applyMeasuredDubDelay(-r.lagMs, audio.lang)
                    DubSyncMemory.put(context, memoryKey, -r.lagMs)
                    val dir = directionText(r.lagMs)
                    val note = if (r.precise) "" else " (yaklaşık; gerekirse elle ince ayar yapın)"
                    Toast.makeText(
                        context,
                        "${stretchNote}Dublaj ${abs(r.lagMs)} ms $dir kalıyordu, düzeltildi$note [${r.method.label}, ${outcome.elapsedMs / 1000} sn]$subtitleNote",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            is DubSyncAnalyzer.Result.Drift -> {
                // Not remembered: the memory holds ONE delay per video and dub, and this one changes.
                val perMinuteMs = Math.round(r.slope * 60_000).toInt()
                val lagNow = r.lagAtMs(player.currentPosition)
                Log.i(DUB_SYNC_TAG, "drift: slope=${r.slope} offset=${r.offsetMs}ms lagNow=${lagNow}ms inliers=${r.inliers}/${r.windows}")
                if (DubStretch.isOn(audio.stretchRatio)) {
                    // The ratio of a stretch is one of a few nominal ones; the true one can differ by ~0.1%
                    // (about 5 s over a film). What is left over is the slope: use it to refine the ratio
                    // (snapped to a nominal one when it is that close), up to MAX_REFINE_ROUNDS times.
                    if (autoStretched && DubSpeed.isWrongHypothesis(r.slope)) {
                        Log.i(DUB_SYNC_TAG, "stretch ${audio.stretchRatio} left slope ${r.slope}: wrong guess, taken back")
                        applyDubStretch(audio, 1.0)
                        if (!silent) {
                            Toast.makeText(context, "Hız farkı varsayımı tutmadı, uzatma geri alındı. Elle ayarlayın.", Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                    if (refineRound < MAX_REFINE_ROUNDS) {
                        val better = DubSpeed.refinedSnapped(audio.stretchRatio, r.slope)
                        if (better != null) {
                            stretchAndResync(audio, better, null, outcome.videoDurationMs, refineRound = refineRound + 1, wide = wide)
                            return@launch
                        }
                    }
                    // The ratio was refined as often as allowed and it still drifts clearly: the guess behind
                    // the stretch was wrong. Do not leave it playing; take it back like the other failures.
                    if (autoStretched && refineRound >= MAX_REFINE_ROUNDS && DubSpeed.refinementFailed(r.slope)) {
                        Log.i(DUB_SYNC_TAG, "refined stretch ${audio.stretchRatio} still leaves slope ${r.slope}: taken back")
                        applyDubStretch(audio, 1.0)
                        if (!silent) {
                            Toast.makeText(context, "Oran inceltmesi kaymayı gidermedi, uzatma geri alındı. Elle ayarlayın.", Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                }
                val dir = if (r.slope < 0) "öne kayıyor (dublaj hızlı)" else "geride kalıyor (dublaj yavaş)"
                val head = "Kayma sabit değil: dublaj dakikada ~${abs(perMinuteMs)} ms $dir${DubSpeed.slopeHint(r.slope)}"
                // Applied in automatic runs too, exactly like a manual one.
                if (abs(lagNow) >= SYNC_IGNORE_BELOW_MS_COARSE) applyMeasuredDubDelay(-lagNow, audio.lang)
                Toast.makeText(
                    context,
                    "$head. Şu anki konuma göre ayarlandı (${-lagNow} ms); ilerledikçe yeniden senkronlayın [${r.method.label}]",
                    Toast.LENGTH_LONG
                ).show()
            }
            is DubSyncAnalyzer.Result.Unreliable, is DubSyncAnalyzer.Result.Jump -> {
                val reason = if (r is DubSyncAnalyzer.Result.Jump) {
                    jumpText(r)
                } else if (!outcome.readAny) {
                    "kaynak okunamadı"
                } else {
                    (r as DubSyncAnalyzer.Result.Unreliable).reason
                }
                Log.i(DUB_SYNC_TAG, "unreliable: $reason")
                if (autoStretched) {
                    // The stretch did not make the dub measurable: do not leave a guess playing.
                    applyDubStretch(audio, 1.0)
                    if (!silent) Toast.makeText(context, "Uzatma sonuç vermedi, geri alındı ($reason). Elle ayarlayın.", Toast.LENGTH_LONG).show()
                    return@launch
                }
                // Not remembered: a failed measurement says nothing about the shift.
                run {
                    // A dub at another speed (25 fps vs 23.976 fps) drifts by minutes: far beyond what the
                    // windows can see. The two lengths tell. Only now, so a good result costs nothing extra.
                    val lengths = coroutineScope {
                        val videoLength = async {
                            outcome.videoDurationMs.takeIf { it > 0L } ?: DubAudioProbe.durationMs(context, newOriginal())
                        }
                        val dubLength = async {
                            dubLengthJob?.await()
                                ?: mediaSourceFactory.createExternalAudioSource(context, audio)
                                    ?.let { DubAudioProbe.durationMs(context, it) }
                        }
                        videoLength.await() to dubLength.await()
                    }
                    val video = lengths.first
                    val dub = lengths.second

                    // The lengths differ by exactly a known speed change (PAL 25 fps vs film 23.976 fps):
                    // play the dub slower (or faster) by that factor, pitch kept, and measure what is left,
                    // which is a plain constant shift again. Not when it is stretched already.
                    val known = if (video != null && dub != null && !DubStretch.isOn(audio.stretchRatio)) {
                        DubSpeed.knownRatio(dubMs = dub, videoMs = video)
                    } else {
                        null
                    }
                    if (known != null) {
                        stretchAndResync(audio, known, dub, video, wide = true)
                        return@launch
                    }
                    // The lengths differ, but not by a known speed change, and +-60 s found nothing either:
                    // try the known speed pairs one after the other, the likeliest first (manual runs only: it is a
                    // guess, and an automatic run does not change anything on a guess). The dub is only READ
                    // at that speed here (the player is not touched); the first pair that gives a result is
                    // then applied for real and measured again.
                    if (!silent && wide && video != null && dub != null && DubSpeed.lengthsDiffer(dubMs = dub, videoMs = video)) {
                        for (ratio in DubSpeed.trialRatios(dubShorter = dub < video)) {
                            if (userSwitched()) return@launch
                            Log.i(DUB_SYNC_TAG, "trying known speed pair x$ratio")
                            run {
                                Toast.makeText(
                                    context,
                                    "25 fps olabilir: dublaj x${"%.5f".format(java.util.Locale.US, ratio)} oranında deneniyor…",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            val trial = runMeasurement(probe(ratio, true), durationMs, null, SystemClock.elapsedRealtime())
                            Log.i(DUB_SYNC_TAG, "trial x$ratio: ${trial.result}")
                            if (userSwitched()) return@launch
                            if (trial.result is DubSyncAnalyzer.Result.Ok || trial.result is DubSyncAnalyzer.Result.Drift) {
                                stretchAndResync(audio, ratio, dub, video, wide = true)
                                return@launch
                            }
                        }
                    }
                    val speedNote = if (video != null && dub != null) DubSpeed.explain(dubMs = dub, videoMs = video) else null
                    val suffix = speedNote?.let { " — $it" }.orEmpty()
                    val tail = "elle ayarlayın"
                    Toast.makeText(context, "Otomatik senkron güvenilir değil, $tail ($reason)$suffix", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

/** "Kayma film boyunca sabit değil: 20. dk +1,2 sn, 60. dk +3,4 sn …" for the blocks that disagree. */
private fun jumpText(r: DubSyncAnalyzer.Result.Jump): String {
    val shown = if (r.points.size <= 4) r.points else DubSyncPlan.spreadOrder(r.points).take(4).sortedBy { it.posMs }
    val parts = shown.joinToString(", ") {
        val sec = String.format(java.util.Locale.US, "%+.1f", it.lagMs / 1000.0).replace('.', ',')
        "${Math.round(it.posMs / 60_000.0)}. dk $sec sn"
    }
    return "kayma film boyunca sabit ya da düz bir doğru değil (kurgu farkı olabilir): $parts"
}

/**
 * Sets (not adds to) the stream delay, so measuring twice never stacks. The subtitle delay is then set
 * to the same value (see [mirrorAudioDelayToSubtitle]). Returns a short note for the toast ("" if none).
 */
private fun PlayerRuntimeController.applyMeasuredDubDelay(delayMs: Int, lang: String): String {
    audioDelayParts = audioDelayParts.withStream(delayMs, lang)
    syncStreamDelayWithSelectedTracks(forceApply = true)
    Log.i(DUB_SYNC_TAG, "Measured dub delay applied: ${delayMs}ms (total ${audioDelayParts.totalMs}ms)")
    return mirrorAudioDelayToSubtitle()
}

/** Per controller: what the subtitle delay was before it was mirrored, and what the mirror set it to. */
private class SubtitleMirror {
    var streamUrl: String? = null
    var previousMs: Int = 0
    var mirroredMs: Int? = null
    var watcher: Job? = null
}

private val subtitleMirrors = java.util.WeakHashMap<PlayerRuntimeController, SubtitleMirror>()

private fun PlayerRuntimeController.subtitleMirror(): SubtitleMirror {
    val m = synchronized(subtitleMirrors) { subtitleMirrors.getOrPut(this) { SubtitleMirror() } }
    if (m.streamUrl != currentStreamUrl) {
        // Another stream: nothing of the old one applies any more.
        m.watcher?.cancel()
        m.watcher = null
        m.mirroredMs = null
        m.previousMs = 0
        m.streamUrl = currentStreamUrl
    }
    return m
}

/** The user subtitle delay, pushed to the same places the subtitle auto-sync pushes it to. */
private fun PlayerRuntimeController.setUserSubtitleDelayMs(delayMs: Int) {
    val us = delayMs.toLong() * 1000L
    subtitleDelayUs.set(us)
    _exoPlayer?.getAssHandlerCompat()?.let { it.subtitleDelayUs = us + streamSubtitleDelayUs.get() }
    _uiState.update { it.copy(subtitleDelayMs = delayMs) }
    refreshActiveSubtitleTrackAfterTimingChange()
}

/**
 * Makes the subtitle delay equal to the audio delay the dub has now: same number, same sign (audio
 * -2300 ms -> subtitle -2300 ms), so subtitles keep following the dub after a sync.
 *
 * - The value is what the audio panel shows once the dub is the selected audio (device delay + the
 *   dub's delay), not what it shows this very moment: right after the dub is attached the player may not
 *   have selected it yet, and the stream part only counts while it is.
 * - Embedded subtitles in the dub's language already get the stream offset on top of the user delay
 *   ([applyStreamSubtitleOffset]); that part is taken off, so the result is the audio value, not twice it.
 * - Same path as the subtitle auto-sync ([applySubtitleAutoSyncCue]) but not persisted: the next session
 *   gets it again from the remembered dub delay.
 * - The delay the subtitles had before is kept; switching back to the original audio puts it back
 *   (see [watchAudioSelectionForSubtitleMirror]).
 *
 * Returns a short note for the result toast, "" when nothing changed.
 */
internal fun PlayerRuntimeController.mirrorAudioDelayToSubtitle(): String {
    val m = subtitleMirror()
    val audioMs = audioDelayParts.copy(streamAudioActive = true).totalMs
    val newDelayMs = (audioMs - (streamSubtitleDelayUs.get() / 1000L).toInt())
        .coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS)
    val currentMs = (subtitleDelayUs.get() / 1000L).toInt()
    watchAudioSelectionForSubtitleMirror(m)
    if (currentMs == newDelayMs) {
        if (m.mirroredMs == null) m.mirroredMs = newDelayMs // already there; nothing to put back later
        return ""
    }
    if (m.mirroredMs == null) m.previousMs = currentMs
    m.mirroredMs = newDelayMs
    setUserSubtitleDelayMs(newDelayMs)
    Log.i(DUB_SYNC_TAG, "Subtitle delay set to the audio delay: ${newDelayMs}ms (audio ${audioMs}ms, was ${m.previousMs}ms)")
    return " Altyazı gecikmesi de ${formatAutoSyncDelay(newDelayMs)} yapıldı."
}

/**
 * While the mirror is in force: back to the original audio -> the subtitle delay it had before comes back
 * (only if the user has not changed it by hand since); back to the dub -> mirrored again.
 */
private fun PlayerRuntimeController.watchAudioSelectionForSubtitleMirror(m: SubtitleMirror) {
    if (m.watcher?.isActive == true) return
    val controller = this
    m.watcher = scope.launch {
        // The first value is the selection at this moment (the dub may not be selected yet): skipped.
        _uiState.map { it.selectedAudioTrackIndex }.distinctUntilChanged().drop(1).collect {
            controller.onAudioSelectionChangedForSubtitleMirror(m)
        }
    }
}

private fun PlayerRuntimeController.onAudioSelectionChangedForSubtitleMirror(m: SubtitleMirror) {
    val state = _uiState.value
    val selected = state.audioTracks.getOrNull(state.selectedAudioTrackIndex)
    val dubActive = StreamDelayScope.appliesToAudio(
        streamLanguage = audioDelayParts.streamLanguage,
        selectedAudioLanguage = selected?.language,
        hasSelectedAudio = selected != null
    )
    if (dubActive) {
        mirrorAudioDelayToSubtitle()
        return
    }
    val mirrored = m.mirroredMs ?: return
    m.mirroredMs = null
    // The user changed it by hand in the meantime: theirs stays.
    if ((subtitleDelayUs.get() / 1000L).toInt() != mirrored) return
    setUserSubtitleDelayMs(m.previousMs)
    Log.i(DUB_SYNC_TAG, "Original audio selected: subtitle delay back to ${m.previousMs}ms")
}

/**
 * Remembers the delay that was measured (or confirmed as 0) per video file + dub, on this device.
 * Newest 300 entries are kept.
 */
internal object DubSyncMemory {
    private const val PREFS = "dub_sync_memory"
    private const val MAX_ENTRIES = 300

    fun get(context: Context, key: String): Int? = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, null)?.substringBefore(';')?.toIntOrNull()
    }.getOrNull()

    fun put(context: Context, key: String, delayMs: Int) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val edit = prefs.edit()
            edit.putString(key, "$delayMs;${System.currentTimeMillis()}")
            val all = prefs.all
            if (all.size >= MAX_ENTRIES) {
                all.entries
                    .sortedBy { (it.value as? String)?.substringAfter(';')?.toLongOrNull() ?: 0L }
                    .take(all.size - MAX_ENTRIES + 1)
                    .forEach { edit.remove(it.key) }
            }
            edit.apply()
        }
    }
}

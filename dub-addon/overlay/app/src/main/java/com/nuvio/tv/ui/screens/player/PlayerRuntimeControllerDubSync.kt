@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import com.nuvio.tv.core.dub.DubAudioProbe
import com.nuvio.tv.core.dub.DubAutoSettings
import com.nuvio.tv.core.dub.DubSpeed
import com.nuvio.tv.core.dub.DubStretch
import com.nuvio.tv.core.dub.DubSyncAnalyzer
import com.nuvio.tv.core.dub.DubSyncPlan
import com.nuvio.tv.core.dub.DubSyncProgress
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
import kotlin.math.abs

private const val DUB_SYNC_TAG = "DubSync"

/** Films shorter than this are not measured (the dub side starts 15 s earlier, and there is too little music). */
/** Automatic runs wait this long after the player is ready before measuring. */
private const val AUTO_SYNC_SETTLE_MS = 10_000L

/** An automatic run that finds nothing is tried once more after this long (the sources are settled by then). */
private const val AUTO_SYNC_RETRY_DELAY_MS = 30_000L
private const val SYNC_MIN_DURATION_MS = 8 * 60_000L

// Where and how much is read (5 x 15 s) is decided in
// [DubSyncPlan]: the stretches are taken from the places where the DUB is dense in music/effects.

/**
 * After this many readable windows without ANY decodable original audio (TrueHD/DTS-HD without a
 * decoder) while an embedded subtitle track exists, the audio stage is skipped and the subtitles are used.
 */
private const val AUDIO_GIVE_UP_WINDOWS = 2

/** A window that takes longer than this is given up on (slow source, stalled download). */
private const val SYNC_WINDOW_TIMEOUT_MS = 30_000L

/**
 * The dub side of a window is read this much earlier and this much longer on each side than the
 * original's (the searched shift range, +-15 s): the dub is a small audio file, so the extra
 * 30 s are cheap, while the original (the heavy one) stays at the profile's window length.
 */
private val SYNC_DUB_MARGIN_MS: Long = DubSyncAnalyzer.MAX_LAG.toLong() * DubSyncAnalyzer.FRAME_MS

/** The dub window is longer (30 s of extra audio), so it gets a little more time. */
private const val SYNC_DUB_TIMEOUT_MS = 40_000L

/** One density sample of the dub is a few seconds of a small audio file. */
private const val SCAN_SAMPLE_TIMEOUT_MS = 15_000L

/** Sampling the dub for its dense places may take this long in total; what is missing counts as "unknown". */
private const val SCAN_TOTAL_TIMEOUT_MS = 25_000L

/** How long the first window may wait for the dub's length (a tiny header read, normally done long before). */
private const val SPEED_CHECK_WAIT_MS = 6_000L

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
    val audio = selectedDubAudio()
    if (audio == null) {
        Toast.makeText(context, "Önce harici dublaj sesini seçin", Toast.LENGTH_LONG).show()
        return
    }
    startDubSync(audio, silent = false)
}

/** The dub that is playing now, null when it is the video's own audio. */
private fun PlayerRuntimeController.selectedDubAudio(): ExternalAudio? {
    // The selected audio group belongs to MergingMediaSource child N (0 = the video's own audio).
    val selectedGroup = _exoPlayer?.currentTracks?.groups
        ?.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
    val child = selectedGroup?.mediaTrackGroup?.id?.substringBefore(':')?.toIntOrNull() ?: 0
    return streamExternalAudios.getOrNull(child - 1)
}

private fun PlayerRuntimeController.anotherDubSelected(audio: ExternalAudio): Boolean =
    selectedDubAudio()?.let { it.url != audio.url } == true

/**
 * Every dub has its own shift, but the player holds ONE stream delay for the language. So when the
 * user picks another dub in the audio menu, the delay is replaced by that dub's own one (recipe or
 * remembered), or removed when it was never measured. Called when a dub is selected on attach.
 */
internal fun PlayerRuntimeController.followDubSelection(chosen: ExternalAudio) {
    val player = _exoPlayer ?: return
    val previous = dubDelayOwner
    dubDelayOwner = currentStreamUrl to chosen.url
    // A dub added later in the same stream must not start with the previous dub's delay.
    if (previous != null && previous.first == currentStreamUrl && previous.second != chosen.url &&
        audioDelayParts.streamMs != 0
    ) {
        applyMeasuredDubDelay(0, chosen.lang)
    }
    if (dubSelectionPlayer === player) return
    dubSelectionPlayer = player
    player.addListener(object : Player.Listener {
        override fun onTracksChanged(tracks: Tracks) {
            val audio = selectedDubAudio() ?: return
            val owner = dubDelayOwner
            if (owner?.first != currentStreamUrl || owner.second == audio.url) return
            dubDelayOwner = currentStreamUrl to audio.url
            val known = audio.audioDelayMs ?: DubSyncMemory.get(context, syncMemoryKey(audio))
            Log.i(DUB_SYNC_TAG, "dub switched to [${audio.label}], its delay: ${known ?: "not measured"}")
            if (known != null || audioDelayParts.streamMs != 0) applyMeasuredDubDelay(known ?: 0, audio.lang)
            if (known == null && DubAutoSettings.isAutoSyncEnabled(context)) startDubSync(audio, silent = true)
        }
    })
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

/** [complete] = false: the read stopped early (timeout), a large part of the search range is missing. */
private class DubRead(val capture: ProbeCapture?, val complete: Boolean)

/** A dub window that is shorter than asked for by more than this is read again. */
private const val DUB_SHORT_FRAMES = 100

private class SyncOutcome(
    val result: DubSyncAnalyzer.Result,
    val windowsUsed: Int,
    val elapsedMs: Long,
    /** Set when the first window already showed a known speed difference: the rest was skipped. */
    val earlyRatio: Double? = null,
    /** Length of the video file as the probes saw it (ms), -1 unknown. */
    val videoDurationMs: Long = -1L,
    /** Why the windows could not be read (only shown when none was measured). */
    val failures: List<String> = emptyList()
)

/** Stretches the dub by [known] and measures what is left (a plain constant shift again). */
private fun PlayerRuntimeController.stretchAndResync(
    audio: ExternalAudio,
    known: Double,
    dubMs: Long?,
    videoMs: Long?,
    refined: Boolean = false
) {
    // The rebuild would select [audio] again, against the user's newer choice.
    if (anotherDubSelected(audio)) return
    Log.i(
        DUB_SYNC_TAG,
        "speed difference: dub=${dubMs}ms video=${videoMs}ms ratio=$known refined=$refined -> stretching the dub"
    )
    val shorter = known < 1.0
    Toast.makeText(
        context,
        if (refined) {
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
        startDubSync(stretched, silent = false, autoStretched = true, knownDurationMs = filmMs, refined = refined)
    }
}

private fun PlayerRuntimeController.startDubSync(
    audio: ExternalAudio,
    silent: Boolean,
    autoStretched: Boolean = false,
    knownDurationMs: Long? = null,
    /** True when this run follows a refinement of the ratio: it is refined at most once. */
    refined: Boolean = false,
    /** True for the one repeat of an automatic run that found nothing. */
    autoRetried: Boolean = false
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
    // A dub that is being stretched is read in its own time; its captures are put back on the film's time grid.
    val stretch = audio.stretchRatio
    Toast.makeText(
        context,
        if (silent) "Dublaj otomatik senkronlanıyor… (yaklaşık 1 dk)" else "Dublaj senkronu ölçülüyor… (yaklaşık 1 dk)",
        Toast.LENGTH_LONG
    ).show()

    val progress = DubSyncProgress.start()
    dubSyncJob = scope.launch {
        // Automatic runs start right when the dub is attached: the main player, the dub source and the
        // film source are all still busy. Wait until the player is ready plus a short settle time, so the
        // probes do not compete with it. A stretch restart is already settled.
        if (silent && !autoStretched && !autoRetried) {
            awaitPlayerReady(player)
            delay(AUTO_SYNC_SETTLE_MS)
        }
        val durationMs = awaitFilmDuration(player, knownDurationMs)
        if (durationMs == null || durationMs < SYNC_MIN_DURATION_MS) {
            Log.i(DUB_SYNC_TAG, "not measured: film duration=$durationMs")
            if (!silent) Toast.makeText(context, "Otomatik senkron için içerik çok kısa ya da süre bilinmiyor", Toast.LENGTH_LONG).show()
            return@launch
        }
        // The dub's length (a tiny header read) is started now, in parallel. ORDER OF THE DECISION: first the
        // shift of the audio is looked at; only when that shows nothing within +-15 s the two lengths are
        // compared (a known speed change, 25 fps vs 23.976 fps, is then stretched away and the rest measured
        // again). A different length alone is never enough: a logo or cut gives a length difference with a
        // plain constant shift. Only a KNOWN speed pair is ever stretched, in automatic runs too.
        val speedCheck = !DubStretch.isOn(audio.stretchRatio)
        val dubLengthJob: Deferred<Long?>? = if (speedCheck) {
            async {
                mediaSourceFactory.createExternalAudioSource(context, audio)
                    ?.let { DubAudioProbe.durationMs(context, it, timeoutMs = 15_000L) }
            }
        } else null
        val trace: (String) -> Unit = { Log.i(DUB_SYNC_TAG, it) }
        val runStartedAt = SystemClock.elapsedRealtime()
        var videoDurationMs = -1L

        // ---- where to read: the dense places of the DUB (small file), sampled once per run ----
        var candidates: List<Long>? = null
        var densities: List<Double?> = emptyList()
        suspend fun placesFor(profile: DubSyncPlan.Profile): List<Long> {
            if (candidates == null) {
                val starts = DubSyncPlan.candidateStarts(durationMs)
                val gate = Semaphore(DubSyncPlan.SCAN_PARALLEL)
                var scannedCount = 0
                val scores = withTimeoutOrNull(SCAN_TOTAL_TIMEOUT_MS) {
                    coroutineScope {
                        starts.map { start ->
                            async {
                                gate.withPermit {
                                    val source = mediaSourceFactory.createExternalAudioSource(context, audio)
                                    if (source == null) null
                                    else {
                                        val frames = (DubSyncPlan.SCAN_MS / DubSyncAnalyzer.FRAME_MS).toInt()
                                        val sample = DubAudioProbe.capture(
                                            context,
                                            source,
                                            DubStretch.dubStartMs(start, stretch),
                                            DubStretch.dubLengthMs(DubSyncPlan.SCAN_MS, stretch),
                                            timeoutMs = SCAN_SAMPLE_TIMEOUT_MS
                                        )?.let { DubStretch.toFilmTime(it, stretch, frames) }
                                        DubSyncPlan.onsetDensity(sample)
                                    }.also { DubSyncProgress.scanned(progress, ++scannedCount, starts.size) }
                                }
                            }
                        }.awaitAll()
                    }
                } ?: List(starts.size) { null }
                candidates = starts
                densities = scores
                Log.i(
                    DUB_SYNC_TAG,
                    "dub density: " + starts.indices.joinToString(" ") {
                        "${starts[it] / 1000}s=${densities[it]?.let { d -> "%.3f".format(d) } ?: "-"}"
                    } + " elapsed=${SystemClock.elapsedRealtime() - runStartedAt}ms"
                )
            }
            return DubSyncPlan.select(candidates!!, densities, profile)
        }

        /** One measurement: [profile].count stretches of [profile].windowMs, in reading order. */
        suspend fun runPass(profile: DubSyncPlan.Profile, earlyCheck: Boolean): SyncOutcome {
            val starts = placesFor(profile)
            val winMs = profile.windowMs
            Log.i(DUB_SYNC_TAG, "pass ${profile.label}: ${starts.size} x ${winMs / 1000}s at ${starts.map { it / 1000 }} (s)")
            return coroutineScope {
                // The dub is a small audio file: its next window is read while the heavy original one is running.
                val dubJobs = HashMap<Int, Deferred<DubRead>>()
                // Reading order; a stretch that could not be read is appended once more at the end.
                val queue = ArrayList(starts)
                val retried = HashSet<Long>()
                // Why a window could not be read; shown when no window at all could be measured.
                val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
                fun dubWindow(i: Int): Deferred<DubRead> = dubJobs.getOrPut(i) {
                    val start = queue[i]
                    async {
                        val source = mediaSourceFactory.createExternalAudioSource(context, audio)
                        if (source == null) {
                            failures.add("dublaj kaynağı açılamadı")
                            DubRead(null, false)
                        }
                        else {
                            val filmLengthMs = winMs + 2 * SYNC_DUB_MARGIN_MS
                            val dubLengthMs = DubStretch.dubLengthMs(filmLengthMs, stretch)
                            val raw = DubAudioProbe.capture(
                                context,
                                source,
                                DubStretch.dubStartMs(start - SYNC_DUB_MARGIN_MS, stretch),
                                dubLengthMs,
                                timeoutMs = SYNC_DUB_TIMEOUT_MS,
                                onFailure = { failures.add("dublaj: $it") }
                            )
                            DubRead(
                                raw?.let { DubStretch.toFilmTime(it, stretch, (filmLengthMs / DubSyncAnalyzer.FRAME_MS).toInt()) },
                                raw != null && raw.frames >= dubLengthMs / DubSyncAnalyzer.FRAME_MS - DUB_SHORT_FRAMES
                            )
                        }
                    }
                }

                val windows = ArrayList<Pair<ProbeCapture, ProbeCapture>>()
                // Film position (centre of the stretch) of each entry of [windows]: a drift needs it.
                val positions = ArrayList<Long>()
                var failed = 0
                var best: DubSyncAnalyzer.Result.Ok? = null
                var earlyRatio: Double? = null
                var earlyDone = !earlyCheck
                // True once it is clear the original's audio cannot be used: only the subtitles are tried then.
                var audioSkipped = false
                var last: DubSyncAnalyzer.Result = DubSyncAnalyzer.Result.Unreliable("yeterli ses penceresi yok")

                var next = 0
                while (next < queue.size) {
                    val i = next++
                    val start = queue[i]
                    // New MediaSource per probe; no cache key so nothing lands in the media cache. No
                    // subtitleConfigurations are passed on purpose: only subtitles inside the media count.
                    val original = async {
                        DubAudioProbe.capture(
                            context = context,
                            source = mediaSourceFactory.createMediaSource(
                                context = context,
                                url = streamUrl,
                                headers = headers,
                                filename = filename,
                                responseHeaders = responseHeaders,
                                mimeTypeOverride = mimeType,
                                cacheKey = null,
                                externalAudios = emptyList(),
                                useDiskCache = false
                            ),
                            startMs = start,
                            lengthMs = winMs,
                            withCues = true,
                            timeoutMs = SYNC_WINDOW_TIMEOUT_MS,
                            onFailure = { failures.add("orijinal: $it") }
                        )
                    }
                    dubWindow(i)
                    if (i + 1 < queue.size) dubWindow(i + 1)
                    val o = original.await()
                    DubSyncProgress.windows(progress, 2 * i + 1, queue.size)
                    if (o != null && o.sourceDurationMs > 0L) videoDurationMs = o.sourceDurationMs
                    val read = dubWindow(i).await()
                    dubJobs.remove(i)
                    val d = read.capture
                    if (d != null && !read.complete) failures.add("dublaj tam okunamadı")

                    // A slow or dropped connection is the usual reason for a missing window, and with only
                    // five of them each one counts: it gets a second chance after the others.
                    val again = (o == null || d == null || !read.complete) && retried.add(start)
                    if (again) {
                        queue.add(start)
                        failed++
                    } else if (o != null && d != null) {
                        windows.add(o to d)
                        positions.add(start + winMs / 2)
                    } else {
                        failed++
                    }
                    Log.i(
                        DUB_SYNC_TAG,
                        "window ${i + 1}/${queue.size} at ${start}ms: ${if (again) "retry later" else if (o != null && d != null) "ok" else "failed"} " +
                            "origAudio=${o?.bands != null} embeddedSubtitle=${o?.cueActivity != null} dub=${d != null} " +
                            "dubComplete=${read.complete} elapsed=${SystemClock.elapsedRealtime() - runStartedAt}ms"
                    )

                    DubSyncProgress.windows(progress, 2 * i + 2, queue.size)

                    // Nothing readable at all: no point in trying further positions.
                    if (windows.isEmpty() && failed >= 3) break

                    // The earliest and the latest dense place are read first. When the audio of both is readable
                    // but neither shows a clear peak within +-15 s, the shift is somewhere else: the lengths of
                    // the two files are compared (known speed pair = PAL/film). Checked once, after window 2.
                    if (!earlyDone && windows.size == 2) {
                        earlyDone = true
                        val readable = windows.any { it.first.bands != null && it.second.bands != null }
                        if (readable && DubSyncAnalyzer.clearPeakWindows(windows) == 0) {
                            val dubLen = withTimeoutOrNull(SPEED_CHECK_WAIT_MS) { dubLengthJob?.await() }
                            val known = if (dubLen != null && videoDurationMs > 0L) {
                                DubSpeed.knownRatio(dubMs = dubLen, videoMs = videoDurationMs)
                            } else null
                            trace("no clear peak in the first two windows; lengths dub=$dubLen video=$videoDurationMs known=$known")
                            if (known != null) {
                                earlyRatio = known
                                break
                            }
                        }
                    }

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
                        last = withContext(Dispatchers.Default) {
                            DubSyncAnalyzer.analyze(
                                windows, trace, positions.toList(),
                                subtitleFallback = subtitleOnly, skipAudio = subtitleOnly
                            )
                        }
                        val ok = last as? DubSyncAnalyzer.Result.Ok
                        if (ok != null) {
                            best = ok
                            break
                        }
                    }

                    // The quick profile has about a minute: when that is used up, what is read is analysed now.
                    if (profile === DubSyncPlan.FAST && windows.size >= DubSyncAnalyzer.MIN_WINDOWS &&
                        SystemClock.elapsedRealtime() - runStartedAt > DubSyncPlan.FAST_BUDGET_MS
                    ) {
                        Log.i(DUB_SYNC_TAG, "time budget used up after ${i + 1} windows")
                        break
                    }
                }
                // All windows are read and the audio gave nothing: now (and only now) the subtitles are tried,
                // on the same windows (the cues were captured with them, nothing is downloaded again). The
                // subtitles stay the second plan in every profile.
                if (best == null && earlyRatio == null && !audioSkipped && windows.size >= DubSyncAnalyzer.MIN_WINDOWS) {
                    last = withContext(Dispatchers.Default) {
                        DubSyncAnalyzer.analyze(windows, trace, positions.toList(), subtitleFallback = true)
                    }
                    (last as? DubSyncAnalyzer.Result.Ok)?.let { best = it }
                }
                // The prefetched dub window that is not needed any more.
                coroutineContext[Job]?.children?.forEach { it.cancel() }

                SyncOutcome(
                    result = best ?: last,
                    windowsUsed = windows.size,
                    failures = failures.distinct(),
                    elapsedMs = SystemClock.elapsedRealtime() - runStartedAt,
                    earlyRatio = earlyRatio,
                    videoDurationMs = videoDurationMs
                )
            }
        }

        // Lengths of video and dub, read at most once.
        var lengthPair: Pair<Long?, Long?>? = null
        suspend fun lengths(): Pair<Long?, Long?> {
            lengthPair?.let { return it }
            val pair = coroutineScope {
                val videoLength = async {
                    videoDurationMs.takeIf { it > 0L } ?: DubAudioProbe.durationMs(
                        context,
                        mediaSourceFactory.createMediaSource(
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
                    )
                }
                val dubLength = async {
                    dubLengthJob?.await()
                        ?: mediaSourceFactory.createExternalAudioSource(context, audio)
                            ?.let { DubAudioProbe.durationMs(context, it) }
                }
                videoLength.await() to dubLength.await()
            }
            lengthPair = pair
            return pair
        }

        // ---- the measurement: 5 x 15 s ----
        val outcome = runPass(DubSyncPlan.FAST, earlyCheck = speedCheck)
        Log.i(DUB_SYNC_TAG, "done (${DubSyncPlan.FAST.label}): windows=${outcome.windowsUsed} elapsed=${outcome.elapsedMs}ms result=${outcome.result}")

        // The user may have switched stream or dub while we were measuring.
        if (currentStreamUrl != streamUrl || streamExternalAudios.none { it.url == audio.url }) return@launch

        val early = outcome.earlyRatio
        if (early != null) {
            stretchAndResync(audio, early, dubLengthJob?.await(), outcome.videoDurationMs)
            return@launch
        }

        // ---- nothing from the audio or the subtitles: the lengths ----
        if (outcome.result is DubSyncAnalyzer.Result.Unreliable) {
            // A dub at another speed (25 fps vs 23.976 fps) drifts by minutes: far beyond what the windows can
            // see. The two lengths tell, and only now, so a good result costs nothing extra. When they differ by
            // exactly a known speed change: play the dub slower (or faster) by that factor, pitch kept, and
            // measure what is left, which is a plain constant shift again. Not when it is stretched already.
            if (!autoStretched && !DubStretch.isOn(audio.stretchRatio)) {
                val (video, dub) = lengths()
                val known = if (video != null && dub != null) DubSpeed.knownRatio(dubMs = dub, videoMs = video) else null
                if (known != null) {
                    stretchAndResync(audio, known, dub, video)
                    return@launch
                }
            }
        }
        Log.i(DUB_SYNC_TAG, "done: windows=${outcome.windowsUsed} elapsed=${outcome.elapsedMs}ms result=${outcome.result}")

        DubSyncProgress.finished(progress)

        // A run that follows a stretch: the player was rebuilt a moment ago. Let it settle (and select
        // the dub again) so the delay lands on the right track.
        if (autoStretched) awaitPlayerReady(player)
        // What the stretch did, said once more together with the result so it is confirmed on screen.
        val stretchNote = if (autoStretched && DubStretch.isOn(audio.stretchRatio)) {
            "Hız farkı giderildi (dublaj %${DubStretch.percentText(audio.stretchRatio)} " +
                "${if (audio.stretchRatio < 1.0) "yavaşlatıldı" else "hızlandırıldı"}). "
        } else ""

        // The user picked another dub meanwhile: this result belongs to [audio] only, so it is stored
        // for it and not applied to the one that is playing.
        if (anotherDubSelected(audio) && outcome.result !is DubSyncAnalyzer.Result.Unreliable) {
            (outcome.result as? DubSyncAnalyzer.Result.Ok)?.let { DubSyncMemory.put(context, memoryKey, -it.lagMs) }
            val current = selectedDubAudio()
            if (current != null && DubAutoSettings.isAutoSyncEnabled(context) &&
                current.audioDelayMs == null && DubSyncMemory.get(context, syncMemoryKey(current)) == null
            ) {
                dubSyncJob = null
                startDubSync(current, silent = true)
            }
            return@launch
        }

        when (val r = outcome.result) {
            is DubSyncAnalyzer.Result.Ok -> {
                val ignoreBelow = if (r.precise) SYNC_IGNORE_BELOW_MS else SYNC_IGNORE_BELOW_MS_COARSE
                if (abs(r.lagMs) < ignoreBelow) {
                    DubSyncMemory.put(context, memoryKey, 0)
                    // An earlier (wrong) delay must not stay when the files turn out to be in step.
                    if (abs(audioDelayParts.streamMs) >= ignoreBelow) applyMeasuredDubDelay(0, audio.lang)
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
                    // (about 5 s over a film). What is left over is the slope: use it to refine the ratio once.
                    if (autoStretched && DubSpeed.isWrongHypothesis(r.slope)) {
                        Log.i(DUB_SYNC_TAG, "stretch ${audio.stretchRatio} left slope ${r.slope}: wrong guess, taken back")
                        applyDubStretch(audio, 1.0)
                        if (!silent) {
                            Toast.makeText(context, "Hız farkı varsayımı tutmadı, uzatma geri alındı. Elle ayarlayın.", Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                    if (!refined) {
                        val better = DubSpeed.refinedRatio(audio.stretchRatio, r.slope)
                        if (better != null) {
                            stretchAndResync(audio, better, null, outcome.videoDurationMs, refined = true)
                            return@launch
                        }
                    }
                    // The refined ratio was measured and it still drifts clearly: the guess behind the
                    // stretch was wrong. Do not leave it playing; take it back like the other failures.
                    if (autoStretched && refined && DubSpeed.refinementFailed(r.slope)) {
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
            is DubSyncAnalyzer.Result.Unreliable -> {
                val reason = if (outcome.windowsUsed == 0) {
                    "kaynak okunamadı: " + outcome.failures.ifEmpty { listOf("neden kaydedilmedi") }.joinToString("; ")
                } else r.reason
                Log.i(DUB_SYNC_TAG, "unreliable: $reason")
                if (autoStretched) {
                    // The stretch did not make the dub measurable: do not leave a guess playing.
                    applyDubStretch(audio, 1.0)
                    if (!silent) Toast.makeText(context, "Uzatma sonuç vermedi, geri alındı ($reason). Elle ayarlayın.", Toast.LENGTH_LONG).show()
                    return@launch
                }
                // An automatic run that found nothing is repeated once: by then the sources are settled
                // (a manual try a little later usually works). Not when a result exists meanwhile.
                if (silent && !autoRetried) {
                    Toast.makeText(
                        context,
                        "Sonuç çıkmadı ($reason), ${AUTO_SYNC_RETRY_DELAY_MS / 1000} sn sonra yeniden denenecek…",
                        Toast.LENGTH_LONG
                    ).show()
                    scope.launch {
                        delay(AUTO_SYNC_RETRY_DELAY_MS)
                        if (currentStreamUrl != streamUrl || streamExternalAudios.none { it.url == audio.url }) return@launch
                        if (DubSyncMemory.get(context, memoryKey) != null) return@launch
                        Log.i(DUB_SYNC_TAG, "automatic run found nothing ($reason): trying once more")
                        startDubSync(audio, silent = true, autoRetried = true)
                    }
                    return@launch
                }
                // Not remembered: a failed measurement says nothing about the shift.
                val (video, dub) = lengths()
                val speedNote = if (video != null && dub != null) DubSpeed.explain(dubMs = dub, videoMs = video) else null
                val suffix = speedNote?.let { " — $it" }.orEmpty()
                Toast.makeText(context, "Otomatik senkron güvenilir değil, elle ayarlayın ($reason)$suffix", Toast.LENGTH_LONG).show()
            }
        }
    }
    // Every way out of the run (result, early return, cancel) takes the label away.
    dubSyncJob?.invokeOnCompletion { DubSyncProgress.end(progress) }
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

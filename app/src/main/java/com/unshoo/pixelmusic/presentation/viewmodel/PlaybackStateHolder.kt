package com.unshoo.pixelmusic.presentation.viewmodel

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.media3.session.MediaController
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import com.unshoo.pixelmusic.data.service.player.DualPlayerEngine
import com.unshoo.pixelmusic.data.preferences.UserPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import com.unshoo.pixelmusic.data.model.Song
import com.google.android.gms.cast.MediaStatus
import com.unshoo.pixelmusic.di.AppScope
import timber.log.Timber
import com.unshoo.pixelmusic.utils.QueueUtils
import com.unshoo.pixelmusic.utils.MediaItemBuilder
import com.unshoo.pixelmusic.data.service.MusicNotificationProvider
import kotlin.math.abs

@Singleton
class PlaybackStateHolder @Inject constructor(
    private val dualPlayerEngine: DualPlayerEngine,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val castStateHolder: CastStateHolder,
    private val queueStateHolder: QueueStateHolder,
    @param:ApplicationContext private val appContext: Context,
    @AppScope private val appScope: CoroutineScope
) {
    companion object {
        private const val TAG = "PlaybackStateHolder"
        private const val DURATION_MISMATCH_TOLERANCE_MS = 1500L
        // Cap how long we trust a pending seek override against an out-of-date player position.
        // The override exists to mask the few ticks between seekTo() and the player actually
        // reporting the new position. If we never see drift converge within this window we
        // assume the seek will not land and fall back to the reported position rather than
        // pinning the UI on a stale value forever.
        private const val PAUSED_OVERRIDE_MAX_AGE_MS = 4_000L
        // 250 ms keeps the slider/time display visibly smooth. We tried 500 ms to lower
        // Compose recomposition pressure, but the smooth-progress sampler does not actually
        // interpolate between source samples — it polls — so a 500 ms source cadence made the
        // slider stutter in half-second jumps. Background tick is throttled to 1 s since the
        // screen is off and no slider is visible.
        private const val FOREGROUND_PROGRESS_TICK_MS = 250L
        private const val BACKGROUND_PROGRESS_TICK_MS = 1000L
        /**
         * Tick used while the screen is on but *nothing is observing* position - the user is
         * on Library / Search / Settings, or the app is backgrounded with the display still lit.
         */
        private const val UNOBSERVED_PROGRESS_TICK_MS = 1000L
        /**
         * Threshold above which we skip per-item moveMediaItem calls and use
         * a single setMediaItems call instead. moveMediaItem triggers an IPC
         * round-trip for each call, which freezes the UI on large queues.
         */
        private const val BULK_REPLACE_THRESHOLD = 80
        private const val SHUFFLE_TOGGLE_COOLDOWN_MS = 400L
    }

    private val scope: CoroutineScope = appScope
    
    // MediaController
    var mediaController: MediaController? = null
        private set

    // Player State
    private val _stablePlayerState = MutableStateFlow(StablePlayerState())
    val stablePlayerState: StateFlow<StablePlayerState> = _stablePlayerState.asStateFlow()
    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    // Internal State
    private var isSeeking = false
    private var localSeekUnlockJob: Job? = null
    private var remoteSeekUnlockJob: Job? = null
    private var activePositionOccurrenceMediaId: String? = null
    private var activePositionOccurrenceToken: Long = 0L
    private var nextPositionOccurrenceToken: Long = 1L
    private var pausedPositionOverrideMediaId: String? = null
    private var pausedPositionOverrideToken: Long? = null
    private var pausedPositionOverrideMs: Long? = null
    private var pausedPositionOverrideSetAtMs: Long = 0L
    private var coldStartSnapshotMediaId: String? = null
    private var coldStartSnapshotToken: Long? = null
    private var coldStartSnapshotPositionMs: Long? = null
    private var shuffleToggleJob: Job? = null
    private var lastShuffleToggleFinishedAtMs: Long = 0L
    private val powerManager: PowerManager by lazy(LazyThreadSafetyMode.NONE) {
        appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    }
    private fun clearColdStartSnapshot() {
        coldStartSnapshotMediaId = null
        coldStartSnapshotToken = null
        coldStartSnapshotPositionMs = null
    }

    /**
     * Binds a restored snapshot to the active playback occurrence when possible.
     *
     * If the first occurrence was already activated before the snapshot finished loading, we
     * attach the snapshot to that token so resume still works. If playback has already advanced
     * past the first occurrence, the snapshot is stale and must be discarded.
     */
    private fun rememberColdStartSnapshot(mediaId: String, positionMs: Long): Boolean {
        coldStartSnapshotMediaId = mediaId
        coldStartSnapshotToken = null
        coldStartSnapshotPositionMs = positionMs

        if (nextPositionOccurrenceToken == 1L) {
            return true
        }

        if (
            activePositionOccurrenceToken == 1L &&
            nextPositionOccurrenceToken == 2L &&
            activePositionOccurrenceMediaId == mediaId
        ) {
            coldStartSnapshotToken = activePositionOccurrenceToken
            return true
        }

        clearColdStartSnapshot()
        return false
    }

    fun initialize(coroutineScope: CoroutineScope) {
        coroutineScope.launch {
            val snapshot = runCatching {
                userPreferencesRepository.getPlaybackQueueSnapshotOnce()
            }.getOrNull() ?: return@launch

            val snapshotMediaId = snapshot.currentMediaId
                ?: snapshot.items.getOrNull(snapshot.currentIndex)?.mediaId
                ?: return@launch
            val snapshotPositionMs = snapshot.currentPositionMs.coerceAtLeast(0L)
            if (snapshotPositionMs <= 0L) return@launch
            if (!rememberColdStartSnapshot(snapshotMediaId, snapshotPositionMs)) {
                return@launch
            }

            val controller = mediaController
            if (controller != null) {
                val (isPlaying, currentMediaId) = withContext(Dispatchers.Main) {
                    try {
                        controller.isPlaying to controller.currentMediaItem?.mediaId
                    } catch (_: IllegalStateException) {
                        false to null
                    }
                }
                if (!isPlaying && currentMediaId == snapshotMediaId && _currentPosition.value == 0L) {
                    _currentPosition.value = snapshotPositionMs
                }
            }
        }
    }

    fun setMediaController(controller: MediaController?) {
        this.mediaController = controller
    }

    /** Clears only the controller owned by the caller, never a newer controller binding. */
    fun clearMediaController(controller: MediaController) {
        if (mediaController === controller) {
            mediaController = null
        }
    }
    
    // Manual skip guard. MediaController shows the next song immediately (masking), but a
    // stale update from the service can briefly report the song we just left, so the player
    // flicked new -> old -> new on every skip. For a short window, never switch BACK to it.
    @Volatile private var skippedFromSongId: String? = null
    @Volatile private var skipGuardUntilMs: Long = 0L

    private fun markManualSkip() {
        skippedFromSongId = _stablePlayerState.value.currentSong?.id
        skipGuardUntilMs = SystemClock.uptimeMillis() + 2_000L
    }

    fun updateStablePlayerState(update: (StablePlayerState) -> StablePlayerState) {
        _stablePlayerState.update { current ->
            val proposed = update(current)
            val guardId = skippedFromSongId
            val updated = if (
                guardId != null &&
                SystemClock.uptimeMillis() < skipGuardUntilMs &&
                current.currentSong != null &&
                current.currentSong.id != guardId &&
                proposed.currentSong?.id == guardId
            ) {
                proposed.copy(
                    currentSong = current.currentSong,
                    currentMediaItemIndex = current.currentMediaItemIndex,
                    totalDuration = current.totalDuration
                )
            } else proposed
            // Auto-populate index from MediaController if not explicitly set by the update
            if (updated.currentMediaItemIndex == -1) {
                val controller = mediaController
                if (controller != null) {
                    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                        try {
                            updated.copy(currentMediaItemIndex = controller.currentMediaItemIndex)
                        } catch (_: IllegalStateException) {
                            updated
                        }
                    } else {
                        // We are on a background thread. Asynchronously fetch on Main thread and update state flow.
                        scope.launch(Dispatchers.Main) {
                            val mainController = mediaController
                            if (mainController != null) {
                                try {
                                    val index = mainController.currentMediaItemIndex
                                    _stablePlayerState.update { state ->
                                        if (state.currentMediaItemIndex == -1) {
                                            state.copy(currentMediaItemIndex = index)
                                        } else {
                                            state
                                        }
                                    }
                                } catch (_: IllegalStateException) {
                                    // Controller released or in invalid state
                                }
                            }
                        }
                        updated
                    }
                } else {
                    updated
                }
            } else {
                updated
            }
        }
    }

    fun setCurrentPosition(positionMs: Long) {
        _currentPosition.value = positionMs.coerceAtLeast(0L)
    }

    fun syncCurrentPositionFromPlayer(mediaId: String?, reportedPositionMs: Long) {
        val displayedId = _stablePlayerState.value.currentSong?.id?.removePrefix("song:")
        if (displayedId != null && mediaId?.removePrefix("song:") != displayedId) return
        val guardId = skippedFromSongId
        if (guardId != null && SystemClock.uptimeMillis() < skipGuardUntilMs &&
            mediaId != null && (mediaId == guardId || mediaId.removePrefix("song:") == guardId) &&
            _stablePlayerState.value.currentSong?.id != guardId
        ) return // stale position of the song we just skipped away from
        _currentPosition.value = resolveUiPosition(mediaId, reportedPositionMs)
    }

    fun ensureCurrentPlaybackOccurrence(mediaId: String?) {
        activatePlaybackOccurrence(mediaId, forceNewOccurrence = false)
    }

    fun onPlaybackOccurrenceTransition(mediaId: String?) {
        activatePlaybackOccurrence(mediaId, forceNewOccurrence = true)
    }

    fun rememberPausedPositionOverride(mediaId: String?, positionMs: Long) {
        val safeMediaId = mediaId?.takeIf { it.isNotBlank() } ?: return
        val activeToken = activatePlaybackOccurrence(safeMediaId, forceNewOccurrence = false) ?: return
        val safePosition = positionMs.coerceAtLeast(0L)
        pausedPositionOverrideMediaId = safeMediaId
        pausedPositionOverrideToken = activeToken
        pausedPositionOverrideMs = safePosition
        pausedPositionOverrideSetAtMs = SystemClock.elapsedRealtime()
        _currentPosition.value = safePosition
    }

    fun clearCurrentPositionHints(mediaId: String? = null) {
        if (mediaId == null || pausedPositionOverrideMediaId == mediaId) {
            pausedPositionOverrideMediaId = null
            pausedPositionOverrideToken = null
            pausedPositionOverrideMs = null
            pausedPositionOverrideSetAtMs = 0L
        }
        if (mediaId == null || coldStartSnapshotMediaId == mediaId) {
            clearColdStartSnapshot()
        }
    }

    private fun resolveUiPosition(mediaId: String?, reportedPositionMs: Long): Long {
        val safeReportedPosition = reportedPositionMs.coerceAtLeast(0L)
        val safeMediaId = mediaId?.takeIf { it.isNotBlank() }
        if (safeMediaId == null) {
            return safeReportedPosition
        }

        val activeToken = activatePlaybackOccurrence(safeMediaId, forceNewOccurrence = false)
            ?: return safeReportedPosition

        val pausedOverride = pausedPositionOverrideMs
            ?.takeIf {
                pausedPositionOverrideMediaId == safeMediaId &&
                    pausedPositionOverrideToken == activeToken
            }
        val coldStartSeed = coldStartSnapshotPositionMs
            ?.takeIf {
                coldStartSnapshotMediaId == safeMediaId &&
                    coldStartSnapshotToken == activeToken
            }
        val preferredPosition = pausedOverride ?: coldStartSeed

        if (preferredPosition == null) {
            return safeReportedPosition
        }

        if (safeReportedPosition <= 0L) {
            return preferredPosition
        }

        val drift = abs(safeReportedPosition - preferredPosition)
        val pausedOverrideOwnsThisToken =
            pausedPositionOverrideMediaId == safeMediaId &&
                pausedPositionOverrideToken == activeToken
        val pausedOverrideActive = pausedOverride != null
        // Stale override fallback: if the player never converges on a freshly-issued seek
        // we don't want to pin the UI on the requested position forever. After this window
        // we trust the reported position again.
        val overrideIsStale = pausedOverrideActive &&
            pausedPositionOverrideSetAtMs > 0L &&
            SystemClock.elapsedRealtime() - pausedPositionOverrideSetAtMs > PAUSED_OVERRIDE_MAX_AGE_MS
        // The `reported >= preferred` shortcut is only safe for the cold-start seed (where
        // preferred represents "where playback should start" and the player passing it means
        // the seed has served its purpose). Applying the same shortcut to an active paused
        // override broke backward seeks — the player still reports the pre-seek (larger)
        // position for a tick or two after seekTo(), wiping the override before the seek
        // had landed and snapping the UI back to the old position.
        val coldStartPassed = !pausedOverrideActive && safeReportedPosition >= preferredPosition
        if (drift <= DURATION_MISMATCH_TOLERANCE_MS || overrideIsStale || coldStartPassed) {
            if (pausedOverrideOwnsThisToken) {
                pausedPositionOverrideMediaId = null
                pausedPositionOverrideToken = null
                pausedPositionOverrideMs = null
                pausedPositionOverrideSetAtMs = 0L
            }
            if (coldStartSnapshotMediaId == safeMediaId && coldStartSnapshotToken == activeToken) {
                clearColdStartSnapshot()
            }
            return safeReportedPosition
        }

        return preferredPosition
    }

    private fun activatePlaybackOccurrence(
        mediaId: String?,
        forceNewOccurrence: Boolean
    ): Long? {
        val safeMediaId = mediaId?.takeIf { it.isNotBlank() } ?: run {
            activePositionOccurrenceMediaId = null
            activePositionOccurrenceToken = 0L
            if (forceNewOccurrence) {
                pausedPositionOverrideMediaId = null
                pausedPositionOverrideToken = null
                pausedPositionOverrideMs = null
                pausedPositionOverrideSetAtMs = 0L
            }
            return null
        }

        val shouldAdvance =
            forceNewOccurrence ||
                activePositionOccurrenceToken == 0L ||
                activePositionOccurrenceMediaId != safeMediaId

        if (!shouldAdvance) {
            return activePositionOccurrenceToken
        }

        activePositionOccurrenceMediaId = safeMediaId
        activePositionOccurrenceToken = nextPositionOccurrenceToken++

        pausedPositionOverrideMediaId = null
        pausedPositionOverrideToken = null
        pausedPositionOverrideMs = null
        pausedPositionOverrideSetAtMs = 0L

        if (coldStartSnapshotToken != null) {
            clearColdStartSnapshot()
        } else if (coldStartSnapshotMediaId == safeMediaId && coldStartSnapshotPositionMs != null) {
            coldStartSnapshotToken = activePositionOccurrenceToken
        } else if (coldStartSnapshotMediaId != null) {
            clearColdStartSnapshot()
        }

        return activePositionOccurrenceToken
    }
    
    /* -------------------------------------------------------------------------- */
    /*                               Playback Controls                            */
    /* -------------------------------------------------------------------------- */

    fun playPause() {
        val castSession = castStateHolder.castSession.value
        val remoteMediaClient = castSession?.remoteMediaClient

        if (castSession != null && remoteMediaClient != null) {
            if (remoteMediaClient.isPlaying) {
                castStateHolder.castPlayer?.pause()
                _stablePlayerState.update {
                    it.copy(
                        isPlaying = false,
                        playWhenReady = false
                    )
                }
            } else {
                if (remoteMediaClient.mediaQueue.itemCount > 0) {
                    castStateHolder.castPlayer?.play()
                    _stablePlayerState.update {
                        it.copy(
                            isPlaying = true,
                            playWhenReady = true
                        )
                    }
                } else {
                    Timber.w("Remote queue empty, cannot resume.")
                }
            }
        } else {
            val controller = mediaController ?: return
            if (controller.isPlaying) {
                controller.pause()
            } else {
                scope.launch {
                    try {
                        dualPlayerEngine.ensureFreshStreamForResume()
                        withContext(Dispatchers.Main.immediate) {
                            val activeCtrl = mediaController ?: controller
                            val player = dualPlayerEngine.masterPlayer
                            when (player.playbackState) {
                                androidx.media3.exoplayer.ExoPlayer.STATE_IDLE,
                                androidx.media3.exoplayer.ExoPlayer.STATE_ENDED -> {
                                    // Player lost its session; re-prepare before playing.
                                    activeCtrl.prepare()
                                }
                                androidx.media3.exoplayer.ExoPlayer.STATE_BUFFERING -> {
                                    // BUGFIX: Any source can stall in BUFFERING with
                                    // playWhenReady=false when the underlying connection
                                    // dies (DRM handshake timeout, expired CDN segments,
                                    // dropped HTTP keep-alive, etc.). The first play tap
                                    // just sets playWhenReady=true which does nothing if
                                    // the source is dead. Force stop()+prepare() to reset
                                    // the pipeline and restart from the (now-fresh) media item.
                                    // Only when the pipeline is genuinely dead (nothing buffered
                                    // ahead). ExoPlayer keeps loading while paused, so a healthy
                                    // paused-while-buffering player has data ahead; stopping it threw
                                    // that buffer away and caused a full reload on every resume.
                                    val bufferedAheadMs = player.bufferedPosition - player.currentPosition
                                    if (!player.playWhenReady && bufferedAheadMs < 500L) {
                                        player.stop()
                                        activeCtrl.prepare()
                                    }
                                }
                                else -> { /* STATE_READY — just play */ }
                            }
                            activeCtrl.play()
                        }
                    } catch (e: Exception) {
                        timber.log.Timber.w(e, "ensureFreshStreamForResume failed; playing anyway")
                        withContext(Dispatchers.Main.immediate) {
                            val activeCtrl = mediaController ?: controller
                            activeCtrl.play()
                        }
                    }
                }
            }
        }
    }

    fun onSeekStarted() {
        isSeeking = true
    }

    fun onSeekFinished(position: Long) {
        seekTo(position)
    }

    fun setIsSeeking(seeking: Boolean) {
        isSeeking = seeking
        if (!seeking) {
            localSeekUnlockJob?.cancel()
        }
    }

    fun seekTo(position: Long) {
        val targetPosition = position.coerceAtLeast(0L)
        _currentPosition.value = targetPosition
        isSeeking = true
        localSeekUnlockJob?.cancel()
        localSeekUnlockJob = scope.launch(Dispatchers.Main) {
            // Retain seeking lock briefly so UI progress ticks do not snap back
            delay(1000)
            isSeeking = false
        }

        val castSession = castStateHolder.castSession.value
        if (castSession != null && castSession.remoteMediaClient != null) {
            castStateHolder.setRemotelySeeking(true)
            castStateHolder.setRemotePosition(targetPosition)
            setCurrentPosition(targetPosition)
            castStateHolder.castPlayer?.seek(targetPosition)

            remoteSeekUnlockJob?.cancel()
            remoteSeekUnlockJob = scope.launch {
                // Fail-safe: never keep remote seeking lock indefinitely.
                delay(1800)
                castStateHolder.setRemotelySeeking(false)
                castSession.remoteMediaClient?.requestStatus()
            }
        } else {
            remoteSeekUnlockJob?.cancel()
            castStateHolder.setRemotelySeeking(false)
            val currentMediaId = try {
                mediaController?.currentMediaItem?.mediaId
            } catch (_: IllegalStateException) {
                null
            }
            rememberPausedPositionOverride(currentMediaId, targetPosition)
            // Mark the seek before dispatching so the engine's HAL-reset heuristic does
            // not misinterpret the resulting STATE_BUFFERING as an audio HAL underflow and
            // rebuild the players (which would race with the in-flight seek command).
            dualPlayerEngine.notifyExternalSeekInitiated()
            try {
                mediaController?.seekTo(targetPosition)
            } catch (e: IllegalStateException) {
                Timber.w(e, "seekTo failed on released/invalid mediaController")
            }
        }
    }

    fun previousSong() {
        val castSession = castStateHolder.castSession.value
        if (castSession != null && castSession.remoteMediaClient != null) {
            castStateHolder.castPlayer?.previous()
            return
        }
        val controller = mediaController ?: return
        // A deliberate move back may revisit the track protected by the forward-skip guard.
        skippedFromSongId = null
        controller.sendCustomCommand(
            androidx.media3.session.SessionCommand(
                MusicNotificationProvider.CUSTOM_COMMAND_SKIP_PREVIOUS, android.os.Bundle.EMPTY
            ),
            android.os.Bundle.EMPTY
        )
    }

    fun nextSong() {
        val castSession = castStateHolder.castSession.value
        if (castSession != null && castSession.remoteMediaClient != null) {
            castStateHolder.castPlayer?.next()
        } else {
            markManualSkip()
            val controller = mediaController ?: return
            if (controller.hasNextMediaItem()) {
                controller.seekToNextMediaItem()
            } else {
                val nextIndex = controller.currentMediaItemIndex + 1
                if (nextIndex < controller.mediaItemCount) {
                    controller.seekTo(nextIndex, 0L)
                } else if (controller.repeatMode == Player.REPEAT_MODE_ALL && controller.mediaItemCount > 0) {
                    controller.seekTo(0, 0L)
                } else {
                    controller.sendCustomCommand(
                        androidx.media3.session.SessionCommand(MusicNotificationProvider.CUSTOM_COMMAND_SKIP_NEXT, android.os.Bundle.EMPTY),
                        android.os.Bundle.EMPTY
                    )
                }
            }
        }
    }

    fun cycleRepeatMode() {
        val castSession = castStateHolder.castSession.value
        val remoteMediaClient = castSession?.remoteMediaClient

        if (castSession != null && remoteMediaClient != null) {
            val currentRepeatMode = remoteMediaClient.mediaStatus?.getQueueRepeatMode() ?: MediaStatus.REPEAT_MODE_REPEAT_OFF
            val newMode = when (currentRepeatMode) {
                MediaStatus.REPEAT_MODE_REPEAT_OFF -> MediaStatus.REPEAT_MODE_REPEAT_ALL
                MediaStatus.REPEAT_MODE_REPEAT_ALL -> MediaStatus.REPEAT_MODE_REPEAT_SINGLE
                MediaStatus.REPEAT_MODE_REPEAT_SINGLE -> MediaStatus.REPEAT_MODE_REPEAT_OFF
                MediaStatus.REPEAT_MODE_REPEAT_ALL_AND_SHUFFLE -> MediaStatus.REPEAT_MODE_REPEAT_OFF
                else -> MediaStatus.REPEAT_MODE_REPEAT_OFF
            }
            castStateHolder.castPlayer?.setRepeatMode(newMode)
            
            // Map remote mode back to local constant for persistence/UI
            val mappedLocalMode = when (newMode) {
                MediaStatus.REPEAT_MODE_REPEAT_SINGLE -> Player.REPEAT_MODE_ONE
                MediaStatus.REPEAT_MODE_REPEAT_ALL, MediaStatus.REPEAT_MODE_REPEAT_ALL_AND_SHUFFLE -> Player.REPEAT_MODE_ALL
                else -> Player.REPEAT_MODE_OFF
            }
            scope?.launch { userPreferencesRepository.setRepeatMode(mappedLocalMode) }
            _stablePlayerState.update { it.copy(repeatMode = mappedLocalMode) }
        } else {
            val currentMode = _stablePlayerState.value.repeatMode
            val newMode = when (currentMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
                Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_OFF
                else -> Player.REPEAT_MODE_OFF
            }
            mediaController?.repeatMode = newMode
            scope?.launch { userPreferencesRepository.setRepeatMode(newMode) }
            _stablePlayerState.update { it.copy(repeatMode = newMode) }
        }
    }

    fun setRepeatMode(mode: Int) {
        val castSession = castStateHolder.castSession.value
        val remoteMediaClient = castSession?.remoteMediaClient

        if (castSession != null && remoteMediaClient != null) {
            val remoteMode = when (mode) {
                Player.REPEAT_MODE_ONE -> MediaStatus.REPEAT_MODE_REPEAT_SINGLE
                Player.REPEAT_MODE_ALL -> MediaStatus.REPEAT_MODE_REPEAT_ALL
                else -> MediaStatus.REPEAT_MODE_REPEAT_OFF
            }
            castStateHolder.castPlayer?.setRepeatMode(remoteMode)
        } else {
             mediaController?.repeatMode = mode
        }
        
        scope?.launch { userPreferencesRepository.setRepeatMode(mode) }
        _stablePlayerState.update { it.copy(repeatMode = mode) }
    }

    /* -------------------------------------------------------------------------- */
    /*                               Progress Updates                             */
    /* -------------------------------------------------------------------------- */
    
    private var progressJob: Job? = null
    private var progressSubscriptionWatcherJob: Job? = null
    private val progressPoke = Channel<Unit>(Channel.CONFLATED)

    /**
     * Reconciles duration reported by the player with the current song metadata duration.
     *
     * Why:
     * - During some transitions (notably crossfade player swaps), the reported duration can lag
     *   behind the currently visible track for a short period.
     * - Relying only on one source can make progress run too slow/fast.
     */
    private fun resolveEffectiveDuration(
        reportedDurationMs: Long,
        songDurationHintMs: Long,
        currentPositionMs: Long
    ): Long {
        val reported = when {
            reportedDurationMs == C.TIME_UNSET -> 0L
            reportedDurationMs < 0L -> 0L
            else -> reportedDurationMs
        }
        val hint = songDurationHintMs.coerceAtLeast(0L)
        val position = currentPositionMs.coerceAtLeast(0L)

        if (reported <= 0L) return hint
        if (hint <= 0L) return reported

        val diff = abs(reported - hint)
        if (diff <= DURATION_MISMATCH_TOLERANCE_MS) return reported

        // If playback already passed the metadata hint, trust the reported duration to avoid clipping.
        if (position > hint + DURATION_MISMATCH_TOLERANCE_MS && reported >= position) {
            return reported
        }

        // Otherwise prefer the shorter duration to avoid stale longer values after swaps.
        val resolved = minOf(reported, hint)
        if (diff > 10_000L) {
            Timber.tag(TAG).w(
                "Duration mismatch resolved (reported=%dms, hint=%dms, pos=%dms, resolved=%dms)",
                reported, hint, position, resolved
            )
        }
        return resolved
    }

    fun resolveDurationForPlaybackState(
        reportedDurationMs: Long,
        songDurationHintMs: Long,
        currentPositionMs: Long
    ): Long = resolveEffectiveDuration(
        reportedDurationMs = reportedDurationMs,
        songDurationHintMs = songDurationHintMs,
        currentPositionMs = currentPositionMs
    )

    fun startProgressUpdates() {
        stopProgressUpdates()
        progressSubscriptionWatcherJob = scope?.launch(Dispatchers.Main.immediate) {
            _currentPosition.subscriptionCount
                .map { it > 0 }
                .distinctUntilChanged()
                .filter { it }   // only the 0 -> >0 edge; losing a subscriber needs no refresh
                .collect { progressPoke.trySend(Unit) }
        }
        progressJob = scope?.launch(Dispatchers.Main) {
            while (true) {
                val tickMs = currentProgressTickMs()
                try {
                    val castSession = castStateHolder.castSession.value
                    val isRemote = castSession?.remoteMediaClient != null
                    
                    if (isRemote) {
                        val remoteClient = castSession?.remoteMediaClient
                        if (remoteClient != null) {
                            val isRemotePlaying = remoteClient.isPlaying
                            val currentPosition = remoteClient.approximateStreamPosition.coerceAtLeast(0L)
                            val songDurationHint = _stablePlayerState.value.currentSong?.duration ?: 0L
                            val duration = resolveEffectiveDuration(
                                reportedDurationMs = remoteClient.streamDuration,
                                songDurationHintMs = songDurationHint,
                                currentPositionMs = currentPosition
                            )
                            val isRemotelySeeking = castStateHolder.isRemotelySeeking.value
                            if (!isRemotelySeeking) {
                                castStateHolder.setRemotePosition(currentPosition)
                            }

                            val nextPosition = if (isRemotelySeeking) _currentPosition.value else currentPosition
                            if (_currentPosition.value != nextPosition) {
                                _currentPosition.value = nextPosition
                            }

                            _stablePlayerState.update { state ->
                                if (
                                    state.totalDuration == duration &&
                                    state.isPlaying == isRemotePlaying &&
                                    state.playWhenReady == isRemotePlaying
                                ) {
                                    state
                                } else {
                                    state.copy(
                                        totalDuration = duration,
                                        isPlaying = isRemotePlaying,
                                        playWhenReady = isRemotePlaying
                                    )
                                }
                            }
                        }
                    } else {
                         val controller = mediaController
                         // Media3: Check isPlaying or playbackState == READY/BUFFERING
                         if (controller != null && controller.isPlaying && !isSeeking) {
                             val visibleSong = _stablePlayerState.value.currentSong
                             val currentMediaId = controller.currentMediaItem?.mediaId
                             val hasMediaMismatch = visibleSong?.id != null &&
                                 currentMediaId != null &&
                                 visibleSong.id.removePrefix("song:") != currentMediaId.removePrefix("song:")

                             if (hasMediaMismatch) {
                                Timber.tag(TAG).v(
                                    "Skipping local progress tick due media mismatch (visible=%s, player=%s)",
                                    visibleSong?.id, currentMediaId
                                )
                                delay(tickMs)
                                continue
                            }

                              val currentPosition = controller.currentPosition.coerceAtLeast(0L)
                              val songDurationHint = visibleSong?.duration ?: 0L
                              val duration = resolveEffectiveDuration(
                                  reportedDurationMs = controller.duration,
                                  songDurationHintMs = songDurationHint,
                                  currentPositionMs = currentPosition
                              )

                              val resolvedPosition = resolveUiPosition(currentMediaId, currentPosition)
                              if (_currentPosition.value != resolvedPosition) {
                                  _currentPosition.value = resolvedPosition
                              }

                              _stablePlayerState.update { state ->
                                  if (state.totalDuration == duration) {
                                      state
                                  } else {
                                      state.copy(totalDuration = duration)
                                  }
                             }
                          }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error in progress update loop")
                }
                // Interruptible wait: returns immediately when a UI surface starts observing position
                withTimeoutOrNull(tickMs) { progressPoke.receive() }
            }
        }
    }

    private fun currentProgressTickMs(): Long {
        if (!powerManager.isInteractive) return BACKGROUND_PROGRESS_TICK_MS
        // If nothing is rendering the playback slider/position, poll at 1s to stop 4 Binder IPCs/sec
        if (_currentPosition.subscriptionCount.value == 0) return UNOBSERVED_PROGRESS_TICK_MS
        return FOREGROUND_PROGRESS_TICK_MS
    }

    fun stopProgressUpdates() {
        progressJob?.cancel()
        progressJob = null
        progressSubscriptionWatcherJob?.cancel()
        progressSubscriptionWatcherJob = null
    }

    /* -------------------------------------------------------------------------- */
    /*                               Shuffle & Repeat                             */
    /* -------------------------------------------------------------------------- */

    private data class PreparedQueueReplacement(
        val mediaItems: List<MediaItem>,
        val targetIndex: Int
    )

    private data class PreparedQueueSegments(
        val beforeCurrent: List<MediaItem>,
        val afterCurrent: List<MediaItem>
    )

    private fun reorderQueueInPlace(
        player: Player,
        desiredQueue: List<Song>,
        desiredTags: List<String?>? = null,
    ): Boolean {
        if (desiredQueue.isEmpty()) return false

        val currentCount = player.mediaItemCount
        if (currentCount != desiredQueue.size) {
            Timber.tag(TAG).w(
                "Cannot reorder queue in place: size mismatch (player=%d, desired=%d)",
                currentCount,
                desiredQueue.size
            )
            return false
        }

        val currentIds = MutableList(currentCount) { index ->
            player.getMediaItemAt(index).mediaId
        }
        val desiredIds = desiredQueue.map { it.id }
        val tagsToMatch = desiredTags?.takeIf { it.size == desiredIds.size }
        val currentTags = tagsToMatch?.let {
            MutableList(currentCount) { index ->
                MediaItemBuilder.playlistIdOf(player.getMediaItemAt(index))
            }
        }

        val currentCounts = currentIds.groupingBy { it }.eachCount()
        val desiredCounts = desiredIds.groupingBy { it }.eachCount()
        if (currentCounts != desiredCounts) {
            Timber.tag(TAG).w("Cannot reorder queue in place: mediaId mismatch")
            return false
        }

        for (targetIndex in desiredIds.indices) {
            val desiredId = desiredIds[targetIndex]
            val desiredTag = tagsToMatch?.get(targetIndex)
            val holdsDesiredEntry = { index: Int ->
                currentIds[index] == desiredId &&
                    (currentTags == null || currentTags[index] == desiredTag)
            }
            if (holdsDesiredEntry(targetIndex)) continue

            var fromIndex = (targetIndex + 1 until currentIds.size).firstOrNull(holdsDesiredEntry)
            if (fromIndex == null) {
                if (currentIds[targetIndex] == desiredId) continue
                fromIndex = (targetIndex + 1 until currentIds.size)
                    .firstOrNull { currentIds[it] == desiredId }
            }

            if (fromIndex == null) {
                Timber.tag(TAG).w(
                    "Cannot reorder queue in place: target mediaId '%s' not found",
                    desiredId
                )
                return false
            }

            player.moveMediaItem(fromIndex, targetIndex)
            val movedId = currentIds.removeAt(fromIndex)
            currentIds.add(targetIndex, movedId)
            currentTags?.let { tags -> tags.add(targetIndex, tags.removeAt(fromIndex)) }
        }

        return true
    }

    private fun playlistTagsOf(player: Player): List<Pair<String, String?>> =
        List(player.mediaItemCount) { index ->
            val item = player.getMediaItemAt(index)
            item.mediaId to MediaItemBuilder.playlistIdOf(item)
        }

    private fun playlistIdsLinedUpWith(
        queue: List<Song>,
        playlistTags: List<Pair<String, String?>>,
    ): List<String?>? {
        if (playlistTags.size != queue.size) return null
        if (queue.indices.any { index -> playlistTags[index].first != queue[index].id }) return null
        return playlistTags.map { (_, playlistId) -> playlistId }
    }

    private fun playlistTagSource(
        newQueue: List<Song>,
        newQueueTags: List<String?>?,
        playlistTags: List<Pair<String, String?>>,
        keptItem: MediaItem?,
    ): (Int) -> String? {
        if (newQueueTags != null && newQueueTags.size == newQueue.size) return newQueueTags::get
        val tagPool = PlaylistTagPool(playlistTags)
        keptItem?.let { tagPool.consume(it.mediaId, MediaItemBuilder.playlistIdOf(it)) }
        return { index -> tagPool.take(newQueue[index].id) }
    }

    private suspend fun buildQueueReplacement(
        newQueue: List<Song>,
        targetIndex: Int,
        currentMediaItem: MediaItem?,
        playlistTags: List<Pair<String, String?>>,
        newQueueTags: List<String?>? = null,
    ): PreparedQueueReplacement = withContext(Dispatchers.Default) {
        val safeTargetIndex = targetIndex.coerceIn(0, (newQueue.size - 1).coerceAtLeast(0))
        val keptCurrentItem = currentMediaItem
            ?.takeIf { it.mediaId == newQueue.getOrNull(safeTargetIndex)?.id }
        val tagFor = playlistTagSource(newQueue, newQueueTags, playlistTags, keptCurrentItem)
        val mediaItems = List(newQueue.size) { index ->
            keptCurrentItem?.takeIf { index == safeTargetIndex }
                ?: rebuildQueueItem(newQueue[index], tagFor(index))
        }

        PreparedQueueReplacement(
            mediaItems = mediaItems,
            targetIndex = safeTargetIndex
        )
    }

    private fun rebuildQueueItem(song: Song, playlistId: String?): MediaItem =
        MediaItemBuilder.withPlaylistId(MediaItemBuilder.build(song), playlistId)

    private suspend fun buildQueueSegments(
        newQueue: List<Song>,
        currentIndex: Int,
        currentMediaItem: MediaItem?,
        playlistTags: List<Pair<String, String?>>,
        newQueueTags: List<String?>? = null,
    ): PreparedQueueSegments? = withContext(Dispatchers.Default) {
        val safeCurrentIndex = currentIndex.coerceIn(0, (newQueue.size - 1).coerceAtLeast(0))
        val currentQueueSong = newQueue.getOrNull(safeCurrentIndex) ?: return@withContext null
        if (currentMediaItem == null || currentMediaItem.mediaId != currentQueueSong.id) {
            return@withContext null
        }

        val tagFor = playlistTagSource(newQueue, newQueueTags, playlistTags, currentMediaItem)
        val beforeCurrent = List(safeCurrentIndex) { index ->
            rebuildQueueItem(newQueue[index], tagFor(index))
        }
        val afterStartIndex = safeCurrentIndex + 1
        val afterCurrent = List((newQueue.size - afterStartIndex).coerceAtLeast(0)) { offset ->
            val index = afterStartIndex + offset
            rebuildQueueItem(newQueue[index], tagFor(index))
        }

        PreparedQueueSegments(
            beforeCurrent = beforeCurrent,
            afterCurrent = afterCurrent
        )
    }

    private fun replacePlayerQueuePreservingCurrent(
        player: Player,
        currentIndex: Int,
        preparedSegments: PreparedQueueSegments
    ): Boolean {
        val mediaItemCount = player.mediaItemCount
        if (currentIndex !in 0 until mediaItemCount) {
            return false
        }

        val afterStartIndex = currentIndex + 1
        if (preparedSegments.beforeCurrent.size != currentIndex) {
            return false
        }
        if (preparedSegments.afterCurrent.size != (mediaItemCount - afterStartIndex)) {
            return false
        }

        if (currentIndex > 0) {
            player.replaceMediaItems(0, currentIndex, preparedSegments.beforeCurrent)
        }
        player.replaceMediaItems(afterStartIndex, mediaItemCount, preparedSegments.afterCurrent)
        return player.currentMediaItemIndex == currentIndex
    }

    private fun replacePlayerQueue(
        player: Player,
        preparedQueue: PreparedQueueReplacement,
        currentPosition: Long
    ) {
        val shouldResumePlayback = player.playWhenReady || player.isPlaying

        player.setMediaItems(
            preparedQueue.mediaItems,
            preparedQueue.targetIndex,
            currentPosition
        )

        if (shouldResumePlayback) {
            player.playWhenReady = true
            if (!player.isPlaying) {
                player.play()
            }
        }
    }

    private fun originalIndexOf(
        originalQueue: List<Song>,
        originalTags: List<String?>?,
        currentSongId: String?,
        currentMediaItem: MediaItem?,
    ): Int? {
        if (
            originalTags != null &&
            currentMediaItem != null &&
            currentMediaItem.mediaId == currentSongId
        ) {
            val currentTag = MediaItemBuilder.playlistIdOf(currentMediaItem)
            originalQueue.indices
                .firstOrNull { index ->
                    originalQueue[index].id == currentSongId && originalTags[index] == currentTag
                }
                ?.let { return it }
        }
        return originalQueue.indexOfFirst { it.id == currentSongId }.takeIf { it >= 0 }
    }

    fun toggleShuffle(
        currentSongs: List<Song>,
        currentSong: Song?,
        currentQueueSourceName: String = "None",
        updateQueueCallback: (List<Song>) -> Unit
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        if (shuffleToggleJob?.isActive == true) return
        if ((nowMs - lastShuffleToggleFinishedAtMs) < SHUFFLE_TOGGLE_COOLDOWN_MS) return

        val coroutineScope = scope ?: return
        val castSession = castStateHolder.castSession.value
        if (castSession != null && castSession.remoteMediaClient != null) {
            shuffleToggleJob = coroutineScope.launch {
                val currentShuffle = _stablePlayerState.value.isShuffleEnabled
                val targetShuffle = !currentShuffle
                _stablePlayerState.update { it.copy(isShuffleEnabled = targetShuffle, isShuffleTransitionInProgress = true) }
                try {
                    val remoteMediaClient = castSession.remoteMediaClient
                    val newRepeatMode = if (remoteMediaClient?.mediaStatus?.getQueueRepeatMode() == MediaStatus.REPEAT_MODE_REPEAT_ALL_AND_SHUFFLE) {
                        MediaStatus.REPEAT_MODE_REPEAT_ALL
                    } else {
                        MediaStatus.REPEAT_MODE_REPEAT_ALL_AND_SHUFFLE
                    }
                    castStateHolder.castPlayer?.setRepeatMode(newRepeatMode)
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error toggling cast shuffle")
                    _stablePlayerState.update { it.copy(isShuffleEnabled = currentShuffle) }
                } finally {
                    lastShuffleToggleFinishedAtMs = SystemClock.elapsedRealtime()
                    _stablePlayerState.update { it.copy(isShuffleTransitionInProgress = false) }
                    shuffleToggleJob = null
                }
            }
        } else {
            shuffleToggleJob = coroutineScope.launch {
                _stablePlayerState.update { it.copy(isShuffleTransitionInProgress = true) }
                try {
                    val player: Player = mediaController ?: dualPlayerEngine.masterPlayer
                    if (currentSongs.isEmpty()) return@launch

                    val isCurrentlyShuffled = _stablePlayerState.value.isShuffleEnabled

                    if (!isCurrentlyShuffled) {
                        shuffleQueue(player, currentSongs, currentSong, updateQueueCallback)
                    } else {
                        scope?.launch {
                            if (userPreferencesRepository.persistentShuffleEnabledFlow.first()) {
                                userPreferencesRepository.setShuffleOn(false)
                            }
                        }

                        if (!queueStateHolder.hasOriginalQueue()) {
                            _stablePlayerState.update { it.copy(isShuffleEnabled = false) }
                            return@launch
                        }

                        val originalQueue = queueStateHolder.originalQueueOrder
                        val originalTags = queueStateHolder.originalQueuePlaylistIds
                            ?.takeIf { it.size == originalQueue.size }
                        val wasPlaying = withContext(Dispatchers.Main) { player.isPlaying }
                        val currentPosition = withContext(Dispatchers.Main) { player.currentPosition }
                        val currentSongId = currentSong?.id ?: withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId }
                        val currentMediaItem = withContext(Dispatchers.Main) { player.currentMediaItem }
                        val playlistTags = withContext(Dispatchers.Main) { playlistTagsOf(player) }
                        val originalIndex = originalIndexOf(
                            originalQueue,
                            originalTags,
                            currentSongId,
                            currentMediaItem
                        )

                        if (originalIndex == null) {
                            _stablePlayerState.update { it.copy(isShuffleEnabled = false) }
                            return@launch
                        }

                        if (originalQueue.size > BULK_REPLACE_THRESHOLD) {
                            val preservedReplacement = buildQueueSegments(
                                newQueue = originalQueue,
                                currentIndex = originalIndex,
                                currentMediaItem = currentMediaItem,
                                playlistTags = playlistTags,
                                newQueueTags = originalTags
                            )
                            val replacedInPlace = withContext(Dispatchers.Main) {
                                preservedReplacement?.let { preparedSegments ->
                                    replacePlayerQueuePreservingCurrent(player, originalIndex, preparedSegments)
                                } == true
                            }

                            if (!replacedInPlace) {
                                val preparedQueue = buildQueueReplacement(
                                    newQueue = originalQueue,
                                    targetIndex = originalIndex,
                                    currentMediaItem = currentMediaItem,
                                    playlistTags = playlistTags,
                                    newQueueTags = originalTags
                                )
                                withContext(Dispatchers.Main) {
                                    replacePlayerQueue(player, preparedQueue, currentPosition)
                                }
                            }
                        } else {
                            val reordered = withContext(Dispatchers.Main) {
                                reorderQueueInPlace(player, originalQueue, originalTags)
                            }
                            if (!reordered) {
                                val preservedReplacement = buildQueueSegments(
                                    newQueue = originalQueue,
                                    currentIndex = originalIndex,
                                    currentMediaItem = currentMediaItem,
                                    playlistTags = playlistTags,
                                    newQueueTags = originalTags
                                )
                                val replacedInPlace = withContext(Dispatchers.Main) {
                                    preservedReplacement?.let { preparedSegments ->
                                        replacePlayerQueuePreservingCurrent(player, originalIndex, preparedSegments)
                                    } == true
                                }

                                if (!replacedInPlace) {
                                    val preparedQueue = buildQueueReplacement(
                                        newQueue = originalQueue,
                                        targetIndex = originalIndex,
                                        currentMediaItem = currentMediaItem,
                                        playlistTags = playlistTags,
                                        newQueueTags = originalTags
                                    )
                                    withContext(Dispatchers.Main) {
                                        replacePlayerQueue(player, preparedQueue, currentPosition)
                                    }
                                }
                            }
                        }

                        updateQueueCallback(originalQueue)
                        _stablePlayerState.update { it.copy(isShuffleEnabled = false) }
                        withContext(Dispatchers.Main) {
                            dualPlayerEngine.cancelNext()
                            if (wasPlaying && !player.isPlaying) {
                                player.play()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error toggling local shuffle")
                } finally {
                    lastShuffleToggleFinishedAtMs = SystemClock.elapsedRealtime()
                    _stablePlayerState.update { it.copy(isShuffleTransitionInProgress = false) }
                    shuffleToggleJob = null
                }
            }
        }
    }

    /**
     * Shuffles [currentSongs] with the playing song first and applies it to the player without
     * interrupting playback. The pre-shuffle order is saved once so shuffle off can restore it.
     */
    private suspend fun shuffleQueue(
        player: Player,
        currentSongs: List<Song>,
        currentSong: Song?,
        updateQueueCallback: (List<Song>) -> Unit
    ) {
        var playlistTags = withContext(Dispatchers.Main) { playlistTagsOf(player) }
        if (!queueStateHolder.hasOriginalQueue()) {
            queueStateHolder.setOriginalQueueOrder(
                currentSongs,
                playlistIdsLinedUpWith(currentSongs, playlistTags)
            )
        }

        val currentMediaId = withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId } ?: currentSong?.id
        val playerCurrentIndex = withContext(Dispatchers.Main) { player.currentMediaItemIndex }
            .takeIf { it in currentSongs.indices }
        var currentIndex = when {
            playerCurrentIndex != null && currentMediaId != null &&
                currentSongs.getOrNull(playerCurrentIndex)?.id == currentMediaId -> playerCurrentIndex
            playerCurrentIndex != null && currentMediaId == null -> playerCurrentIndex
            currentMediaId != null ->
                currentSongs.indexOfFirst { it.id == currentMediaId }.takeIf { it >= 0 }
            else -> null
        } ?: 0
        var songs = currentSongs
        val movedToFront = withContext(Dispatchers.Main) {
            if (
                currentIndex > 0 &&
                player.mediaItemCount == currentSongs.size &&
                player.currentMediaItemIndex == currentIndex
            ) {
                player.moveMediaItem(currentIndex, 0)
                true
            } else {
                false
            }
        }
        if (movedToFront) {
            songs = listOf(currentSongs[currentIndex]) +
                currentSongs.filterIndexed { index, _ -> index != currentIndex }
            currentIndex = 0
            playlistTags = withContext(Dispatchers.Main) { playlistTagsOf(player) }
        }
        val (currentPosition, wasPlaying, currentMediaItem) = withContext(Dispatchers.Main) {
            Triple(player.currentPosition, player.isPlaying, player.currentMediaItem)
        }

        val shuffledQueue = withContext(Dispatchers.Default) {
            QueueUtils.buildAnchoredShuffleQueueSuspending(songs, currentIndex)
        }

        if (currentSongs.size > BULK_REPLACE_THRESHOLD) {
            val preservedReplacement = buildQueueSegments(
                newQueue = shuffledQueue,
                currentIndex = currentIndex,
                currentMediaItem = currentMediaItem,
                playlistTags = playlistTags
            )
            val replacedInPlace = withContext(Dispatchers.Main) {
                preservedReplacement?.let { preparedSegments ->
                    replacePlayerQueuePreservingCurrent(player, currentIndex, preparedSegments)
                } == true
            }

            if (!replacedInPlace) {
                val preparedQueue = buildQueueReplacement(
                    newQueue = shuffledQueue,
                    targetIndex = currentIndex,
                    currentMediaItem = currentMediaItem,
                    playlistTags = playlistTags
                )
                withContext(Dispatchers.Main) {
                    replacePlayerQueue(player, preparedQueue, currentPosition)
                }
            }
        } else {
            val reordered = withContext(Dispatchers.Main) {
                reorderQueueInPlace(player, shuffledQueue)
            }
            if (!reordered) {
                val preservedReplacement = buildQueueSegments(
                    newQueue = shuffledQueue,
                    currentIndex = currentIndex,
                    currentMediaItem = currentMediaItem,
                    playlistTags = playlistTags
                )
                val replacedInPlace = withContext(Dispatchers.Main) {
                    preservedReplacement?.let { preparedSegments ->
                        replacePlayerQueuePreservingCurrent(player, currentIndex, preparedSegments)
                    } == true
                }

                if (!replacedInPlace) {
                    val preparedQueue = buildQueueReplacement(
                        newQueue = shuffledQueue,
                        targetIndex = currentIndex,
                        currentMediaItem = currentMediaItem,
                        playlistTags = playlistTags
                    )
                    withContext(Dispatchers.Main) {
                        replacePlayerQueue(player, preparedQueue, currentPosition)
                    }
                }
            }
        }

        updateQueueCallback(shuffledQueue)
        _stablePlayerState.update { it.copy(isShuffleEnabled = true) }
        withContext(Dispatchers.Main) {
            dualPlayerEngine.cancelNext()
            if (wasPlaying && !player.isPlaying) {
                player.play()
            }
        }

        scope?.launch {
            if (userPreferencesRepository.persistentShuffleEnabledFlow.first()) {
                userPreferencesRepository.setShuffleOn(true)
            }
        }
    }

    /**
     * Draws a new shuffled order once a repeat-all queue starts over, so every pass plays in a
     * fresh order instead of looping the same one.
     */
    fun reshuffleForRepeat(
        currentSongs: List<Song>,
        currentSong: Song?,
        updateQueueCallback: (List<Song>) -> Unit
    ) {
        if (shuffleToggleJob?.isActive == true || currentSongs.size < 2) return
        if (!_stablePlayerState.value.isShuffleEnabled) return
        val coroutineScope = scope ?: return
        shuffleToggleJob = coroutineScope.launch {
            _stablePlayerState.update { it.copy(isShuffleTransitionInProgress = true) }
            try {
                val player: Player = mediaController ?: dualPlayerEngine.masterPlayer
                shuffleQueue(player, currentSongs, currentSong, updateQueueCallback)
            } finally {
                _stablePlayerState.update { it.copy(isShuffleTransitionInProgress = false) }
                shuffleToggleJob = null
            }
        }
    }

    fun onCleared() {
        stopProgressUpdates()
        remoteSeekUnlockJob?.cancel()
        remoteSeekUnlockJob = null
        shuffleToggleJob?.cancel()
        shuffleToggleJob = null
        // scope = null // scope in our class is private val scope: CoroutineScope = appScope, so we don't need to nullify it if it is not mutable, or we can just skip nullifying it.
    }
}


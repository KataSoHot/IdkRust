package com.shorts.rustplayer

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import kotlin.math.abs

data class PlaybackTelemetry(
    val droppedFrames: Long = 0L,
    val decodedFrames: Long = 0L,
    val activePositionMs: Long = 0L,
    val activeDurationMs: Long = 0L,
    val isPlaying: Boolean = false
)

@OptIn(UnstableApi::class)
class PlayerPool(context: Context) {

    private class Slot(
        val index: Int,
        val player: ExoPlayer,
        var assignedPath: String? = null,
        var boundViewRef: WeakReference<TextureView>? = null,
        var boundSurfaceRef: WeakReference<SurfaceTexture>? = null,
        var errorRetryCount: Int = 0
    )

    private val appContext = context.applicationContext
    private val slots: List<Slot>

    private val mountedViews = HashMap<String, WeakReference<TextureView>>()

    private var activePath: String? = null
    private var shouldPlayActive: Boolean = false
    private var currentSpeed: Float = 1.0f

    private val _firstFramePaths = MutableStateFlow<Set<String>>(emptySet())
    val firstFramePaths: StateFlow<Set<String>> = _firstFramePaths.asStateFlow()

    private val _videoSizes = MutableStateFlow<Map<String, Pair<Int, Int>>>(emptyMap())
    val videoSizes: StateFlow<Map<String, Pair<Int, Int>>> = _videoSizes.asStateFlow()

    private val _telemetry = MutableStateFlow(PlaybackTelemetry())
    val telemetry: StateFlow<PlaybackTelemetry> = _telemetry.asStateFlow()

    var onExternalPause: ((String) -> Unit)? = null

    init {
        slots = List(3) { idx ->
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ 5_000,
                    /* maxBufferMs = */ 15_000,
                    /* bufferForPlaybackMs = */ 50,
                    /* bufferForPlaybackAfterRebufferMs = */ 100
                )
                .setTargetBufferBytes(32 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(30_000, /* retainBackBufferFromKeyframe = */ true)
                .build()

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()

            val player = ExoPlayer.Builder(appContext)
                .setLoadControl(loadControl)
                .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
                .setHandleAudioBecomingNoisy(true)
                .build()
                .apply {
                    repeatMode = Player.REPEAT_MODE_ALL
                    setSeekParameters(SeekParameters.EXACT)
                }

            val slot = Slot(idx, player)

            player.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    val path = slot.assignedPath ?: return
                    slot.errorRetryCount = 0
                    if (path !in _firstFramePaths.value) {
                        _firstFramePaths.value = _firstFramePaths.value + path
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    val path = slot.assignedPath ?: return
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        val effectiveW = (videoSize.width * videoSize.pixelWidthHeightRatio).toInt().coerceAtLeast(1)
                        val effectiveH = videoSize.height
                        _videoSizes.value = _videoSizes.value + (path to (effectiveW to effectiveH))
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    // Never call setVideoTextureView or seekTo here — prevents STATE_READY burst/speedup loops.
                    if (playbackState == Player.STATE_READY) {
                        slot.errorRetryCount = 0
                    }
                    if (slot.assignedPath == activePath) {
                        updateTelemetrySnapshot()
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (slot.assignedPath == activePath) {
                        updateTelemetrySnapshot()
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    val path = slot.assignedPath ?: return
                    if (!playWhenReady &&
                        path == activePath &&
                        (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ||
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
                    ) {
                        shouldPlayActive = false
                        onExternalPause?.invoke(path)
                        updateTelemetrySnapshot()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.w("RustShortsPerf", "Player slot $idx error: ${error.errorCodeName}", error)
                    // Bounded single retry prevents infinite CPU spin on corrupted files
                    if (slot.errorRetryCount < 1) {
                        slot.errorRetryCount += 1
                        val pos = player.currentPosition.coerceAtLeast(0L)
                        player.prepare()
                        if (pos > 0L) player.seekTo(pos)
                    }
                }
            })

            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onDroppedVideoFrames(
                    eventTime: AnalyticsListener.EventTime,
                    droppedFrames: Int,
                    elapsedMs: Long
                ) {
                    if (droppedFrames > 0 && slot.assignedPath == activePath) {
                        val cur = _telemetry.value
                        _telemetry.value = cur.copy(droppedFrames = cur.droppedFrames + droppedFrames)
                        Log.d("RustShortsPerf", "Dropped $droppedFrames frames in ${elapsedMs}ms")
                    }
                }
            })

            slot
        }
    }

    /**
     * Prepares the 3-slot window (current, next, prev) while reusing already-loaded slots.
     * Guarantees surface is attached BEFORE starting playback so frames never burst/speed up.
     */
    fun prepareWindow(
        prev: VideoItem?,
        current: VideoItem?,
        next: VideoItem?,
        startPositionMs: Long,
        shouldPlay: Boolean,
        speed: Float,
        forceSeekCurrent: Boolean
    ) {
        currentSpeed = speed
        shouldPlayActive = shouldPlay

        if (current == null) {
            pauseAll()
            activePath = null
            _telemetry.value = PlaybackTelemetry()
            return
        }

        val desired = LinkedHashMap<String, VideoItem>()
        desired[current.filePath] = current
        if (next != null) desired[next.filePath] = next
        if (prev != null) desired[prev.filePath] = prev

        val keepPaths = desired.keys
        val reusableSlots = mutableListOf<Slot>()
        val assignedMap = HashMap<String, Slot>()

        for (slot in slots) {
            val p = slot.assignedPath
            if (p != null && p in keepPaths) {
                assignedMap[p] = slot
            } else {
                reusableSlots.add(slot)
            }
        }

        var newlyLoadedCurrent = false

        for ((path, item) in desired) {
            if (path !in assignedMap) {
                val slot = reusableSlots.removeFirstOrNull() ?: continue
                val oldPath = slot.assignedPath
                if (oldPath != null) {
                    _firstFramePaths.value = _firstFramePaths.value - oldPath
                }

                slot.boundViewRef?.get()?.let { oldView ->
                    slot.player.clearVideoTextureView(oldView)
                }
                slot.boundViewRef = null
                slot.boundSurfaceRef = null
                slot.errorRetryCount = 0
                slot.assignedPath = path

                slot.player.playWhenReady = false
                slot.player.playbackParameters = PlaybackParameters(speed)
                val mi = buildSeamlessLoopMediaItem(item); slot.player.setMediaItems(listOf(mi, mi))
                slot.player.prepare()

                if (path == current.filePath) {
                    newlyLoadedCurrent = true
                    if (startPositionMs > 250L) {
                        slot.player.seekTo(startPositionMs)
                    }
                }
                assignedMap[path] = slot
            }
        }

        for (slot in reusableSlots) {
            slot.player.playWhenReady = false
        }

        val activeChanged = (activePath != current.filePath)
        activePath = current.filePath
        if (activeChanged) _telemetry.value = PlaybackTelemetry()

        // Pause non-current slots first so only one slot holds audio focus
        for ((path, slot) in assignedMap) {
            if (path != current.filePath) {
                slot.player.playWhenReady = false
                mountedViews[path]?.get()?.takeIf { it.isAvailable }?.let { tv ->
                    attachViewOnce(slot, tv)
                }
            }
        }

        val currentSlot = assignedMap[current.filePath]
        if (currentSlot != null) {
            currentSlot.player.playbackParameters = PlaybackParameters(speed)
            if (currentSlot.player.playbackState == Player.STATE_IDLE) {
                currentSlot.player.prepare()
            }

            var didSeek = false
            if (forceSeekCurrent && !newlyLoadedCurrent) {
                val targetPos = startPositionMs.coerceAtLeast(0L)
                if (abs(currentSlot.player.currentPosition - targetPos) > 250L) {
                    currentSlot.player.seekTo(targetPos)
                    didSeek = true
                }
            }

            val tv = mountedViews[current.filePath]?.get()
            if (tv != null && tv.isAvailable) {
                val attachedFreshSurface = attachViewOnce(currentSlot, tv)
                currentSlot.player.playWhenReady = shouldPlay
                // If returning to a paused STATE_READY clip on a brand-new SurfaceTexture, push 1 frame cleanly
                if (!shouldPlay && attachedFreshSurface && !didSeek && currentSlot.player.playbackState == Player.STATE_READY) {
                    currentSlot.player.seekTo(currentSlot.player.currentPosition.coerceAtLeast(0L))
                }
            } else {
                currentSlot.player.playWhenReady = false
            }
        }

        updateTelemetrySnapshot()
    }

    /**
     * Binds a TextureView to its video's slot cleanly. Idempotent on Compose recompositions.
     */
    fun bindSurface(filePath: String, textureView: TextureView) {
        val alreadyTracked = (mountedViews[filePath]?.get() === textureView)
        val owner = slots.firstOrNull { it.assignedPath == filePath }

        if (alreadyTracked &&
            owner != null &&
            owner.boundViewRef?.get() === textureView &&
            (!textureView.isAvailable || owner.boundSurfaceRef?.get() === textureView.surfaceTexture)
        ) {
            return
        }

        mountedViews[filePath] = WeakReference(textureView)

        for (other in slots) {
            if (other.assignedPath != filePath && other.boundViewRef?.get() === textureView) {
                other.player.clearVideoTextureView(textureView)
                other.boundViewRef = null
                other.boundSurfaceRef = null
            }
        }

        installSurfaceListener(filePath, textureView)

        if (owner != null && textureView.isAvailable) {
            val attachedFresh = attachViewOnce(owner, textureView)
            if (filePath == activePath) {
                owner.player.playbackParameters = PlaybackParameters(currentSpeed)
                owner.player.playWhenReady = shouldPlayActive
                if (!shouldPlayActive && attachedFresh && owner.player.playbackState == Player.STATE_READY) {
                    owner.player.seekTo(owner.player.currentPosition.coerceAtLeast(0L))
                }
                updateTelemetrySnapshot()
            }
        }
    }

    private fun installSurfaceListener(filePath: String, textureView: TextureView) {
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                val slot = slots.firstOrNull { it.assignedPath == filePath } ?: return
                val attachedFresh = attachViewOnce(slot, textureView)
                if (filePath == activePath) {
                    slot.player.playbackParameters = PlaybackParameters(currentSpeed)
                    if (shouldPlayActive) {
                        slot.player.playWhenReady = true
                    } else if (attachedFresh && slot.player.playbackState == Player.STATE_READY) {
                        val pos = slot.player.currentPosition.coerceAtLeast(0L)
                        slot.player.seekTo(pos)
                    }
                    updateTelemetrySnapshot()
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                val slot = slots.firstOrNull { it.assignedPath == filePath }
                if (slot != null && slot.boundViewRef?.get() === textureView) {
                    slot.player.clearVideoTextureView(textureView)
                    slot.boundViewRef = null
                    slot.boundSurfaceRef = null
                }
                if (filePath in _firstFramePaths.value) {
                    _firstFramePaths.value = _firstFramePaths.value - filePath
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                if (filePath !in _firstFramePaths.value) {
                    _firstFramePaths.value = _firstFramePaths.value + filePath
                }
            }
        }
    }

    fun unbindSurface(filePath: String, textureView: TextureView) {
        if (mountedViews[filePath]?.get() === textureView) {
            mountedViews.remove(filePath)
        }
        val owner = slots.firstOrNull { it.assignedPath == filePath }
        if (owner != null && owner.boundViewRef?.get() === textureView) {
            owner.player.clearVideoTextureView(textureView)
            owner.boundViewRef = null
            owner.boundSurfaceRef = null
        }
        if (filePath in _firstFramePaths.value) {
            _firstFramePaths.value = _firstFramePaths.value - filePath
        }
    }

    /**
     * Calls setVideoTextureView ONCE per (TextureView, SurfaceTexture) pair.
     * Returns true if a new TextureView or SurfaceTexture was attached.
     */
    private fun attachViewOnce(slot: Slot, textureView: TextureView): Boolean {
        val currentSt = textureView.surfaceTexture
        val sameView = (slot.boundViewRef?.get() === textureView)
        val sameSurface = (currentSt != null && slot.boundSurfaceRef?.get() === currentSt)

        if (sameView && (currentSt == null || sameSurface)) {
            return false
        }

        slot.player.setVideoTextureView(textureView)
        slot.boundViewRef = WeakReference(textureView)
        slot.boundSurfaceRef = currentSt?.let { WeakReference(it) }
        return true
    }

    fun setPlayWhenReady(filePath: String, play: Boolean) {
        if (filePath == activePath) {
            shouldPlayActive = play
        }
        val slot = slots.firstOrNull { it.assignedPath == filePath } ?: return
        val tv = mountedViews[filePath]?.get()
        if (play) {
            if (slot.player.playbackState == Player.STATE_IDLE) {
                slot.player.prepare()
            }
            if (tv != null && tv.isAvailable) {
                attachViewOnce(slot, tv)
                slot.player.playWhenReady = true
            }
        } else {
            slot.player.playWhenReady = false
        }
        updateTelemetrySnapshot()
    }

    fun setSpeed(speed: Float) {
        currentSpeed = speed
        for (slot in slots) {
            slot.player.playbackParameters = PlaybackParameters(speed)
        }
    }

    fun seekTo(filePath: String, positionMs: Long) {
        val slot = slots.firstOrNull { it.assignedPath == filePath } ?: return
        slot.player.seekTo(positionMs.coerceAtLeast(0L))
        updateTelemetrySnapshot()
    }

    fun getCurrentPosition(filePath: String): Long {
        val slot = slots.firstOrNull { it.assignedPath == filePath } ?: return 0L
        return slot.player.currentPosition.coerceAtLeast(0L)
    }

    fun pauseAll() {
        shouldPlayActive = false
        for (slot in slots) {
            slot.player.playWhenReady = false
        }
        updateTelemetrySnapshot()
    }

    fun rebindActiveSurfaceIfAvailable(shouldPlay: Boolean) {
        shouldPlayActive = shouldPlay
        val path = activePath ?: return
        val slot = slots.firstOrNull { it.assignedPath == path } ?: return
        val tv = mountedViews[path]?.get()
        if (tv != null && tv.isAvailable) {
            val attachedFresh = attachViewOnce(slot, tv)
            slot.player.playbackParameters = PlaybackParameters(currentSpeed)
            slot.player.playWhenReady = shouldPlay
            if (!shouldPlay && attachedFresh && slot.player.playbackState == Player.STATE_READY) {
                slot.player.seekTo(slot.player.currentPosition.coerceAtLeast(0L))
            }
        } else {
            if (tv != null && slot.boundViewRef?.get() === tv) {
                slot.player.clearVideoTextureView(tv)
                slot.boundViewRef = null
                slot.boundSurfaceRef = null
                if (path in _firstFramePaths.value) {
                    _firstFramePaths.value = _firstFramePaths.value - path
                }
                installSurfaceListener(path, tv)
            }
            slot.player.playWhenReady = false
        }
        updateTelemetrySnapshot()
    }

    fun pollActiveProgress() {
        updateTelemetrySnapshot()
    }

    private fun updateTelemetrySnapshot() {
        val path = activePath
        val slot = if (path != null) slots.firstOrNull { it.assignedPath == path } else null
        val cur = _telemetry.value
        if (slot == null) {
            if (cur.isPlaying || cur.activeDurationMs != 0L || cur.activePositionMs != 0L) {
                _telemetry.value = cur.copy(isPlaying = false, activePositionMs = 0L, activeDurationMs = 0L)
            }
            return
        }
        val pos = slot.player.currentPosition.coerceAtLeast(0L)
        val dur = slot.player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
        val decoded = slot.player.videoDecoderCounters?.renderedOutputBufferCount?.toLong() ?: 0L
        _telemetry.value = cur.copy(
            decodedFrames = decoded,
            activePositionMs = pos,
            activeDurationMs = dur,
            isPlaying = slot.player.isPlaying
        )
    }

    /**
     * Clips the MediaItem end to the shorter of the video/audio track durations when they differ
     * by >20ms (common in downloaded MP4s where AAC outlives H.264 by ~100ms), preventing the
     * last video frame from freezing while ExoPlayer waits for the audio tail to end.
     */
    private fun buildSeamlessLoopMediaItem(item: VideoItem): MediaItem {
        val uri = Uri.parse(item.uri)
        val extractor = MediaExtractor()
        var videoDurUs = 0L
        var audioDurUs = 0L
        var videoTrackIndex = -1
        var lastVideoSampleUs = 0L
        try {
            try {
                extractor.setDataSource(appContext, uri, null)
            } catch (_: Exception) {
                extractor.setDataSource(item.filePath)
            }
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (!fmt.containsKey(MediaFormat.KEY_DURATION)) continue
                val durUs = fmt.getLong(MediaFormat.KEY_DURATION)
                if (mime.startsWith("video/") && durUs > videoDurUs) {
                    videoDurUs = durUs
                    videoTrackIndex = i
                }
                if (mime.startsWith("audio/") && durUs > audioDurUs) audioDurUs = durUs
            }

            // Only scan the last GOP when tracks actually mismatch (>20ms), leaving normal videos untouched.
            if (videoTrackIndex >= 0 && videoDurUs > 0L && audioDurUs > 0L &&
                kotlin.math.abs(audioDurUs - videoDurUs) > 20_000L
            ) {
                extractor.selectTrack(videoTrackIndex)
                extractor.seekTo(videoDurUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (true) {
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleTimeUs < 0L) break
                    if (sampleTimeUs > lastVideoSampleUs) lastVideoSampleUs = sampleTimeUs
                    if (!extractor.advance()) break
                }
            }
        } catch (_: Exception) {
            return MediaItem.fromUri(uri)
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }

        val clipEndMs = if (videoDurUs > 0L && audioDurUs > 0L && kotlin.math.abs(audioDurUs - videoDurUs) > 20_000L) {
            val effectiveVideoUs = if (lastVideoSampleUs > 0L) minOf(videoDurUs, lastVideoSampleUs) else videoDurUs
            val rawEndMs = minOf(effectiveVideoUs, audioDurUs) / 1000L
            val trimmedEndMs = if (rawEndMs > 500L) rawEndMs - 35L else rawEndMs
            Log.d(
                "RustShortsPerf",
                "Clip ${item.displayName}: vid=${videoDurUs / 1000}ms aud=${audioDurUs / 1000}ms lastVid=${lastVideoSampleUs / 1000}ms clipEnd=${trimmedEndMs}ms"
            )
            trimmedEndMs.coerceAtLeast(100L)
        } else {
            C.TIME_END_OF_SOURCE
        }

        return if (clipEndMs != C.TIME_END_OF_SOURCE) {
            MediaItem.Builder()
                .setUri(uri)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setEndPositionMs(clipEndMs)
                        .build()
                )
                .build()
        } else {
            MediaItem.fromUri(uri)
        }
    }

    fun release() {
        mountedViews.clear()
        for (slot in slots) {
            slot.boundViewRef?.get()?.let { slot.player.clearVideoTextureView(it) }
            slot.boundViewRef = null
            slot.boundSurfaceRef = null
            slot.player.release()
        }
    }
}

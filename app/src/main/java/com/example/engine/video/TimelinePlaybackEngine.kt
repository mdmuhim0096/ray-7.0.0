package com.example.engine.video

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.example.core.model.MediaType
import com.example.domain.model.CanvasSettings
import com.example.domain.model.TimelineProjectData
import com.example.domain.model.VideoClipItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class TimelinePlaybackEngine(
    context: Context,
    private val scope: CoroutineScope
) {
    val player: ExoPlayer = ExoPlayer.Builder(context.applicationContext).build()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _playheadMs = MutableStateFlow(0L)
    val playheadMs: StateFlow<Long> = _playheadMs.asStateFlow()

    private val _activeClipIndex = MutableStateFlow(0)
    val activeClipIndex: StateFlow<Int> = _activeClipIndex.asStateFlow()

    private val _playerError = MutableStateFlow<String?>(null)
    val playerError: StateFlow<String?> = _playerError.asStateFlow()

    private var clipOffsets: List<Pair<VideoClipItem, Long>> = emptyList()
    private var currentCanvas: CanvasSettings = CanvasSettings()
    private var totalDurationMs: Long = 0L
    private var videoTotalDurationMs: Long = 0L
    private var playheadJob: Job? = null
    private var lastTimelineHash: Int = 0
    private var appliedEffectPayload: Any? = null
    private var appliedEffectsActive: Boolean = false
    private var recoveryAttemptedForCurrentMedia: Boolean = false

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlayingNow: Boolean) {
                _isPlaying.value = isPlayingNow
                if (isPlayingNow) startPlayheadPolling() else stopPlayheadPolling()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val index = player.currentMediaItemIndex
                _activeClipIndex.value = index
                applyClipParametersForIndex(index)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    recoveryAttemptedForCurrentMedia = false
                } else if (playbackState == Player.STATE_ENDED) {
                    _isPlaying.value = false
                    stopPlayheadPolling()
                    _playheadMs.value = videoTotalDurationMs.coerceAtMost(totalDurationMs)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                android.util.Log.e("RayPlayback", "ExoPlayer error (${error.errorCodeName})", error)
                if (appliedEffectsActive || !recoveryAttemptedForCurrentMedia) {
                    // Recover automatically by clearing hardware GL video effects and re-preparing cleanly
                    recoveryAttemptedForCurrentMedia = true
                    appliedEffectsActive = false
                    appliedEffectPayload = null
                    val savedPos = _playheadMs.value.coerceIn(0L, totalDurationMs)
                    val (targetIdx, localPos) = resolveClipAndLocalPosition(savedPos)
                    player.stop()
                    runCatching { player.setVideoEffects(emptyList()) }
                    if (clipOffsets.isNotEmpty()) {
                        val mediaItems = clipOffsets.map { (clip, _) -> buildMediaItem(clip) }
                        player.setMediaItems(mediaItems, targetIdx, localPos)
                        player.prepare()
                    }
                } else {
                    val causeMsg = error.cause?.localizedMessage?.takeIf { it.isNotBlank() }
                    _playerError.value = causeMsg ?: error.localizedMessage ?: "Unsupported media format"
                }
                _isPlaying.value = false
                stopPlayheadPolling()
            }
        })
    }

    fun syncTimeline(data: TimelineProjectData) {
        currentCanvas = data.canvas
        totalDurationMs = data.totalDurationMillis()
        val newOffsets = data.clipStartOffsets()
        videoTotalDurationMs = newOffsets.sumOf { it.first.effectiveDurationMs }
        val structureHash = newOffsets.map { (c, _) ->
            listOf(
                c.id,
                c.sourceUri,
                c.trimStartMs,
                c.trimEndMs,
                c.speed,
                c.isFrozen,
                c.freezeDurationMs,
                c.isReversed,
                c.reversedFilePath
            )
        }.hashCode()

        clipOffsets = newOffsets

        if (newOffsets.isEmpty()) {
            lastTimelineHash = 0
            appliedEffectPayload = null
            player.stop()
            if (appliedEffectsActive) {
                appliedEffectsActive = false
                runCatching { player.setVideoEffects(emptyList()) }
            }
            player.clearMediaItems()
            _playheadMs.value = 0L
            return
        }

        if (structureHash != lastTimelineHash) {
            lastTimelineHash = structureHash
            val savedPlayhead = _playheadMs.value.coerceIn(0L, totalDurationMs)
            val mediaItems = newOffsets.map { (clip, _) -> buildMediaItem(clip) }
            val (targetIdx, localPos) = resolveClipAndLocalPosition(savedPlayhead)
            _activeClipIndex.value = targetIdx

            // Must update video effects only while player is stopped/idle to avoid VideoSink crash
            player.stop()
            applyClipParametersForIndex(targetIdx, allowEffectRebind = true)
            player.setMediaItems(mediaItems, targetIdx, localPos)
            player.prepare()
        } else {
            // Live-update volume, speed, and (only if non-empty GL effects actually changed) video effects
            applyClipParametersForIndex(player.currentMediaItemIndex, allowEffectRebind = true)
        }
    }

    fun play() {
        if (clipOffsets.isEmpty()) return
        _playerError.value = null
        val endThreshold = (videoTotalDurationMs - 40L).coerceAtLeast(0L)
        if (player.playbackState == Player.STATE_ENDED ||
            (videoTotalDurationMs > 0L && _playheadMs.value >= endThreshold) ||
            _playheadMs.value >= (totalDurationMs - 40L).coerceAtLeast(0L)
        ) {
            seekTo(0L)
        }
        if (player.playbackState == Player.STATE_IDLE) {
            player.prepare()
        }
        player.play()
    }

    fun pause() {
        player.pause()
    }

    fun togglePlayPause() {
        if (player.isPlaying) pause() else play()
    }

    fun seekTo(globalPositionMs: Long) {
        val clamped = globalPositionMs.coerceIn(0L, totalDurationMs.coerceAtLeast(0L))
        _playheadMs.value = clamped
        if (clipOffsets.isEmpty()) return
        val (index, localMs) = resolveClipAndLocalPosition(clamped)
        if (index in clipOffsets.indices) {
            val clip = clipOffsets[index].first
            val mediaSeekMs = if (clip.mediaType == MediaType.IMAGE || clip.isFrozen) {
                localMs
            } else {
                (localMs * clip.speed).toLong().coerceAtLeast(0L)
            }
            if (player.currentMediaItemIndex != index) {
                player.seekTo(index, mediaSeekMs)
                _activeClipIndex.value = index
                applyClipParametersForIndex(index)
            } else {
                player.seekTo(mediaSeekMs)
            }
        }
    }

    fun stepFrame(forward: Boolean) {
        pause()
        val delta = if (forward) 33L else -33L
        seekTo(_playheadMs.value + delta)
    }

    fun release() {
        stopPlayheadPolling()
        player.release()
    }

    private fun buildMediaItem(clip: VideoClipItem): MediaItem {
        val reversedFile = clip.reversedFilePath?.let { java.io.File(it) }?.takeIf { it.exists() && it.length() > 512L }
        val thumbFile = clip.thumbnailPath?.let { java.io.File(it) }?.takeIf { it.exists() && it.length() > 128L }

        val builder = MediaItem.Builder().setMediaId(clip.id)

        if (clip.mediaType == MediaType.IMAGE || (clip.isFrozen && thumbFile != null)) {
            val imageUri = if (thumbFile != null) Uri.fromFile(thumbFile) else Uri.parse(clip.sourceUri)
            builder.setUri(imageUri)
            if (thumbFile != null || clip.sourceUri.endsWith(".jpg", ignoreCase = true) || clip.sourceUri.endsWith(".jpeg", ignoreCase = true)) {
                builder.setMimeType(androidx.media3.common.MimeTypes.IMAGE_JPEG)
            } else if (clip.sourceUri.endsWith(".png", ignoreCase = true)) {
                builder.setMimeType(androidx.media3.common.MimeTypes.IMAGE_PNG)
            }
            builder.setImageDurationMs(clip.effectiveDurationMs)
        } else if (clip.isReversed && reversedFile != null) {
            builder.setUri(Uri.fromFile(reversedFile))
        } else {
            builder.setUri(Uri.parse(clip.sourceUri))
            val start = clip.trimStartMs.coerceAtLeast(0L)
            val end = if (clip.isFrozen) {
                (start + clip.freezeDurationMs).coerceAtLeast(start + 200L)
            } else {
                clip.trimEndMs.coerceAtLeast(start + 200L)
            }
            val needsTrim = start > 0L || clip.isFrozen ||
                (clip.originalDurationMs > 0L && end < clip.originalDurationMs - 50L)
            if (needsTrim) {
                builder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(start)
                        .setEndPositionMs(end)
                        .build()
                )
            }
        }
        return builder.build()
    }

    private fun applyClipParametersForIndex(index: Int, allowEffectRebind: Boolean = true) {
        if (index !in clipOffsets.indices) return
        val clip = clipOffsets[index].first
        val desiredVol = if (clip.isMuted) 0f else clip.volume.coerceIn(0f, 1f)
        if (kotlin.math.abs(player.volume - desiredVol) > 0.005f) {
            player.volume = desiredVol
        }
        val desiredSpeed = clip.speed.coerceIn(0.25f, 4f)
        val desiredPitch = clip.voiceEffect.pitch
        if (player.playbackParameters.speed != desiredSpeed || player.playbackParameters.pitch != desiredPitch) {
            player.playbackParameters = PlaybackParameters(desiredSpeed, desiredPitch)
        }
        // On API 33+ (Android 13+), EditorPreviewStage applies ColorMatrix, Blur, and AGSL ChromaKey
        // directly to the TextureView layer with zero PlaybackVideoGraphWrapper rebinds.
        // On API 31-32, RenderEffect handles ColorMatrix/Blur while ExoPlayer handles ChromaKeyGlEffect.
        // On API < 31, ExoPlayer handles all video effects.
        val sdkInt = android.os.Build.VERSION.SDK_INT
        if (sdkInt < android.os.Build.VERSION_CODES.TIRAMISU &&
            clip.mediaType == MediaType.VIDEO && !clip.isFrozen
        ) {
            val effects = if (sdkInt < android.os.Build.VERSION_CODES.S) {
                VideoEffectProcessor.buildClipVideoEffects(
                    clip = clip,
                    canvas = currentCanvas,
                    isExport = false
                )
            } else {
                buildList {
                    if (clip.chromaKey.enabled && clip.chromaKey.tolerance > 0.005f) {
                        add(ChromaKeyGlEffect(clip.chromaKey, backgroundArgb = null))
                    }
                    if (clip.mask.preset != com.example.domain.model.VideoMaskPreset.NONE) {
                        add(VideoMaskGlEffect(clip.mask, backgroundArgb = null))
                    }
                }
            }
            val newPayload: Any? = if (effects.isEmpty()) {
                null
            } else if (sdkInt < android.os.Build.VERSION_CODES.S) {
                listOf(
                    clip.cropRect,
                    clip.filter,
                    clip.adjustments,
                    clip.chromaKey,
                    clip.mask,
                    clip.effect.preset,
                    clip.effect.intensity
                )
            } else {
                listOf(clip.chromaKey, clip.mask)
            }
            val needsUpdate = newPayload != appliedEffectPayload && (effects.isNotEmpty() || appliedEffectsActive)
            if (needsUpdate && allowEffectRebind) {
                appliedEffectPayload = newPayload
                appliedEffectsActive = effects.isNotEmpty()
                if (player.playbackState == Player.STATE_IDLE) {
                    runCatching { player.setVideoEffects(effects) }
                } else {
                    val wasPlaying = player.isPlaying
                    val curIdx = player.currentMediaItemIndex.coerceIn(0, (clipOffsets.size - 1).coerceAtLeast(0))
                    val curPos = player.currentPosition.coerceAtLeast(0L)
                    player.stop()
                    runCatching { player.setVideoEffects(effects) }
                    val mediaItems = clipOffsets.map { (c, _) -> buildMediaItem(c) }
                    player.setMediaItems(mediaItems, curIdx, curPos)
                    player.prepare()
                    if (wasPlaying) player.play()
                }
            }
        }
    }

    private fun resolveClipAndLocalPosition(globalMs: Long): Pair<Int, Long> {
        clipOffsets.forEachIndexed { idx, (clip, startOffset) ->
            val endOffset = startOffset + clip.effectiveDurationMs
            if (globalMs <= endOffset || idx == clipOffsets.lastIndex) {
                val local = (globalMs - startOffset).coerceIn(0L, clip.effectiveDurationMs)
                return idx to local
            }
        }
        return 0 to 0L
    }

    private fun startPlayheadPolling() {
        stopPlayheadPolling()
        playheadJob = scope.launch {
            while (isActive) {
                val idx = player.currentMediaItemIndex
                if (idx in clipOffsets.indices) {
                    val (clip, startOffset) = clipOffsets[idx]
                    val rawPos = player.currentPosition.coerceAtLeast(0L)
                    val scaledPos = if (clip.mediaType == MediaType.IMAGE || clip.isFrozen) {
                        rawPos
                    } else {
                        (rawPos / clip.speed.coerceIn(0.25f, 4f)).toLong()
                    }
                    _playheadMs.value = (startOffset + scaledPos).coerceIn(0L, totalDurationMs)
                }
                delay(33L)
            }
        }
    }

    private fun stopPlayheadPolling() {
        playheadJob?.cancel()
        playheadJob = null
    }
}

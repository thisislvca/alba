@file:OptIn(ExperimentalLayoutApi::class)

package me.lvca.alba.app.ui.viewer

import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.designsystem.AlbaBottomSheet
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.AlbaSheetHeading
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.engine.source.MediaRead
import java.text.NumberFormat
import java.util.Locale

typealias PlaybackReader = suspend (String, Long, Long) -> MediaRead

@androidx.annotation.OptIn(UnstableApi::class)
internal class LibraryDataSource(private val id: String, private val reader: PlaybackReader) : BaseDataSource(true) {
    private var handle: MediaRead? = null
    private var uri: Uri? = null
    private var remaining = -1L
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val opened = runBlocking { reader(id, dataSpec.position, dataSpec.length) }
        handle = opened; uri = dataSpec.uri
        remaining = if (dataSpec.length >= 0) dataSpec.length else opened.length
        transferStarted(dataSpec)
        return remaining
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return -1
        val count = requireNotNull(handle).input.read(buffer, offset, if (remaining < 0) length else minOf(length.toLong(), remaining).toInt())
        if (count > 0) { if (remaining >= 0) remaining -= count; bytesTransferred(count) }
        return count
    }
    override fun getUri(): Uri? = uri
    override fun close() { if (handle != null) { handle?.close(); handle = null; uri = null; transferEnded() } }
}

private class PlaybackMemory(position: Long, playing: Boolean) {
    var position by mutableLongStateOf(position)
    var playing by mutableStateOf(playing)
    var suspended = false
    var player: ExoPlayer? = null

    fun capture() {
        player?.let {
            position = it.currentPosition.coerceAtLeast(0)
            if (!suspended) playing = it.playWhenReady
        }
    }

    companion object {
        val Saver = listSaver<PlaybackMemory, Any>(
            save = { it.capture(); listOf(it.position, it.playing) },
            restore = { PlaybackMemory(it[0] as Long, it[1] as Boolean) },
        )
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoPlayer(
    id: String,
    reader: PlaybackReader,
    modifier: Modifier = Modifier,
    autoPlay: Boolean = false,
    localReference: String? = null,
    onPlayingChanged: (Boolean) -> Unit = {},
    optionsOpen: Boolean = false,
    onDismissOptions: () -> Unit = {},
    loopEnabled: Boolean = true,
    showPlaybackControls: Boolean = true,
    controlsVisible: Boolean = true,
    onControlsVisibleChange: (Boolean) -> Unit = {},
    playbackHidesChrome: Boolean = true,
) {
    val context = LocalContext.current
    val latestShowPlaybackControls by rememberUpdatedState(showPlaybackControls)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var error by remember(id) { mutableStateOf<Int?>(null) }
    var state by remember(id) { mutableStateOf(R.string.loading) }
    var videoAspect by remember(id) { mutableFloatStateOf(16f / 9f) }
    var isPlaying by remember(id) { mutableStateOf(false) }
    var position by remember(id) { mutableLongStateOf(0L) }
    var duration by remember(id) { mutableLongStateOf(0L) }
    var scrubbing by remember(id) { mutableStateOf(false) }
    var scrubPosition by remember(id) { mutableLongStateOf(0L) }
    var resumeAfterSeek by remember(id) { mutableStateOf(false) }
    // The viewer owns chrome visibility; a tap on the video toggles it exactly like a tap on a photo.
    var overlayVisible by remember(id) { mutableStateOf(controlsVisible) }
    LaunchedEffect(controlsVisible) { overlayVisible = controlsVisible }
    val latestControlsChange by rememberUpdatedState(onControlsVisibleChange)
    fun setOverlay(visible: Boolean) {
        overlayVisible = visible
        latestControlsChange(visible)
    }
    var muted by rememberSaveable(id) { mutableStateOf(false) }
    var speed by rememberSaveable(id) { mutableFloatStateOf(1f) }
    val memory = rememberSaveable(id, saver = PlaybackMemory.Saver) { PlaybackMemory(0, autoPlay) }
    val currentReader by rememberUpdatedState(reader)
    val player = remember(id, localReference) { ExoPlayer.Builder(context)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .build().apply {
        if (localReference != null) setMediaItem(MediaItem.fromUri(localReference))
        else setMediaSource(ProgressiveMediaSource.Factory { LibraryDataSource(id) { media, start, count -> currentReader(media, start, count) } }
            .createMediaSource(MediaItem.fromUri("alba://playback")))
        addListener(object : Player.Listener {
            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) videoAspect = size.width * size.pixelWidthHeightRatio / size.height
            }
            override fun onEvents(player: Player, events: Player.Events) {
                memory.capture()
                isPlaying = player.isPlaying
                duration = player.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
                state = when (player.playbackState) {
                Player.STATE_READY -> if (player.isPlaying) R.string.playing else R.string.ready
                Player.STATE_ENDED -> R.string.ended
                else -> R.string.loading
            } }
            override fun onPlayerError(exception: PlaybackException) {
                error = if (exception.errorCode in 4000..4999) R.string.this_device_cannot_decode_this_video_format else R.string.video_playback_failed
            }
        })
        seekTo(memory.position)
        playWhenReady = memory.playing
        repeatMode = if (loopEnabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        setPlaybackSpeed(speed)
        volume = if (muted) 0f else 1f
        memory.player = this
        prepare()
    } }
    LaunchedEffect(isPlaying) { onPlayingChanged(isPlaying) }
    LaunchedEffect(loopEnabled) { player.repeatMode = if (loopEnabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF }
    LaunchedEffect(showPlaybackControls) {
        if (!showPlaybackControls) player.pause()
    }
    LaunchedEffect(player) {
        while (true) {
            if (isPlaying && latestShowPlaybackControls && overlayVisible) {
                // Read the player clock each visible frame; a tween would lag behind a seek.
                withFrameNanos { if (!scrubbing) position = player.currentPosition.coerceAtLeast(0L) }
            } else {
                if (!scrubbing) position = player.currentPosition.coerceAtLeast(0L)
                delay(100)
            }
        }
    }
    val hidesChrome by rememberUpdatedState(playbackHidesChrome)
    LaunchedEffect(isPlaying, overlayVisible, scrubbing) {
        if (isPlaying && overlayVisible && !scrubbing) {
            delay(3_000)
            // The playback overlay always steps aside (which also stops its per-frame clock); the viewer's chrome only
            // goes with it when playback hides the chrome.
            if (hidesChrome) setOverlay(false) else overlayVisible = false
        }
    }
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                memory.capture()
                memory.suspended = true
                player.pause()
            } else if (event == Lifecycle.Event.ON_START && memory.suspended) {
                memory.suspended = false
                player.playWhenReady = memory.playing
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            if (memory.player === player) { memory.capture(); memory.player = null }
            lifecycle.removeObserver(observer)
            player.release()
        }
    }
    val playbackState = stringResource(state)
    BoxWithConstraints(modifier.testTag("video-player").semantics { stateDescription = playbackState },
        contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, maxHeight * videoAspect)
        // Ignore visibility: the bars hide with the chrome, and the controls must not jump when they do.
        val navBottom = WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
        val controlsOnVideo = (maxHeight + width / videoAspect) / 2 > maxHeight - navBottom - 163.dp
        AndroidView(factory = { PlayerView(it).apply { useController = false; this.player = player } },
            update = { it.player = player; it.keepScreenOn = state == R.string.playing }, modifier = Modifier.size(width, width / videoAspect))
        Box(Modifier.fillMaxSize().clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
            onClickLabel = stringResource(R.string.toggle_photo_controls),
        ) { setOverlay(!overlayVisible) })
        val fade = tween<Float>(if (reduceGalleryMotion()) 80 else ViewerSpec.CHROME_FADE_MILLIS, easing = LinearEasing)
        androidx.compose.animation.AnimatedVisibility(showPlaybackControls && (overlayVisible || scrubbing),
            modifier = Modifier.align(Alignment.BottomCenter), enter = fadeIn(fade), exit = fadeOut(fade)) {
            val darkControls = AlbaTheme.colors.isDark || isPlaying || controlsOnVideo
            val ink = viewerColors().let { if (darkControls) it.videoOnDark else it.videoOnLight }.ink
            Column(
                Modifier.fillMaxWidth().padding(bottom = navBottom + 76.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {
                        if (player.isPlaying) player.pause() else { setOverlay(true); player.play() }
                    }, modifier = Modifier.size(48.dp).testTag("video-play-pause")) {
                        Icon(if (isPlaying) AlbaIcons.Pause else AlbaIcons.PlayArrow,
                            stringResource(if (isPlaying) R.string.pause_video else R.string.play_video), tint = ink)
                    }
                    Text("${videoTime(if (scrubbing) scrubPosition else position)} / ${videoTime(duration)}",
                        Modifier.weight(1f), textAlign = TextAlign.Center, color = ink,
                        style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                    IconButton(onClick = { muted = !muted; player.volume = if (muted) 0f else 1f },
                        modifier = Modifier.size(48.dp).testTag("video-mute")) {
                        Icon(if (muted) AlbaIcons.VolumeOff else AlbaIcons.VolumeUp,
                            stringResource(if (muted) R.string.unmute_video else R.string.mute_video), tint = ink)
                    }
                }
                Spacer(Modifier.height(15.dp))
                VideoTimeline(
                    position = if (scrubbing) scrubPosition else position,
                    duration = duration,
                    darkCanvas = darkControls,
                    onSeekStart = {
                        resumeAfterSeek = player.isPlaying
                        scrubbing = true; scrubPosition = position; player.pause(); setOverlay(true)
                    },
                    onSeek = { next -> scrubPosition = next; player.seekTo(next) },
                    onSeekFinished = {
                        scrubbing = false
                        if (resumeAfterSeek) player.play()
                        resumeAfterSeek = false
                    },
                )
            }
        }
        error?.let { message ->
            Surface(Modifier.align(Alignment.BottomCenter).padding(16.dp)) {
                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(message))
                    FilledTonalButton(onClick = {
                        memory.capture(); error = null
                        player.seekTo(memory.position)
                        player.prepare()
                        player.playWhenReady = memory.playing
                    }, modifier = Modifier.testTag("retry-video")) { Text(stringResource(R.string.retry_video)) }
                }
            }
        }
    }
    if (optionsOpen) PlaybackSpeedSheet(speed, select = { value ->
        speed = value; player.setPlaybackSpeed(value); onDismissOptions()
    }, dismiss = onDismissOptions)
}

/** The speeds the player offers, slowest first. */
internal val playbackSpeeds = listOf(.25f, .5f, 1f, 1.5f, 2f)

/**
 * Playback speed as a single choice: one radio row per speed, each a 56dp target, labelled with the number in the
 * person's locale ("0,25×" in Italian). Choosing a speed applies it and closes the sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybackSpeedSheet(speed: Float, select: (Float) -> Unit, dismiss: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val number = remember(locale) { NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 } }
    AlbaBottomSheet(onDismissRequest = dismiss, modifier = Modifier.testTag("playback-speed-sheet")) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = AlbaSpacing.md)) {
            Box(Modifier.padding(horizontal = 20.dp)) { AlbaSheetHeading(stringResource(R.string.playback_speed), dismiss = dismiss) }
            Column(Modifier.selectableGroup()) {
                playbackSpeeds.forEach { value ->
                    val selected = speed == value
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .selectable(selected = selected, role = Role.RadioButton, onClick = { select(value) })
                        .padding(horizontal = 20.dp).testTag("playback-speed-$value"),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
                        RadioButton(selected = selected, onClick = null)
                        Text(stringResource(R.string.playback_speed_value, number.format(value)), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}

private fun videoTime(millis: Long): String {
    val seconds = (millis.coerceAtLeast(0L) / 1_000L).toInt()
    return if (seconds >= 3_600) String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3_600, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

@Composable
private fun VideoTimeline(
    position: Long,
    duration: Long,
    darkCanvas: Boolean,
    onSeekStart: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekFinished: () -> Unit,
) {
    val controls = viewerColors().let { if (darkCanvas) it.videoOnDark else it.videoOnLight }
    val played = controls.ink
    val remaining = controls.track
    val fraction = if (duration > 0L) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val beginSeek by rememberUpdatedState(onSeekStart)
    val seek by rememberUpdatedState(onSeek)
    val finishSeek by rememberUpdatedState(onSeekFinished)
    Canvas(Modifier.fillMaxWidth().padding(horizontal = 18.dp).height(48.dp)
        .testTag("video-timeline")
        .semantics {
            progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
            setProgress { value ->
                if (duration <= 0L) false else { onSeekStart(); onSeek((duration * value.coerceIn(0f, 1f)).toLong()); onSeekFinished(); true }
            }
        }
        .pointerInput(duration) {
            detectTapGestures { tap ->
                if (duration > 0L) {
                    val inset = 4.dp.toPx()
                    val progress = ((tap.x - inset) / (size.width - inset * 2).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    beginSeek(); seek((duration * progress).toLong()); finishSeek()
                }
            }
        }
        // Axis-locked: a vertical swipe that starts on the rail still dismisses or opens details.
        .pointerInput(duration) {
            detectHorizontalDragGestures(onDragStart = { if (duration > 0L) beginSeek() },
                onDragEnd = { if (duration > 0L) finishSeek() }, onDragCancel = { if (duration > 0L) finishSeek() }) { change, _ ->
                if (duration > 0L) {
                    val inset = 4.dp.toPx()
                    val progress = ((change.position.x - inset) / (size.width - inset * 2).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    seek((duration * progress).toLong())
                }
                change.consume()
            }
        }) {
        val y = size.height / 2f
        val bar = 8.dp.toPx()
        val inset = bar / 2f
        val x = inset + (size.width - bar) * fraction
        val gap = 4.dp.toPx()
        val radius = CornerRadius(inset, inset)
        if (x > gap) drawRoundRect(played, Offset(0f, y - inset), Size(x - gap, bar), radius)
        if (x + gap < size.width) {
            drawRoundRect(remaining, Offset(x + gap, y - inset), Size(size.width - x - gap, bar), radius)
            // The terminal dot is distinct from the draggable playhead.
            val end = size.width - inset
            if (end - x > gap + 2.dp.toPx()) drawCircle(played, 2.dp.toPx(), Offset(end, y))
        }
        drawLine(played, start = Offset(x, y - 21.dp.toPx()), end = Offset(x, y + 21.dp.toPx()),
            strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
    }
}

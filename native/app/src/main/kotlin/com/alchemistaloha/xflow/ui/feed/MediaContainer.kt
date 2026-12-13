package com.alchemistaloha.xflow.ui.feed

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.ClosedCaptionOff
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import coil3.compose.AsyncImage
import coil3.compose.rememberAsyncImagePainter
import com.alchemistaloha.xflow.core.model.Tweet
import com.alchemistaloha.xflow.core.model.VideoEndAction
import com.alchemistaloha.xflow.core.player.BottomEdgeLayout
import com.alchemistaloha.xflow.core.player.ScrubMath
import com.alchemistaloha.xflow.core.player.TapEvent
import com.alchemistaloha.xflow.core.player.TapSequenceDetector
import com.alchemistaloha.xflow.core.player.formatSeekTime
import com.alchemistaloha.xflow.core.util.AppLogger
import com.alchemistaloha.xflow.data.settings.SettingsStore
import com.alchemistaloha.xflow.data.settings.ViewerPrefs
import com.alchemistaloha.xflow.player.PlayerPool
import com.alchemistaloha.xflow.player.SubtitleInfo
import com.alchemistaloha.xflow.player.SubtitleStore
import com.alchemistaloha.xflow.ui.theme.AppColors
import com.alchemistaloha.xflow.ui.theme.AppDurations
import com.alchemistaloha.xflow.ui.theme.PressableScale
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.random.Random

private val HeartSize = 96.dp

/** Hearts on screen at once; a faster tapper replaces the oldest. */
private const val MaxHearts = 12

/** A like request is not repeated within this time, whatever the taps do. */
private const val LikeRepeatGuardMs = 2_000L

/** One heart of a double (triple, ...) tap, at the place of its own tap. */
private class HeartBurst(val position: Offset, val angle: Float) {
    val progress = Animatable(0f)
}

/** Above a caption of three lines with its name, date and "Translate" line. */
private val SubtitleBottomInFeed = 184.dp
private val EaseOutBack = CubicBezierEasing(0.175f, 0.885f, 0.32f, 1.275f)
private val EaseOut = CubicBezierEasing(0f, 0f, 0.58f, 1f)
private val EaseIn = CubicBezierEasing(0.42f, 0f, 1f, 1f)

private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

/** Heart scale over the 700 ms pop: in with a bounce, settle, hold, then grow out. */
internal fun heartScale(t: Float): Float = when {
    t < 0.28f -> lerp(0.3f, 1.15f, EaseOutBack.transform(t / 0.28f))
    t < 0.42f -> lerp(1.15f, 1f, EaseOut.transform((t - 0.28f) / 0.14f))
    t < 0.70f -> 1f
    else -> lerp(1f, 1.25f, EaseIn.transform((t - 0.70f) / 0.30f))
}

internal fun heartOpacity(t: Float): Float =
    if (t <= 0.62f) 1f else 1f - EaseIn.transform(((t - 0.62f) / 0.38f).coerceIn(0f, 1f))

/** Rise in dp (negative is up). */
internal fun heartRise(t: Float): Float =
    if (t <= 0.45f) 0f else -36f * EaseIn.transform(((t - 0.45f) / 0.55f).coerceIn(0f, 1f))

@Composable
internal fun ThinSpinner(modifier: Modifier = Modifier) {
    CircularProgressIndicator(
        modifier = modifier.size(28.dp),
        strokeWidth = 2.2.dp,
        color = Color.White.copy(alpha = 0.7f),
    )
}

/**
 * The media of one feed page: a video, an image (or a swipeable set of images), or the text
 * card for a tweet without media. Handles tap = play/pause, double tap = like, the seek bar,
 * fullscreen, retry / auto-skip on playback errors and what happens when a video ends.
 *
 * [overlay] is drawn above the media (caption and action buttons); it receives the fullscreen
 * toggle when the item is a video.
 */
@OptIn(UnstableApi::class)
@Composable
fun TiktokMediaContainer(
    tweet: Tweet,
    isVisible: Boolean,
    modifier: Modifier = Modifier,
    autoFullscreen: Boolean = false,
    onPlaybackError: (() -> Unit)? = null,
    overlay: (@Composable (onFullscreen: (() -> Unit)?, isFullscreen: Boolean, mediaIndex: Int) -> Unit)? = null,
) {
    val density = LocalDensity.current.density
    val view = LocalView.current
    val activity = LocalContext.current.findActivity()
    val scope = rememberCoroutineScope()

    val taps = remember { TapSequenceDetector() }
    // Waits out the double-tap window for a first tap.
    val singleTapJob = remember { arrayOfNulls<Job>(1) }
    var isPlaying by remember { mutableStateOf(false) }
    // True only when the user paused by tapping; drives the centre play icon, so it does not
    // flash while loading or while a swipe pauses the video.
    var userPaused by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    var retryCount by remember(tweet.id) { mutableIntStateOf(0) }
    var failure by remember(tweet.id) { mutableStateOf<String?>(null) }
    var videoSize by remember { mutableStateOf(VideoSize.UNKNOWN) }
    var controlsVisible by remember { mutableStateOf(true) }
    var autoFullscreenDone by remember { mutableStateOf(false) }

    // Double-tap hearts: one per tap, several at a time.
    val hearts = remember { mutableStateListOf<HeartBurst>() }
    val likeSentAt = remember(tweet.id) { longArrayOf(0L) }
    // Height of the video page, to place a tap that landed on the seek bar's strip.
    var pageHeightPx by remember { mutableIntStateOf(0) }

    val visibleNow by rememberUpdatedState(isVisible)
    val tweetNow by rememberUpdatedState(tweet)
    val onPlaybackErrorNow by rememberUpdatedState(onPlaybackError)

    val isFullscreen = Fullscreen.tweetId == tweet.id
    val player: ExoPlayer? = if (tweet.isVideo) PlayerPool[tweet.id] else null

    fun currentPlayer(): ExoPlayer? = if (tweetNow.isVideo) PlayerPool[tweetNow.id] else null

    /** Play/pause. Runs for a tap that stood alone, never for a tap of a double tap. */
    fun togglePlayPause() {
        val p = currentPlayer() ?: return
        val wasPlaying = p.playWhenReady && p.playbackState != Player.STATE_ENDED
        if (wasPlaying) p.pause() else {
            if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
            p.play()
        }
        userPaused = wasPlaying
    }

    /** A heart where the finger tapped. Playback is not touched. */
    fun heartAt(position: Offset, like: Boolean) {
        // Only the tap that makes the double tap likes, and only a post that is not liked yet
        // (hearts always show, TikTok style). The like is applied in the background, so the
        // "liked" flag can lag behind fast taps; the time guard keeps a second request from
        // turning into an unlike. The tweet is passed along because hashtag and profile feeds
        // show tweets that are not in the main feed's list.
        val now = SystemClock.uptimeMillis()
        if (like && !liveTweetNow(tweetNow).isLiked && now - likeSentAt[0] > LikeRepeatGuardMs) {
            likeSentAt[0] = now
            toggleLike(tweetNow)
        }
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        val heart = HeartBurst(position, (Random.nextFloat() - 0.5f) * 0.5f)
        if (hearts.size >= MaxHearts) hearts.removeAt(0)
        hearts += heart
        scope.launch {
            try {
                heart.progress.animateTo(1f, tween(700, easing = LinearEasing))
            } finally {
                hearts.remove(heart)
            }
        }
    }

    fun dispatchTaps(events: List<TapEvent>) {
        // A touch on a page that is still sliding in (or already leaving) is not for this item.
        if (!visibleNow) return
        for (event in events) {
            when (event) {
                is TapEvent.Single ->
                    if (Fullscreen.tweetId == tweetNow.id) controlsVisible = !controlsVisible
                    else togglePlayPause()
                is TapEvent.Heart -> heartAt(Offset(event.x * density, event.y * density), like = event.isFirst)
            }
        }
    }

    /**
     * A first tap acts only once the double-tap window has passed without a second touch.
     * Until then nothing happens, so a double tap never pauses the video.
     */
    fun awaitSingleTap() {
        singleTapJob[0]?.cancel()
        singleTapJob[0] = null
        if (taps.singleTapDeadlineMs == null) return
        singleTapJob[0] = scope.launch {
            while (true) {
                val deadline = taps.singleTapDeadlineMs ?: break
                val wait = deadline - SystemClock.uptimeMillis()
                if (wait > 0) delay(wait)
                val events = taps.poll(SystemClock.uptimeMillis())
                if (events.isNotEmpty()) {
                    dispatchTaps(events)
                    break
                }
                // The finger is down again: its release decides. Look again shortly in case it
                // is simply held.
                delay(32)
            }
        }
    }

    /** A complete tap reported by another touch area (the top rows of the seek bar's strip). */
    fun tapFromOutside(position: Offset, downTimeMs: Long) {
        val x = position.x / density
        val y = position.y / density
        taps.pointerDown(OutsidePointerId, x, y, downTimeMs)
        dispatchTaps(taps.pointerUp(OutsidePointerId, x, y, SystemClock.uptimeMillis()))
        awaitSingleTap()
    }

    val tapModifier = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                // Raw events, never consumed: this does not compete with the page scroll.
                // Swipes also arrive here; TapSequenceDetector rejects them by distance and time.
                val event = awaitPointerEvent(PointerEventPass.Initial)
                for (change in event.changes) {
                    val id = change.id.value
                    val x = change.position.x / density
                    val y = change.position.y / density
                    when {
                        change.changedToDown() -> taps.pointerDown(id, x, y, change.uptimeMillis)
                        change.changedToUp() -> {
                            dispatchTaps(taps.pointerUp(id, x, y, change.uptimeMillis))
                            awaitSingleTap()
                        }
                        change.pressed && change.positionChanged() -> taps.pointerMove(id, x, y)
                    }
                }
            }
        }
    }

    LaunchedEffect(isVisible) {
        if (isVisible) {
            autoFullscreenDone = false
        } else {
            taps.reset()
            singleTapJob[0]?.cancel()
            singleTapJob[0] = null
            userPaused = false
        }
    }

    // ---- text only ----
    // Everything on the page stops at the top edge of the tab bar. Only the seek bar and the
    // image bar use the rows under it (see BottomEdgeLayout).
    val body = Modifier.fillMaxSize().padding(bottom = tabBarOverlap)

    if (tweet.mediaUrls.isEmpty()) {
        Box(modifier.then(body)) {
            // Double tap likes a text post too; a single tap has nothing to do here.
            Box(Modifier.fillMaxSize().then(tapModifier)) {
                TextTweetCard(tweet)
            }
            LikeHearts(hearts)
            overlay?.invoke(null, false, 0)
        }
        return
    }

    // ---- images ----
    if (!tweet.isVideo) {
        Box(modifier.fillMaxSize()) {
            val pagerState = rememberPagerState { tweet.mediaUrls.size }
            Box(body) {
                Box(Modifier.fillMaxSize().then(tapModifier)) {
                    if (tweet.mediaUrls.size == 1) {
                        FeedImage(tweet.mediaUrls.first())
                    } else {
                        HorizontalPager(state = pagerState, modifier = Modifier.fillMaxSize(), beyondViewportPageCount = 1) { index ->
                            FeedImage(tweet.mediaUrls[index])
                        }
                    }
                }
                LikeHearts(hearts)
                overlay?.invoke(null, false, pagerState.currentPage)
            }
            // Position bar on the tab bar's edge, where the video seek bar is: drag it to slide
            // through the images, tap a segment to jump.
            ImagePositionBar(
                pagerState,
                tweet.mediaUrls.size,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        return
    }

    // ---- video ----
    if (player == null) {
        // No player yet: show the poster and the overlay rather than a bare spinner, so the
        // page already looks like itself while swiping in.
        Box(modifier.then(body)) {
            Thumbnail(tweet.thumbnailUrl)
            ThinSpinner(Modifier.align(Alignment.Center))
            overlay?.invoke(null, false, 0)
        }
        return
    }

    fun exitFullscreen() = Fullscreen.exit(activity)

    fun toggleFullscreen() {
        if (Fullscreen.tweetId == tweetNow.id) {
            exitFullscreen()
        } else {
            val size = currentPlayer()?.videoSize ?: VideoSize.UNKNOWN
            controlsVisible = true
            Fullscreen.enter(
                activity,
                tweetNow.id,
                (size.width * size.pixelWidthHeightRatio).roundToInt(),
                size.height,
            )
        }
    }

    // Listen to this tweet's player. If the pool hands this tweet a new player (the old one
    // was released and warmed up again), the listener moves over to it.
    DisposableEffect(player) {
        isPlaying = player.isPlaying
        buffering = player.playbackState == Player.STATE_BUFFERING
        videoSize = player.videoSize
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) userPaused = false
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                videoSize = size
            }

            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_ENDED) {
                    if (!visibleNow) return
                    // Read when the video ends, so the "Auto next" switch applies to the video
                    // that is playing.
                    when (SettingsStore.state.value.videoEndAction) {
                        VideoEndAction.pause -> Unit // Already stopped at the end
                        // The default: loop, also in full screen.
                        VideoEndAction.replay -> {
                            player.seekTo(0)
                            player.play()
                        }
                        // Auto next: leave full screen and re-use the skip callback.
                        VideoEndAction.playNext -> {
                            if (Fullscreen.tweetId == tweetNow.id) exitFullscreen()
                            onPlaybackErrorNow?.invoke()
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val settings = SettingsStore.state.value
                if (Fullscreen.tweetId == tweetNow.id) exitFullscreen()
                val description = "${error.errorCodeName}: ${error.message ?: error.cause?.message ?: ""}"
                if (retryCount < settings.playbackRetryLimit) {
                    retryCount++
                    AppLogger.log(
                        "XFLOW: Video playback error. Retrying ($retryCount/${settings.playbackRetryLimit})... Error: $description",
                    )
                    // Re-open media to retry
                    PlayerPool.reopen(tweetNow.id, tweetNow.mediaUrls.first(), play = visibleNow)
                } else {
                    AppLogger.log("XFLOW: Video playback failed after retry. Skipping item.")
                    failure = description
                    onPlaybackErrorNow?.invoke()
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // Play when this page becomes the current one, pause when it stops being it.
    LaunchedEffect(isVisible, player) {
        if (isVisible) {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            player.play()
        } else {
            player.pause()
        }
    }

    // Nothing plays while the app is in the background.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player.pause() }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        if (visibleNow && !userPaused && player.playbackState != Player.STATE_ENDED) player.play()
    }

    // Leaving the page (or the screen) while fullscreen puts the window back.
    DisposableEffect(tweet.id) {
        onDispose { if (Fullscreen.tweetId == tweet.id) Fullscreen.exit(activity) }
    }
    LaunchedEffect(isVisible) { if (!isVisible && Fullscreen.tweetId == tweet.id) exitFullscreen() }

    // Handle auto-fullscreen if requested
    LaunchedEffect(isVisible, autoFullscreen, player) {
        if (isVisible && autoFullscreen && !autoFullscreenDone) {
            autoFullscreenDone = true
            // Wait (briefly) for the video size so the orientation is right.
            snapshotFlow { videoSize }.collect { size ->
                if (size.width > 0 && size.height > 0) {
                    if (Fullscreen.tweetId != tweetNow.id) toggleFullscreen()
                    return@collect
                }
            }
        }
    }

    // Fullscreen controls hide themselves after a moment.
    LaunchedEffect(isFullscreen, controlsVisible, isPlaying) {
        if (isFullscreen && controlsVisible && isPlaying) {
            delay(3000)
            controlsVisible = false
        }
    }

    BackHandler(enabled = isFullscreen) { exitFullscreen() }

    val failureText = failure
    if (failureText != null && retryCount >= SettingsStore.state.value.playbackRetryLimit) {
        Box(modifier.then(body), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Rounded.ErrorOutline, null, tint = AppColors.textTertiary, modifier = Modifier.size(44.dp))
                Spacer(Modifier.height(16.dp))
                Text("Playback failed. Moving to next...", color = AppColors.textSecondary)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Error: $failureText",
                    textAlign = TextAlign.Center,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                )
            }
        }
        return
    }

    Box(modifier.fillMaxSize().onSizeChanged { pageHeightPx = it.height }) {
      Box(body) {
        // Thumbnail placeholder, shows while the video is loading
        Thumbnail(tweet.thumbnailUrl)

        VideoSurface(player, videoSize)

        // Play/pause + double-tap from raw pointer events. Stops short of the seek bar's
        // touch strip.
        Box(Modifier.fillMaxSize().padding(bottom = BottomEdgeLayout.CONTENT_CLEARANCE.dp).then(tapModifier))

        // Buffering: a thin spinner, only for the item on screen.
        if (isVisible) {
            val spinnerAlpha by animateFloatAsState(
                if (buffering && !userPaused) 1f else 0f,
                tween(AppDurations.normal),
                label = "buffering",
            )
            if (spinnerAlpha > 0f) {
                ThinSpinner(Modifier.align(Alignment.Center).alpha(spinnerAlpha))
            }
        }

        // Paused: a single translucent play glyph, no disc behind it.
        if (!isFullscreen) {
            val showPlay = userPaused && !isPlaying
            val playAlpha by animateFloatAsState(if (showPlay) 1f else 0f, tween(AppDurations.fast), label = "play")
            val playScale by animateFloatAsState(
                if (showPlay) 1f else 1.35f,
                tween(AppDurations.normal, easing = EaseOutCubic),
                label = "playScale",
            )
            if (playAlpha > 0f) {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.72f),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(84.dp)
                        .graphicsLayer {
                            alpha = playAlpha
                            scaleX = playScale
                            scaleY = playScale
                        },
                )
            }
        }

        // Double-tap hearts
        LikeHearts(hearts)

        // Subtitles: above the caption in the feed, above the controls in full screen. Clear of
        // the action column on the right. Takes no touches.
        SubtitleOverlay(
            tweet,
            player,
            active = isVisible,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(
                    start = 16.dp,
                    end = if (isFullscreen) 16.dp else 72.dp,
                    bottom = when {
                        !isFullscreen -> SubtitleBottomInFeed
                        controlsVisible -> 112.dp
                        else -> 36.dp
                    },
                ),
        )

        if (isFullscreen) {
            FullscreenControls(
                tweet = tweet,
                player = player,
                visible = controlsVisible,
                isPlaying = isPlaying,
                onPlayPause = { togglePlayPause() },
                onExit = { exitFullscreen() },
            )
        } else {
            // Caption and buttons, above the tap layer so their touches are their own.
            overlay?.invoke({ toggleFullscreen() }, false, 0)
        }
      }
        // Seek bar: a line on the tab bar's edge with a thumb riding on it. Outside the body,
        // because its lowest rows lie under the tab bar; last, so its touch strip wins over
        // whatever is under it.
        if (!isFullscreen) {
            TiktokSeekBar(
                player,
                active = isVisible,
                // The strip lies along the bottom of this page; same tap rules as the video.
                onTapAbove = { inStrip, downTimeMs ->
                    val stripTop = pageHeightPx - BottomEdgeLayout.TOUCH_HEIGHT * density
                    tapFromOutside(Offset(inStrip.x, stripTop + inStrip.y), downTimeMs)
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

@Composable
private fun Thumbnail(url: String?) {
    if (url == null) return
    AsyncImage(
        model = url,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun FeedImage(url: String) {
    // Painter state instead of SubcomposeAsyncImage: no subcomposition per
    // page while the vertical pager is moving.
    val painter = rememberAsyncImagePainter(url)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )
        when (painter.state) {
            is coil3.compose.AsyncImagePainter.State.Loading -> ThinSpinner()
            is coil3.compose.AsyncImagePainter.State.Error -> Icon(
                Icons.Outlined.BrokenImage, null,
                tint = AppColors.textTertiary, modifier = Modifier.size(40.dp),
            )
            else -> Unit
        }
    }
}

/** The video picture, letterboxed to the video's own shape (fit: contain). */
@OptIn(UnstableApi::class)
@Composable
private fun VideoSurface(player: ExoPlayer, videoSize: VideoSize) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val videoWidth = videoSize.width * videoSize.pixelWidthHeightRatio
        val aspect = if (videoWidth > 0 && videoSize.height > 0) videoWidth / videoSize.height else 0f
        val boxAspect = if (maxHeight.value > 0) maxWidth.value / maxHeight.value else 0f
        val sized = when {
            aspect <= 0f || boxAspect <= 0f -> Modifier.fillMaxSize()
            aspect >= boxAspect -> Modifier.size(maxWidth, maxWidth / aspect)
            else -> Modifier.size(maxHeight * aspect, maxHeight)
        }
        // One view per player: a re-created player gets a fresh surface.
        key(player) {
            AndroidView(
                modifier = sized,
                factory = { context ->
                    TextureView(context).also { player.setVideoTextureView(it) }
                },
                onRelease = { player.clearVideoTextureView(it) },
            )
        }
    }
}

/** Pointer id for taps handed over by another touch area; real pointer ids are not negative. */
private const val OutsidePointerId = -1L

/** The hearts of a double tap and of the taps that follow it. Takes no touches. */
@Composable
private fun LikeHearts(hearts: List<HeartBurst>) {
    for (heart in hearts) {
        key(heart) { LikeHeart(heart) }
    }
}

/**
 * A heart that pops where the user tapped. Its progress is read only while placing and
 * drawing, so the animation recomposes nothing.
 */
@Composable
private fun LikeHeart(heart: HeartBurst) {
    val density = LocalDensity.current
    val half = with(density) { (HeartSize / 2).toPx() }
    Icon(
        Icons.Rounded.Favorite,
        contentDescription = null,
        tint = AppColors.like,
        modifier = Modifier
            .offset {
                val rise = heartRise(heart.progress.value).dp.toPx()
                IntOffset(
                    (heart.position.x - half).roundToInt(),
                    (heart.position.y - half + rise).roundToInt(),
                )
            }
            .size(HeartSize)
            .graphicsLayer {
                val t = heart.progress.value
                alpha = heartOpacity(t)
                rotationZ = Math.toDegrees(heart.angle.toDouble()).toFloat()
                val s = heartScale(t)
                scaleX = s
                scaleY = s
            },
    )
}

/** Controls shown over a fullscreen video: play/pause, seek bar, time, like and exit. */
@Composable
private fun FullscreenControls(
    tweet: Tweet,
    player: ExoPlayer,
    visible: Boolean,
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    onExit: () -> Unit,
) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(AppDurations.normal), label = "controls")
    if (alpha <= 0f) return

    var position by remember(player) { mutableLongStateOf(0L) }
    var duration by remember(player) { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(player) {
        while (true) {
            position = player.currentPosition
            duration = player.duration.let { if (it == androidx.media3.common.C.TIME_UNSET) 0L else it }
            delay(200)
        }
    }
    val live = rememberLiveTweet(tweet)
    val viewerPrefs by ViewerPrefs.state.collectAsState()
    // So the subtitle button is there even when subtitles were off in the feed.
    LaunchedEffect(tweet.id) { SubtitleStore.load(tweet) }

    Box(Modifier.fillMaxSize().alpha(alpha)) {
        PressableScale(onTap = onPlayPause, modifier = Modifier.align(Alignment.Center)) {
            Icon(
                if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(64.dp),
            )
        }
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.5f))
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            val fraction = dragging ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
            Slider(
                value = fraction,
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { player.seekTo(ScrubMath.seekTargetMs(it, duration)) }
                    dragging = null
                },
                enabled = duration > 0,
                colors = SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                ),
                modifier = Modifier.fillMaxWidth().height(28.dp),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${formatSeekTime(ScrubMath.seekTargetMs(fraction, duration))} / ${formatSeekTime(duration)}",
                    color = Color.White,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.weight(1f))
                PressableScale(onTap = { toggleLike(tweet) }, modifier = Modifier.padding(8.dp)) {
                    Icon(
                        if (live.isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        contentDescription = null,
                        tint = if (live.isLiked) AppColors.like else Color.White,
                    )
                }
                if (SubtitleStore.info(tweet.id) is SubtitleInfo.Available) {
                    PressableScale(
                        onTap = { ViewerPrefs.setSubtitlesOn(!viewerPrefs.subtitlesOn) },
                        tooltip = "Subtitles",
                        modifier = Modifier.padding(8.dp),
                    ) {
                        Icon(
                            if (viewerPrefs.subtitlesOn) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionOff,
                            contentDescription = "Subtitles",
                            tint = Color.White,
                        )
                    }
                }
                PressableScale(onTap = onExit, modifier = Modifier.padding(8.dp)) {
                    Icon(Icons.Rounded.FullscreenExit, contentDescription = null, tint = Color.White)
                }
            }
        }
    }
}

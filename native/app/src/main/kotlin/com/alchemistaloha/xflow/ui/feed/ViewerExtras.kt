package com.alchemistaloha.xflow.ui.feed

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.core.content.ContextCompat
import com.alchemistaloha.xflow.AppGraph
import com.alchemistaloha.xflow.core.download.DownloadLogic
import com.alchemistaloha.xflow.data.download.MediaDownloader
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.alchemistaloha.xflow.core.model.VideoEndAction
import com.alchemistaloha.xflow.data.settings.SettingsStore
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.media3.exoplayer.ExoPlayer
import com.alchemistaloha.xflow.core.model.Tweet
import com.alchemistaloha.xflow.core.subtitles.HlsSubtitles
import com.alchemistaloha.xflow.core.subtitles.SubtitleTrack
import com.alchemistaloha.xflow.core.subtitles.WebVtt
import com.alchemistaloha.xflow.core.translate.TranslateLogic
import com.alchemistaloha.xflow.data.feed.TranslationState
import com.alchemistaloha.xflow.data.feed.TranslationStore
import com.alchemistaloha.xflow.data.settings.ViewerPrefs
import com.alchemistaloha.xflow.player.SubtitleInfo
import com.alchemistaloha.xflow.player.SubtitleStore
import com.alchemistaloha.xflow.ui.theme.AppColors
import com.alchemistaloha.xflow.ui.theme.DraggableBottomSheet
import com.alchemistaloha.xflow.ui.theme.rememberDraggableSheetState
import com.alchemistaloha.xflow.ui.theme.sheetDragArea
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------
// Translation
// ---------------------------------------------------------------------------

/** The text of [tweet] as it should be read now: its translation while one is showing, else the original. */
@Composable
internal fun shownText(tweet: Tweet): String {
    val state = TranslationStore[tweet.id]
    return if (state is TranslationState.Ready && state.showing) {
        // X's translator drops links; put back any it lost so they stay tappable.
        TranslateLogic.preserveLinks(tweet.text, state.text)
    } else {
        tweet.text
    }
}

/** True when [tweet] has a translation or can ask for one. */
@Composable
internal fun canTranslate(tweet: Tweet): Boolean {
    val prefs by ViewerPrefs.state.collectAsState()
    return TranslationStore[tweet.id] != null ||
        TranslateLogic.shouldOffer(tweet.text, tweet.lang, prefs.targetLang)
}

/**
 * The line under a post's text: "Translate", then "Translated from … · Show original".
 * Draws nothing for a post that is already in the reader's language. [onMedia] picks the
 * colours for text over video; otherwise it is drawn for a dark page.
 */
@Composable
internal fun TranslateLine(tweet: Tweet, modifier: Modifier = Modifier, onMedia: Boolean = true) {
    if (!canTranslate(tweet)) return
    val state = TranslationStore[tweet.id]
    val quiet = if (onMedia) Color.White.copy(alpha = 0.7f) else AppColors.textTertiary
    val link = if (onMedia) Color.White else AppColors.accent
    val shadow = if (onMedia) FeedTextShadow else null
    val quietStyle = TextStyle(color = quiet, fontSize = 12.5.sp, shadow = shadow)
    val linkStyle = TextStyle(color = link, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, shadow = shadow)

    @Composable
    fun Link(label: String) {
        Text(
            label,
            style = linkStyle,
            modifier = Modifier
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                ) { TranslationStore.toggle(tweet) }
                // A taller target than the glyphs.
                .padding(vertical = 6.dp),
        )
    }

    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        when (state) {
            null -> Link("Translate")
            is TranslationState.Loading -> Text("Translating…", style = quietStyle, modifier = Modifier.padding(vertical = 6.dp))
            is TranslationState.Ready -> if (state.showing) {
                Text("${TranslateLogic.translatedFromLabel(state.sourceLang)} · ", style = quietStyle)
                Link("Show original")
            } else {
                Link("Show translation")
            }
            is TranslationState.Failed -> {
                Text("Couldn't translate · ", style = quietStyle)
                Link("Retry")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Subtitles
// ---------------------------------------------------------------------------

/** The track of [info] that is shown with the current settings. */
@Composable
private fun pickedTrack(info: SubtitleInfo?): SubtitleTrack? {
    val prefs by ViewerPrefs.state.collectAsState()
    val tracks = (info as? SubtitleInfo.Available)?.tracks ?: return null
    return remember(tracks, prefs.subtitleLang) {
        HlsSubtitles.pickTrack(tracks, prefs.subtitleLang, ViewerPrefs.deviceLang)
    }
}

/**
 * The subtitle line of a video, when subtitles are on and the video has some. Only this
 * composable follows the playback position, so the page around it is not redrawn.
 */
@Composable
internal fun SubtitleOverlay(tweet: Tweet, player: ExoPlayer, active: Boolean, modifier: Modifier = Modifier) {
    val prefs by ViewerPrefs.state.collectAsState()
    if (!prefs.subtitlesOn) return
    LaunchedEffect(tweet.id, active) { if (active) SubtitleStore.load(tweet) }
    val track = pickedTrack(SubtitleStore.info(tweet.id)) ?: return
    LaunchedEffect(track) { SubtitleStore.loadCues(track) }
    val cues = SubtitleStore.cues(track)
    if (cues.isNullOrEmpty()) return

    var text by remember(track) { mutableStateOf("") }
    LaunchedEffect(player, cues, active) {
        while (true) {
            text = WebVtt.textAt(cues, player.currentPosition)
            if (!active) break
            delay(120)
        }
    }
    if (text.isEmpty()) return
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(
            text,
            textAlign = TextAlign.Center,
            style = TextStyle(color = Color.White, fontSize = 15.sp, lineHeight = 1.3.em, fontWeight = FontWeight.Medium),
            modifier = Modifier
                .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

/** What the "Subtitles" row says about a video. */
internal fun subtitleSummary(info: SubtitleInfo?, picked: SubtitleTrack?): String = when (info) {
    null, SubtitleInfo.Loading -> "Checking…"
    SubtitleInfo.None -> "No subtitles for this video"
    is SubtitleInfo.Available -> {
        val name = picked?.let { HlsSubtitles.label(it) } ?: "Available"
        if (info.tracks.size > 1) "$name · ${info.tracks.size} languages" else name
    }
}

// ---------------------------------------------------------------------------
// The "More" sheet of a feed item
// ---------------------------------------------------------------------------

/**
 * The sheet behind the three dots of the action column: full screen and subtitles for a
 * video, and translation for a post in another language.
 */
@Composable
internal fun FeedMoreSheet(
    tweet: Tweet,
    onFullscreen: (() -> Unit)?,
    isFullscreen: Boolean,
    onDismiss: () -> Unit,
    mediaIndex: Int = 0,
) {
    val sheet = rememberDraggableSheetState(initialFraction = 0.62f, minFraction = 0.32f, maxFraction = 0.88f)
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val activeDownloads by MediaDownloader.active.collectAsState()
    val displayText = shownText(tweet)
    val videoUrl = tweet.mediaUrls.firstOrNull { DownloadLogic.isVideoUrl(it) }
    val imageUrls = tweet.mediaUrls.filter { DownloadLogic.isImageUrl(it) }
    val currentImage = imageUrls.getOrNull(mediaIndex.coerceIn(0, (imageUrls.size - 1).coerceAtLeast(0)))
    var pendingSave by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingSave
        pendingSave = null
        if (granted) action?.invoke()
        else Toast.makeText(context, "Storage permission is needed to save downloads", Toast.LENGTH_LONG).show()
    }

    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    fun withSavePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            action()
        } else {
            pendingSave = action
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    fun startSave(key: String, label: String, block: suspend () -> String) {
        if (MediaDownloader.isActive(key)) {
            toast("Already downloading")
            return
        }
        withSavePermission {
            toast("Downloading $label…")
            // App scope, not the sheet's: closing the sheet must not cancel the save.
            AppGraph.scope.launch {
                try {
                    val path = block()
                    Toast.makeText(context, "Saved to $path", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    if (e !is kotlinx.coroutines.CancellationException) {
                        Toast.makeText(context, "Download failed", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    fun downloadOne(url: String, video: Boolean, index: Int? = null) {
        val original = if (video) url else DownloadLogic.originalImageUrl(url)
        val ext = DownloadLogic.extensionOf(original, if (video) "mp4" else "jpg")
        val name = DownloadLogic.fileName(tweet.userHandle, tweet.id, ext, index)
        startSave("dl:${tweet.id}:$name", if (video) "video" else "image") {
            MediaDownloader.download(
                context, "dl:${tweet.id}:$name", original, name,
                DownloadLogic.mimeType(ext), video,
            )
        }
    }

    val prefs by ViewerPrefs.state.collectAsState()
    val settings by SettingsStore.state.collectAsState()
    LaunchedEffect(tweet.id) { SubtitleStore.load(tweet) }
    val info = SubtitleStore.info(tweet.id)
    val picked = pickedTrack(info)

    DraggableBottomSheet(onDismiss = onDismiss, state = sheet) {
        Text(
            "More",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            modifier = Modifier.fillMaxWidth().sheetDragArea(sheet).padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
        )
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (tweet.isVideo && onFullscreen != null) {
                SheetRow(
                    icon = if (isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                    title = if (isFullscreen) "Exit full screen" else "Full screen",
                    onTap = {
                        sheet.close()
                        onFullscreen()
                    },
                )
            }
            if (tweet.isVideo) {
                val none = info == SubtitleInfo.None
                // A video without subtitles cannot turn them on, but the switch can still be turned off.
                val usable = !none || prefs.subtitlesOn
                SheetRow(
                    icon = Icons.Rounded.ClosedCaption,
                    title = "Subtitles",
                    subtitle = subtitleSummary(info, picked),
                    enabled = usable,
                    onTap = { ViewerPrefs.setSubtitlesOn(!prefs.subtitlesOn) },
                                        trailing = { SheetSwitch(prefs.subtitlesOn) },
                )
                val tracks = (info as? SubtitleInfo.Available)?.tracks.orEmpty()
                if (tracks.size > 1 && prefs.subtitlesOn) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(start = 58.dp, end = 20.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (track in tracks) {
                            val selected = track == picked
                            Text(
                                HlsSubtitles.label(track),
                                style = TextStyle(
                                    color = if (selected) Color.Black else AppColors.textPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (selected) Color.White else AppColors.surfaceHighest)
                                    .clickable(role = Role.RadioButton) { ViewerPrefs.setSubtitleLang(track.language) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
            if (tweet.isVideo) {
                // The same setting as Settings > Playback & Feed > "After Video Ends". It is read
                // when a video ends, so it applies to the one playing now.
                SheetRow(
                    icon = Icons.Rounded.SkipNext,
                    title = "Auto next",
                    subtitle = when (settings.videoEndAction) {
                        VideoEndAction.playNext -> "Plays the next post when a video ends"
                        VideoEndAction.pause -> "Off · a finished video stops"
                        VideoEndAction.replay -> "Off · a finished video loops"
                    },
                    onTap = { SettingsStore.setAutoNext(settings.videoEndAction != VideoEndAction.playNext) },
                    trailing = { SheetSwitch(settings.videoEndAction == VideoEndAction.playNext) },
                )
            }
            if (canTranslate(tweet)) {
                val state = TranslationStore[tweet.id]
                val showing = state is TranslationState.Ready && state.showing
                SheetRow(
                    icon = Icons.Rounded.Translate,
                    title = when {
                        showing -> "Show original"
                        state is TranslationState.Loading -> "Translating…"
                        else -> "Translate post"
                    },
                    subtitle = if (showing && state is TranslationState.Ready) {
                        TranslateLogic.translatedFromLabel(state.sourceLang)
                    } else {
                        "Into ${TranslateLogic.languageName(prefs.targetLang) ?: prefs.targetLang}"
                    },
                    enabled = state !is TranslationState.Loading,
                    onTap = {
                        TranslationStore.toggle(tweet)
                        sheet.close()
                    },
                )
            }
            SheetSection("Download")
            if (videoUrl != null) {
                val key = "dl:${tweet.id}:${DownloadLogic.fileName(tweet.userHandle, tweet.id, DownloadLogic.extensionOf(videoUrl, "mp4"))}"
                SheetRow(
                    icon = Icons.Rounded.Download,
                    title = "Download video",
                    subtitle = "Best MP4 · Movies/XFlow",
                    enabled = key !in activeDownloads,
                    onTap = { downloadOne(videoUrl, video = true) },
                    trailing = if (key in activeDownloads) {
                        { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                    } else null,
                )
            } else if (tweet.isVideo) {
                SheetRow(
                    icon = Icons.Rounded.Download,
                    title = "Download video",
                    subtitle = "This post is stream-only (no MP4)",
                    enabled = false,
                    onTap = {},
                )
            }
            if (currentImage != null) {
                SheetRow(
                    icon = Icons.Rounded.Image,
                    title = if (imageUrls.size > 1) "Download current image" else "Download image",
                    subtitle = if (imageUrls.size > 1) {
                        "Image ${mediaIndex.coerceIn(0, imageUrls.lastIndex) + 1} of ${imageUrls.size} · Pictures/XFlow"
                    } else {
                        "Original size · Pictures/XFlow"
                    },
                    onTap = {
                        downloadOne(
                            currentImage, video = false,
                            index = if (imageUrls.size > 1) mediaIndex.coerceIn(0, imageUrls.lastIndex) + 1 else null,
                        )
                    },
                )
            }
            if (imageUrls.size > 1) {
                SheetRow(
                    icon = Icons.Rounded.PhotoLibrary,
                    title = "Download all images",
                    subtitle = "${imageUrls.size} images · Pictures/XFlow",
                    enabled = activeDownloads.none { it.startsWith("dl:${tweet.id}:") },
                    onTap = {
                        startSave("dl-all:${tweet.id}", "${imageUrls.size} images") {
                            var saved = 0
                            var lastPath = "Pictures/XFlow"
                            for ((i, url) in imageUrls.withIndex()) {
                                val original = DownloadLogic.originalImageUrl(url)
                                val ext = DownloadLogic.extensionOf(original, "jpg")
                                val name = DownloadLogic.fileName(tweet.userHandle, tweet.id, ext, i + 1)
                                try {
                                    lastPath = MediaDownloader.download(
                                        context, "dl:${tweet.id}:$name", original, name,
                                        DownloadLogic.mimeType(ext), video = false,
                                    )
                                    saved++
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                }
                            }
                            if (saved == 0) throw IllegalStateException("No image saved")
                            if (saved < imageUrls.size) "$lastPath ($saved/${imageUrls.size} saved)" else lastPath
                        }
                    },
                    trailing = if ("dl-all:${tweet.id}" in activeDownloads) {
                        { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                    } else null,
                )
            }
            if (displayText.isNotBlank()) {
                SheetRow(
                    icon = Icons.Rounded.Image,
                    title = "Save text as image",
                    subtitle = "PNG card · Pictures/XFlow" +
                        if (displayText != tweet.text) " · translated text" else "",
                    enabled = "text:${tweet.id}" !in activeDownloads,
                    onTap = {
                        startSave("text:${tweet.id}", "text image") {
                            MediaDownloader.saveTextCard(context, "text:${tweet.id}", tweet, displayText)
                        }
                    },
                    trailing = if ("text:${tweet.id}" in activeDownloads) {
                        { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                    } else null,
                )
            }
            SheetSection("Copy")
            if (displayText.isNotBlank()) {
                SheetRow(
                    icon = Icons.Rounded.ContentCopy,
                    title = "Copy text",
                    onTap = {
                        clipboard.setText(AnnotatedString(displayText))
                        toast("Text copied")
                    },
                )
            }
            SheetRow(
                icon = Icons.Rounded.Link,
                title = "Copy post link",
                onTap = {
                    clipboard.setText(AnnotatedString(DownloadLogic.postUrl(tweet.userHandle, tweet.id)))
                    toast("Post link copied")
                },
            )
            val mediaLink = videoUrl ?: currentImage
            if (mediaLink != null) {
                SheetRow(
                    icon = Icons.Rounded.Link,
                    title = "Copy media link",
                    onTap = {
                        clipboard.setText(AnnotatedString(mediaLink))
                        toast("Media link copied")
                    },
                )
            }
        }
    }
}

@Composable
private fun SheetSection(title: String) {
    Text(
        title.uppercase(),
        style = TextStyle(
            color = AppColors.textTertiary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
        ),
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 2.dp),
    )
}

/** The switch at the end of a sheet row; the row takes the tap. */
@Composable
private fun SheetSwitch(checked: Boolean) {
    Switch(
        checked = checked,
        onCheckedChange = null,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = AppColors.accent,
            checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = AppColors.textSecondary,
            uncheckedTrackColor = AppColors.surfaceHighest,
            uncheckedBorderColor = Color.Transparent,
        ),
    )
}

@Composable
private fun SheetRow(
    icon: ImageVector,
    title: String,
    onTap: () -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onTap) else Modifier)
            .alpha(if (enabled) 1f else 0.45f)
            .heightIn(min = 56.dp)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = AppColors.textPrimary, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = TextStyle(color = AppColors.textPrimary, fontSize = 15.5.sp))
            if (subtitle != null) {
                Text(subtitle, style = TextStyle(color = AppColors.textSecondary, fontSize = 12.5.sp))
            }
        }
        if (trailing != null) Box(Modifier.padding(start = 16.dp)) { trailing() }
    }
}

package com.alchemistaloha.xflow.ui.feed

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alchemistaloha.xflow.AppGraph
import com.alchemistaloha.xflow.core.client.FetchDiagnostics
import com.alchemistaloha.xflow.core.model.Async
import com.alchemistaloha.xflow.core.discovery.FeedModePolicy
import com.alchemistaloha.xflow.core.model.FeedSort
import com.alchemistaloha.xflow.core.settings.SettingsFormat
import com.alchemistaloha.xflow.data.subscriptions.SubscriptionListStore
import com.alchemistaloha.xflow.ui.settings.LogViewerScreen
import com.alchemistaloha.xflow.data.subscriptions.FollowingSync
import com.alchemistaloha.xflow.ui.settings.AccountAvatar
import com.alchemistaloha.xflow.ui.settings.AccountsScreen
import com.alchemistaloha.xflow.core.model.Tweet
import com.alchemistaloha.xflow.data.client.AccountStore
import com.alchemistaloha.xflow.data.db.Repository
import com.alchemistaloha.xflow.data.feed.FeedStore
import com.alchemistaloha.xflow.data.settings.SettingsStore
import com.alchemistaloha.xflow.ui.auth.LoginScreen
import com.alchemistaloha.xflow.ui.nav.MainTab
import com.alchemistaloha.xflow.ui.nav.NavigationStore
import com.alchemistaloha.xflow.ui.nav.Navigator
import com.alchemistaloha.xflow.ui.settings.DiscoveryDebugOverlay
import com.alchemistaloha.xflow.ui.settings.SettingsScreen
import com.alchemistaloha.xflow.ui.theme.AppColors
import com.alchemistaloha.xflow.ui.theme.AppLogoMark
import com.alchemistaloha.xflow.ui.theme.AppRadius
import com.alchemistaloha.xflow.ui.theme.EmptyState
import com.alchemistaloha.xflow.ui.theme.FeedTopBar
import com.alchemistaloha.xflow.ui.theme.FloatingIconButton
import com.alchemistaloha.xflow.ui.theme.PressableScale
import com.alchemistaloha.xflow.ui.theme.TopProgressLine
import kotlinx.coroutines.launch

private fun goToLogin() {
    Navigator.push {
        LoginScreen { success -> if (success) FeedStore.invalidate() }
    }
}

/** The main tab: the full-bleed vertical media feed with floating buttons on top. */
@Composable
fun TiktokFeedScreen() {
    val account by AccountStore.state.collectAsState()
    val fetchStrategy by remember {
        SettingsStore.state.map { it.fetchStrategy }.distinctUntilChanged()
    }.collectAsState(initial = SettingsStore.state.value.fetchStrategy)
    // A new mode starts at its first item: the pager (and its current index)
    // is recreated instead of carrying the old mode's position over.
    val pager = remember(fetchStrategy) { MediaPagerController(0) }

    Box(Modifier.fillMaxSize().background(AppColors.background)) {
        MediaFeed(pager)

        if (!Fullscreen.isActive) {
            FeedTopBar(
                modifier = Modifier.align(Alignment.TopCenter),
                leading = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // The wordmark would crowd out the account and action
                        // buttons on a phone; the mark alone keeps the brand.
                        // Logged out, Login needs the room more than the mark.
                        if (account != null) {
                            AppLogoMark(Modifier.padding(start = 4.dp), size = 22.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        ContentStrategyDropdown(
                            selected = fetchStrategy,
                            onSelected = { mode ->
                                FeedStore.reportViewIndex(0)
                                if (mode == fetchStrategy) {
                                    pager.jumpToPage(0)
                                    AppGraph.scope.launch { FeedStore.refresh() }
                                } else {
                                    // Same setting as Settings -> Content
                                    // Strategy; the store rebuilds, resets its
                                    // cursor/list and fetches the new mode.
                                    SettingsStore.updateDiscoveryParam(fetchStrategy = mode)
                                }
                            },
                        )
                    }
                },
                actions = {
                    account?.let { active ->
                        PressableScale(
                            onTap = { Navigator.push { AccountsScreen() } },
                            modifier = Modifier.padding(end = 4.dp),
                            tooltip = "Account @${active.screenName}. Switch account",
                        ) {
                            AccountAvatar(active)
                        }
                    }
                    if (account == null) {
                        PressableScale(onTap = { goToLogin() }, modifier = Modifier.padding(end = 4.dp)) {
                            Box(
                                Modifier
                                    .height(34.dp)
                                    .background(Color.White, RoundedCornerShape(AppRadius.xl))
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("Login", color = Color.Black, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    FloatingIconButton(
                        icon = Icons.Rounded.Refresh,
                        tooltip = "Refresh",
                        onTap = {
                            pager.jumpToPage(0)
                            FeedStore.reportViewIndex(0)
                            AppGraph.scope.launch { FeedStore.refresh() }
                        },
                    )
                    FloatingIconButton(
                        icon = Icons.Rounded.BookmarkBorder,
                        tooltip = "Bookmarks",
                        onTap = { Navigator.push { BookmarksScreen() } },
                    )
                    FloatingIconButton(
                        icon = Icons.Outlined.Settings,
                        tooltip = "Settings",
                        onTap = { Navigator.push { SettingsScreen() } },
                    )
                },
            )
        }
    }
}

/**
 * Content Strategy as a compact drop-down in the feed's top row, beside
 * Refresh, Bookmarks and Settings. Keeping it in that row leaves the media
 * unobstructed below. The chip is capped so the longest label still fits a
 * phone-width row with the account/Login control and three icon buttons.
 */
@Composable
private fun ContentStrategyDropdown(
    selected: FeedSort,
    modifier: Modifier = Modifier,
    onSelected: (FeedSort) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(160),
        label = "contentStrategyChevron",
    )
    val selectedLabel = FeedModePolicy.quickSwitchLabel(selected)

    Box(modifier) {
        Row(
            Modifier
                .height(46.dp)
                .widthIn(min = 92.dp, max = 132.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color.Black.copy(alpha = 0.52f), RoundedCornerShape(999.dp))
                .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
                .clickable(role = Role.DropdownList) { expanded = true }
                .semantics {
                    contentDescription =
                        "Content strategy: ${SettingsFormat.feedSortLabel(selected)}. Change content strategy"
                    this.selected = true
                }
                .padding(start = 12.dp, end = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                selectedLabel,
                modifier = Modifier.weight(1f, fill = false),
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                Icons.Filled.ArrowDropDown,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.86f),
                modifier = Modifier.size(20.dp).rotate(chevronRotation),
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = 252.dp, max = 320.dp)
                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(18.dp)),
            shape = RoundedCornerShape(18.dp),
            containerColor = Color(0xF218181B),
            tonalElevation = 0.dp,
            shadowElevation = 12.dp,
        ) {
            Text(
                "Content Strategy",
                modifier = Modifier.padding(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 4.dp),
                color = AppColors.textSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.4.sp,
            )
            FeedModePolicy.quickSwitchOrder.forEachIndexed { index, mode ->
                if (index == 3) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        color = AppColors.outline,
                    )
                }
                val isSelected = mode == selected
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(
                                FeedModePolicy.quickSwitchLabel(mode),
                                color = if (isSelected) Color.White else AppColors.textPrimary,
                                fontSize = 15.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                                maxLines = 1,
                            )
                            Text(
                                contentStrategyDescription(mode),
                                color = AppColors.textSecondary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelected(mode)
                    },
                    modifier = Modifier
                        .padding(horizontal = 6.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isSelected) Color.White.copy(alpha = 0.09f) else Color.Transparent)
                        .semantics {
                            contentDescription =
                                "Content strategy: ${SettingsFormat.feedSortLabel(mode)}"
                            this.selected = isSelected
                        },
                    leadingIcon = {
                        if (isSelected) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = AppColors.accent,
                                modifier = Modifier.size(20.dp),
                            )
                        } else {
                            Spacer(Modifier.size(20.dp))
                        }
                    },
                    colors = MenuDefaults.itemColors(
                        textColor = AppColors.textPrimary,
                        leadingIconColor = AppColors.accent,
                    ),
                )
            }
        }
    }
}

private fun contentStrategyDescription(mode: FeedSort): String = when (mode) {
    FeedSort.algorithmic -> "Recommended by X"
    FeedSort.chronological -> "Accounts you follow"
    FeedSort.videomixer -> "X video recommendations"
    FeedSort.latest -> "Subscriptions · newest first"
    FeedSort.popular -> "Subscriptions · most liked"
    FeedSort.trending -> "Subscriptions · trending now"
}

@Composable
private fun MediaFeed(pager: MediaPagerController) {
    val feed by FeedStore.state.collectAsState()
    val nav by NavigationStore.state.collectAsState()
    val isScreenActive = nav.selectedUser == null &&
        nav.selectedHashtag == null &&
        nav.currentTab == MainTab.media &&
        !Navigator.canPop

    when (val async = feed) {
        is Async.Loading -> FeedSkeleton()

        is Async.Error -> EmptyState(
            icon = Icons.Rounded.CloudOff,
            message = "The feed could not be built.",
            detail = "${async.error::class.simpleName}: ${async.error.message ?: ""}",
            actions = {
                FilledTonalButton(onClick = { FeedStore.invalidate() }) { Text("Retry") }
                TextButton(onClick = { goToLogin() }) { Text("Login to X") }
                TextButton(onClick = { Navigator.push { LogViewerScreen() } }) { Text("View logs") }
            },
        )

        is Async.Data -> {
            val state = async.value
            val tweets = state.tweets
            if (tweets.isEmpty()) {
                EmptyFeed(isRefreshing = state.isRefreshing)
                return
            }
            Box(Modifier.fillMaxSize()) {
                MediaPager(
                    tweets = tweets,
                    controller = pager,
                    isActive = isScreenActive,
                    // Runs once per landed page, not on every scroll tick.
                    onIndexChanged = { index -> onFeedIndexChanged(index) },
                ) { tweet, isVisible, onPlaybackError ->
                    TiktokFeedItem(tweet = tweet, isVisible = isVisible, onPlaybackError = onPlaybackError)
                }
                if (state.isRefreshing && !Fullscreen.isActive) {
                    TopProgressLine(Modifier.align(Alignment.TopCenter).statusBarsPadding())
                }
            }
        }
    }
}


/**
 * First paint with no snapshot to restore: black feed, caption/action-rail
 * placeholders and a small progress line. The top bar and mode dropdown stay
 * visible above it; there is no explanatory text to read on every cold start.
 */
@Composable
private fun FeedSkeleton() {
    val placeholder = AppColors.surfaceElevated.copy(alpha = 0.55f)
    Box(Modifier.fillMaxSize().background(AppColors.background)) {
        TopProgressLine(Modifier.align(Alignment.TopCenter).statusBarsPadding())
        CircularProgressIndicator(
            Modifier.align(Alignment.Center).size(26.dp),
            strokeWidth = 2.5.dp,
        )
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = 16.dp, end = 84.dp, bottom = 56.dp),
        ) {
            Box(Modifier.width(120.dp).height(14.dp).clip(RoundedCornerShape(7.dp)).background(placeholder))
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth(0.85f).height(12.dp).clip(RoundedCornerShape(6.dp)).background(placeholder))
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth(0.55f).height(12.dp).clip(RoundedCornerShape(6.dp)).background(placeholder))
        }
        Column(
            Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 52.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            repeat(4) {
                Box(Modifier.size(46.dp).clip(CircleShape).background(placeholder))
                Spacer(Modifier.height(18.dp))
            }
        }
    }
}

/** The feed with nothing in it: what it is doing, or why it has nothing, and a way to try again. */
@Composable
private fun EmptyFeed(isRefreshing: Boolean) {
    val account by AccountStore.state.collectAsState()
    val outcome by FeedStore.lastOutcome.collectAsState()
    val subscriptions by SubscriptionListStore.state.collectAsState()
    val settings by SettingsStore.state.collectAsState()
    val usesSubscriptions = settings.fetchStrategy != FeedSort.videomixer &&
        settings.fetchStrategy != FeedSort.algorithmic &&
        settings.fetchStrategy != FeedSort.chronological
    val subscriptionCount = if (subscriptions.isLoading) null else subscriptions.allSubscriptions.size

    if (isRefreshing) {
        // No snapshot for this account/mode yet: a quiet skeleton under the
        // top bar, not a "fetching" screen. Real failures get the empty
        // state below once the refresh has actually finished.
        FeedSkeleton()
        return
    }

    val notice = FetchDiagnostics.explainEmptyFeed(
        outcome = outcome,
        loggedIn = account != null,
        subscriptionCount = subscriptionCount,
        usesSubscriptions = usesSubscriptions,
        cooldownMinutes = settings.cooldownDuration,
    )
    EmptyState(
        icon = if (outcome?.isFailure == true) Icons.Rounded.CloudOff else Icons.Rounded.PlayCircleOutline,
        message = notice.title,
        detail = notice.detail,
        actions = {
            if (account == null || notice.needsLogin) {
                FilledTonalButton(onClick = { goToLogin() }) { Text("Login to X") }
                TextButton(onClick = { AppGraph.scope.launch { FeedStore.refresh() } }) { Text("Retry") }
            } else {
                FilledTonalButton(onClick = { AppGraph.scope.launch { FeedStore.refresh() } }) { Text("Retry") }
            }
            if (account != null && usesSubscriptions) {
                TextButton(onClick = { FollowingSync.syncNow(refreshFeed = true) }) {
                    Text("Sync from account")
                }
            }
            TextButton(onClick = { Navigator.push { LogViewerScreen() } }) { Text("View logs") }
        },
    )
}

private fun onFeedIndexChanged(index: Int) {
    FeedStore.reportViewIndex(index)
    val state = (FeedStore.state.value as? Async.Data)?.value ?: return
    val tweets = state.tweets
    if (index < tweets.size) {
        val id = tweets[index].id
        AppGraph.scope.launch { Repository.markMediaAsPlayed(id) }
    }
    val settings = SettingsStore.state.value
    if (index >= tweets.size - settings.lazyLoadThreshold && !state.isRefreshing) {
        AppGraph.scope.launch { FeedStore.fetchMore() }
    }
}

/** One full-screen feed page: media + caption/action overlay (+ debug card when enabled). */
@Composable
fun TiktokFeedItem(
    tweet: Tweet,
    isVisible: Boolean,
    autoFullscreen: Boolean = false,
    onPlaybackError: (() -> Unit)? = null,
) {
    val settings by SettingsStore.state.collectAsState()
    Box(Modifier.fillMaxSize()) {
        TiktokMediaContainer(
            tweet = tweet,
            isVisible = isVisible,
            autoFullscreen = autoFullscreen,
            onPlaybackError = onPlaybackError,
            overlay = { onFullscreen, isFullscreen, mediaIndex ->
                TweetTextOverlay(tweet = tweet, onFullscreen = onFullscreen, isFullscreen = isFullscreen, mediaIndex = mediaIndex)
            },
        )
        if (settings.showDebugInfo && !Fullscreen.isActive) {
            DiscoveryDebugOverlay(
                tweet = tweet,
                modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 10.dp, top = 60.dp),
            )
        }
    }
}

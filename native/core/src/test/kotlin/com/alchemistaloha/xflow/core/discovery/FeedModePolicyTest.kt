package com.alchemistaloha.xflow.core.discovery

import com.alchemistaloha.xflow.core.model.FeedSort
import com.alchemistaloha.xflow.core.model.Tweet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedModePolicyTest {
    private fun tweet(id: String, author: String = "@a$id", following: Boolean? = null) =
        Tweet(id = id, text = "", userHandle = author, authorFollowing = following)

    @Test
    fun `only the three X timelines are X-native`() {
        assertTrue(FeedModePolicy.isXNative(FeedSort.algorithmic))
        assertTrue(FeedModePolicy.isXNative(FeedSort.chronological))
        assertTrue(FeedModePolicy.isXNative(FeedSort.videomixer))
        assertFalse(FeedModePolicy.isXNative(FeedSort.latest))
        assertFalse(FeedModePolicy.isXNative(FeedSort.popular))
        assertFalse(FeedModePolicy.isXNative(FeedSort.trending))
    }

    @Test
    fun `quick switcher lists every mode once with short labels`() {
        assertEquals(FeedSort.entries.toSet(), FeedModePolicy.quickSwitchOrder.toSet())
        assertEquals(
            listOf("For You", "Following", "Video", "Subs Latest", "Subs Popular", "Subs Trending"),
            FeedModePolicy.quickSwitchOrder.map { FeedModePolicy.quickSwitchLabel(it) },
        )
    }

    @Test
    fun `manual refresh replaces with X order and drops duplicate ids`() {
        val current = listOf(tweet("old1"), tweet("old2"))
        val fresh = listOf(tweet("x3"), tweet("x1"), tweet("x3"), tweet("x2"))
        val shown = FeedModePolicy.mergeXNativeRefresh(current, fresh, protectedIndex = 2, resetHead = true)
        assertEquals(listOf("x3", "x1", "x2"), shown.map { it.id })
    }

    @Test
    fun `background refresh keeps the protected head then X order`() {
        val current = listOf(tweet("cur1"), tweet("cur2"), tweet("cur3"))
        val fresh = listOf(tweet("cur2"), tweet("x9"), tweet("x7"))
        val shown = FeedModePolicy.mergeXNativeRefresh(current, fresh, protectedIndex = 2)
        assertEquals(listOf("cur1", "cur2", "x9", "x7"), shown.map { it.id })
    }

    @Test
    fun `appending a page preserves order and drops shown ids`() {
        val current = listOf(tweet("1"), tweet("2"))
        val page = listOf(tweet("2"), tweet("4"), tweet("3"), tweet("4"))
        val (combined, added) = FeedModePolicy.appendXNativePage(current, page)
        assertEquals(listOf("1", "2", "4", "3"), combined.map { it.id })
        assertEquals(2, added)
    }

    @Test
    fun `diagnostics count authors by follow state without handles`() {
        val shown = listOf(
            tweet("1", "@followed", following = true),
            tweet("2", "@followed", following = null),
            tweet("3", "@new", following = false),
            tweet("4", "@unknown", following = null),
            tweet("5", "@unknown", following = false),
        )
        val d = FeedModePolicy.diagnostics(fresh = shown.take(2), shown = shown)
        assertEquals(2, d.fresh)
        assertEquals(5, d.shown)
        assertEquals(3, d.uniqueAuthors)
        assertEquals(1, d.followedAuthors)
        assertEquals(2, d.unfollowedAuthors)
        assertEquals(0, d.unknownFollowAuthors)
    }
}

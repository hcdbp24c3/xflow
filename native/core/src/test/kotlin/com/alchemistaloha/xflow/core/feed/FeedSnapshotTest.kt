package com.alchemistaloha.xflow.core.feed

import com.alchemistaloha.xflow.core.model.FeedSort
import com.alchemistaloha.xflow.core.model.MediaFilter
import com.alchemistaloha.xflow.core.model.Tweet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedSnapshotTest {
    private fun tweet(id: String) = Tweet(
        id = id,
        text = "post $id https://example.com/$id",
        userHandle = "author$id",
        userAvatarUrl = "https://example.com/avatar$id.jpg",
        mediaKey = "key$id",
        mediaUrls = listOf("https://example.com/$id.mp4"),
        thumbnailUrl = "https://example.com/$id.jpg",
        isVideo = true,
        createdAtMillis = 1234L,
        source = "AlgorithmicTimeline",
        isLiked = true,
        favoriteCount = 10,
        replyCount = 2,
        retweetCount = 3,
        isRetweeted = true,
        viewCount = 99,
        isBookmarked = true,
        lang = "vi",
        hlsUrl = "https://example.com/$id.m3u8",
        authorFollowing = false,
    )

    private fun snapshot(
        account: String? = "id:1",
        mode: FeedSort = FeedSort.algorithmic,
        filters: Set<MediaFilter> = setOf(MediaFilter.video),
        savedAt: Long = 1_000_000L,
        tweets: List<Tweet> = listOf(tweet("1"), tweet("2")),
    ) = FeedSnapshotLogic.create(account, mode, filters, "cursor-1", tweets, savedAt)

    @Test
    fun `key isolates account mode and filters`() {
        val base = FeedSnapshotLogic.key("id:1", FeedSort.algorithmic, setOf(MediaFilter.video))
        assertFalse(base == FeedSnapshotLogic.key("id:2", FeedSort.algorithmic, setOf(MediaFilter.video)))
        assertFalse(base == FeedSnapshotLogic.key("id:1", FeedSort.chronological, setOf(MediaFilter.video)))
        assertFalse(base == FeedSnapshotLogic.key("id:1", FeedSort.algorithmic, setOf(MediaFilter.image)))
        // Filter order does not matter.
        assertEquals(
            FeedSnapshotLogic.key("id:1", FeedSort.algorithmic, setOf(MediaFilter.image, MediaFilter.video)),
            FeedSnapshotLogic.key("id:1", FeedSort.algorithmic, setOf(MediaFilter.video, MediaFilter.image)),
        )
    }

    @Test
    fun `usable only for exact account mode filters and within age`() {
        val snap = snapshot()
        val now = snap.savedAtMillis + 60_000
        assertTrue(FeedSnapshotLogic.isUsable(snap, "id:1", FeedSort.algorithmic, setOf(MediaFilter.video), now))
        assertFalse(FeedSnapshotLogic.isUsable(snap, "id:2", FeedSort.algorithmic, setOf(MediaFilter.video), now))
        assertFalse(FeedSnapshotLogic.isUsable(snap, "id:1", FeedSort.videomixer, setOf(MediaFilter.video), now))
        assertFalse(FeedSnapshotLogic.isUsable(snap, "id:1", FeedSort.algorithmic, setOf(MediaFilter.image), now))
        assertFalse(
            FeedSnapshotLogic.isUsable(
                snap, "id:1", FeedSort.algorithmic, setOf(MediaFilter.video),
                snap.savedAtMillis + FeedSnapshotLogic.MAX_AGE_MILLIS + 1,
            ),
        )
        assertFalse(
            FeedSnapshotLogic.isUsable(
                snap, "id:1", FeedSort.algorithmic, setOf(MediaFilter.video),
                snap.savedAtMillis - 1,
            ),
        )
        assertFalse(FeedSnapshotLogic.isUsable(null, "id:1", FeedSort.algorithmic, setOf(MediaFilter.video), now))
    }

    @Test
    fun `serialization round trip keeps render and playback fields and cursor`() {
        val snap = snapshot()
        val decoded = FeedSnapshotLogic.decode(FeedSnapshotLogic.encode(snap))
        assertEquals(snap, decoded)
        assertEquals("https://example.com/1.m3u8", decoded!!.tweets.first().hlsUrl)
        assertEquals("cursor-1", decoded.cursorBottom)
    }

    @Test
    fun `corrupt payloads are rejected`() {
        assertNull(FeedSnapshotLogic.decode(null))
        assertNull(FeedSnapshotLogic.decode(""))
        assertNull(FeedSnapshotLogic.decode("not json"))
        assertNull(FeedSnapshotLogic.decode("""{"version":99}"""))
        assertNull(FeedSnapshotLogic.decode("x".repeat(FeedSnapshotLogic.MAX_PAYLOAD_BYTES + 1)))
    }

    @Test
    fun `sanitize dedupes by id and caps items`() {
        val many = (1..100).map { tweet(it.toString()) } + tweet("1")
        val clean = FeedSnapshotLogic.sanitize(many)
        assertEquals(FeedSnapshotLogic.MAX_ITEMS, clean.size)
        assertEquals(clean.map { it.id }.distinct(), clean.map { it.id })
        assertEquals("1", clean.first().id)
    }

    @Test
    fun `fresh merge protects the watched head and dedupes`() {
        val current = listOf(tweet("1"), tweet("2"), tweet("3"))
        val fresh = listOf(tweet("9"), tweet("2"), tweet("8"))
        val merged = FeedSnapshotLogic.mergeFresh(current, fresh, protectedIndex = 2)
        // Protected head (watched post + next) stays; fresh order follows, deduped.
        assertEquals(listOf("1", "2", "9", "8"), merged.map { it.id })
    }

    @Test
    fun `encoded payload stays bounded`() {
        val big = (1..40).map { tweet(it.toString()).copy(text = "x".repeat(50_000)) }
        val payload = FeedSnapshotLogic.encode(snapshot(tweets = big))
        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= FeedSnapshotLogic.MAX_PAYLOAD_BYTES)
        assertTrue(FeedSnapshotLogic.decode(payload)!!.tweets.isNotEmpty())
    }
}

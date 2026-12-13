package com.alchemistaloha.xflow.core.discovery

import com.alchemistaloha.xflow.core.model.FeedSort
import com.alchemistaloha.xflow.core.model.Tweet

/**
 * Which main-feed modes are X's own timelines and which are built locally
 * from the subscription cache.
 *
 * The X-native modes (For You, Following, Video Mixer) must show exactly what
 * X returned, in X's order: recommendations from accounts the user does not
 * follow are the point of For You, and mixing in the subscription cache or
 * re-ranking locally destroys both the recommendations and their order.
 * Only the Subs modes use the cache and the discovery pipeline.
 */
object FeedModePolicy {
    /** True for timelines served directly by X for the signed-in account. */
    fun isXNative(sort: FeedSort): Boolean = when (sort) {
        FeedSort.algorithmic, FeedSort.chronological, FeedSort.videomixer -> true
        FeedSort.latest, FeedSort.popular, FeedSort.trending -> false
    }

    /** Order of the quick switcher on the feed: X timelines first, then Subs. */
    val quickSwitchOrder: List<FeedSort> = listOf(
        FeedSort.algorithmic,
        FeedSort.chronological,
        FeedSort.videomixer,
        FeedSort.latest,
        FeedSort.popular,
        FeedSort.trending,
    )

    /** Short label for the quick switcher chips. */
    fun quickSwitchLabel(sort: FeedSort): String = when (sort) {
        FeedSort.algorithmic -> "For You"
        FeedSort.chronological -> "Following"
        FeedSort.videomixer -> "Video"
        FeedSort.latest -> "Subs Latest"
        FeedSort.popular -> "Subs Popular"
        FeedSort.trending -> "Subs Trending"
    }

    /**
     * A refreshed X timeline: X's order untouched, duplicate ids dropped
     * (first occurrence wins). A background refresh keeps the protected head
     * (what is on screen) and puts the fresh timeline after it; a manual
     * refresh ([resetHead]) replaces the list outright.
     */
    fun mergeXNativeRefresh(
        current: List<Tweet>,
        fresh: List<Tweet>,
        protectedIndex: Int = 0,
        resetHead: Boolean = false,
    ): List<Tweet> {
        val head = if (resetHead) emptyList() else current.take(protectedIndex.coerceAtLeast(0))
        return dedupeById(head + fresh)
    }

    /**
     * The next page of an X timeline appended after what is already shown:
     * order preserved, ids already shown (or repeated inside the page)
     * dropped. Returns the combined list and how many were added.
     */
    fun appendXNativePage(current: List<Tweet>, page: List<Tweet>): Pair<List<Tweet>, Int> {
        val combined = dedupeById(current + page)
        return combined to (combined.size - current.size)
    }

    /** First occurrence of each id, in list order. */
    fun dedupeById(tweets: List<Tweet>): List<Tweet> {
        val seen = HashSet<String>()
        return tweets.filter { seen.add(it.id) }
    }

    /** Counts for the diagnostic log line; never carries handles. */
    data class Diagnostics(
        val fresh: Int,
        val shown: Int,
        val uniqueAuthors: Int,
        val followedAuthors: Int,
        val unfollowedAuthors: Int,
        val unknownFollowAuthors: Int,
    )

    fun diagnostics(fresh: List<Tweet>, shown: List<Tweet>): Diagnostics {
        // Follow state is per author; a later post may know what an earlier
        // one did not, so a known value wins over an unknown one.
        val byAuthor = LinkedHashMap<String, Boolean?>()
        for (tweet in shown) {
            val known = byAuthor[tweet.userHandle]
            if (known == null) byAuthor[tweet.userHandle] = tweet.authorFollowing
        }
        return Diagnostics(
            fresh = fresh.size,
            shown = shown.size,
            uniqueAuthors = byAuthor.size,
            followedAuthors = byAuthor.values.count { it == true },
            unfollowedAuthors = byAuthor.values.count { it == false },
            unknownFollowAuthors = byAuthor.values.count { it == null },
        )
    }
}

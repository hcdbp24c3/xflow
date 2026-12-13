package com.alchemistaloha.xflow.core.feed

import com.alchemistaloha.xflow.core.discovery.FeedModePolicy
import com.alchemistaloha.xflow.core.model.FeedSort
import com.alchemistaloha.xflow.core.model.MediaFilter
import com.alchemistaloha.xflow.core.model.Tweet
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The last feed shown for one account, one Content Strategy mode and one
 * media-filter selection.
 *
 * This is deliberately not the subscription media cache: an X-native
 * snapshot contains only posts that mode itself returned, in that mode's
 * order, so restoring it cannot reintroduce followed-account cache into
 * For You. It exists so a cold start can paint a post immediately while the
 * fresh timeline is fetched in the background.
 */
data class FeedSnapshot(
    val accountKey: String,
    val mode: FeedSort,
    val filters: Set<MediaFilter>,
    val savedAtMillis: Long,
    val cursorBottom: String?,
    val tweets: List<Tweet>,
)

object FeedSnapshotLogic {
    const val VERSION = 1
    const val MAX_ITEMS = 40
    const val MAX_PAYLOAD_BYTES = 512 * 1024
    const val MAX_AGE_MILLIS = 7L * 24 * 60 * 60 * 1000

    /** Stable storage key. Filters are part of it: a snapshot is only for the exact selection. */
    fun key(accountKey: String?, mode: FeedSort, filters: Set<MediaFilter>): String {
        val account = accountKey?.trim().takeUnless { it.isNullOrEmpty() } ?: "logged-out"
        val filterKey = filters.sortedBy { it.ordinal }.joinToString(",") { it.name }.ifEmpty { "all" }
        return "$account|${mode.name}|$filterKey"
    }

    fun filterKey(filters: Set<MediaFilter>): String =
        filters.sortedBy { it.ordinal }.joinToString(",") { it.name }

    fun parseFilters(value: String?): Set<MediaFilter>? {
        if (value.isNullOrBlank()) return emptySet()
        val out = LinkedHashSet<MediaFilter>()
        for (part in value.split(',')) {
            val filter = MediaFilter.entries.firstOrNull { it.name == part.trim() } ?: return null
            out.add(filter)
        }
        return out
    }

    /** A snapshot may be shown only for its exact account, mode and filters, and only while fresh enough. */
    fun isUsable(
        snapshot: FeedSnapshot?,
        accountKey: String?,
        mode: FeedSort,
        filters: Set<MediaFilter>,
        nowMillis: Long,
    ): Boolean {
        if (snapshot == null || snapshot.tweets.isEmpty()) return false
        val expectedAccount = accountKey?.trim().takeUnless { it.isNullOrEmpty() } ?: "logged-out"
        if (snapshot.accountKey != expectedAccount) return false
        if (snapshot.mode != mode || snapshot.filters != filters) return false
        val age = nowMillis - snapshot.savedAtMillis
        if (age < 0 || age > MAX_AGE_MILLIS) return false
        return snapshot.tweets.all { it.id.isNotBlank() }
    }

    /** First occurrence wins, order kept, bounded for storage and cold-start decode. */
    fun sanitize(tweets: List<Tweet>): List<Tweet> =
        FeedModePolicy.dedupeById(tweets.filter { it.id.isNotBlank() }).take(MAX_ITEMS)

    fun create(
        accountKey: String?,
        mode: FeedSort,
        filters: Set<MediaFilter>,
        cursorBottom: String?,
        tweets: List<Tweet>,
        nowMillis: Long,
    ): FeedSnapshot = FeedSnapshot(
        accountKey = accountKey?.trim().takeUnless { it.isNullOrEmpty() } ?: "logged-out",
        mode = mode,
        filters = filters,
        savedAtMillis = nowMillis,
        cursorBottom = cursorBottom?.takeIf { it.isNotBlank() },
        tweets = sanitize(tweets),
    )

    /**
     * Fresh X-native posts after the protected snapshot head. The post being
     * watched (and the next one) stay put; everything after them is X's new
     * order, with duplicates dropped.
     */
    fun mergeFresh(
        current: List<Tweet>,
        fresh: List<Tweet>,
        protectedIndex: Int,
        resetHead: Boolean = false,
    ): List<Tweet> = FeedModePolicy.mergeXNativeRefresh(
        current = current,
        fresh = fresh,
        protectedIndex = protectedIndex,
        resetHead = resetHead,
    )

    /** JSON payload for the auxiliary snapshot table. Trims from the tail to stay bounded. */
    fun encode(snapshot: FeedSnapshot): String {
        var tweets = sanitize(snapshot.tweets)
        while (true) {
            val payload = buildJsonObject {
                put("version", VERSION)
                put("accountKey", snapshot.accountKey)
                put("mode", snapshot.mode.name)
                put("filters", filterKey(snapshot.filters))
                put("savedAtMillis", snapshot.savedAtMillis)
                if (snapshot.cursorBottom == null) put("cursorBottom", JsonNull)
                else put("cursorBottom", snapshot.cursorBottom)
                put("tweets", buildJsonArray { tweets.forEach { add(encodeTweet(it)) } })
            }.toString()
            if (payload.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES || tweets.size <= 1) {
                return payload
            }
            tweets = tweets.dropLast(maxOf(1, tweets.size / 4))
        }
    }

    /** Null for corrupt, future-version or oversized payloads; callers then start from skeleton. */
    fun decode(payload: String?): FeedSnapshot? {
        if (payload.isNullOrBlank()) return null
        if (payload.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) return null
        return try {
            val root = Json.parseToJsonElement(payload).jsonObject
            if (root.int("version") != VERSION) return null
            val accountKey = root.string("accountKey")?.takeIf { it.isNotBlank() } ?: return null
            val mode = FeedSort.entries.firstOrNull { it.name == root.string("mode") } ?: return null
            val filters = parseFilters(root.string("filters")) ?: return null
            val savedAt = root.long("savedAtMillis") ?: return null
            val tweets = (root["tweets"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(::decodeTweet) }
                .orEmpty()
            val clean = sanitize(tweets)
            if (clean.isEmpty()) return null
            FeedSnapshot(
                accountKey = accountKey,
                mode = mode,
                filters = filters,
                savedAtMillis = savedAt,
                cursorBottom = root.string("cursorBottom")?.takeIf { it.isNotBlank() },
                tweets = clean,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeTweet(tweet: Tweet): JsonObject = buildJsonObject {
        put("id", tweet.id)
        put("text", tweet.text)
        put("userHandle", tweet.userHandle)
        putNullable("userAvatarUrl", tweet.userAvatarUrl)
        putNullable("mediaKey", tweet.mediaKey)
        put("mediaUrls", buildJsonArray { tweet.mediaUrls.forEach { add(JsonPrimitive(it)) } })
        putNullable("thumbnailUrl", tweet.thumbnailUrl)
        put("isVideo", tweet.isVideo)
        putNullable("createdAtMillis", tweet.createdAtMillis)
        putNullable("source", tweet.source)
        put("isLiked", tweet.isLiked)
        put("favoriteCount", tweet.favoriteCount)
        put("replyCount", tweet.replyCount)
        put("retweetCount", tweet.retweetCount)
        put("isRetweeted", tweet.isRetweeted)
        put("viewCount", tweet.viewCount)
        put("isBookmarked", tweet.isBookmarked)
        putNullable("lang", tweet.lang)
        putNullable("hlsUrl", tweet.hlsUrl)
        putNullable("authorFollowing", tweet.authorFollowing)
    }

    private fun decodeTweet(obj: JsonObject): Tweet? {
        val id = obj.string("id")?.takeIf { it.isNotBlank() } ?: return null
        return Tweet(
            id = id,
            text = obj.string("text").orEmpty(),
            userHandle = obj.string("userHandle").orEmpty(),
            userAvatarUrl = obj.string("userAvatarUrl"),
            mediaKey = obj.string("mediaKey"),
            mediaUrls = (obj["mediaUrls"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty(),
            thumbnailUrl = obj.string("thumbnailUrl"),
            isVideo = obj.boolean("isVideo") ?: false,
            createdAtMillis = obj.long("createdAtMillis"),
            source = obj.string("source"),
            isLiked = obj.boolean("isLiked") ?: false,
            favoriteCount = obj.int("favoriteCount") ?: 0,
            replyCount = obj.int("replyCount") ?: 0,
            retweetCount = obj.int("retweetCount") ?: 0,
            isRetweeted = obj.boolean("isRetweeted") ?: false,
            viewCount = obj.int("viewCount") ?: 0,
            isBookmarked = obj.boolean("isBookmarked") ?: false,
            lang = obj.string("lang"),
            hlsUrl = obj.string("hlsUrl"),
            authorFollowing = obj.boolean("authorFollowing"),
        )
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putNullable(name: String, value: String?) {
        if (value == null) put(name, JsonNull) else put(name, value)
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putNullable(name: String, value: Long?) {
        if (value == null) put(name, JsonNull) else put(name, value)
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putNullable(name: String, value: Boolean?) {
        if (value == null) put(name, JsonNull) else put(name, value)
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull

    private fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(name: String): Long? =
        (this[name] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.boolean(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.booleanOrNull
}

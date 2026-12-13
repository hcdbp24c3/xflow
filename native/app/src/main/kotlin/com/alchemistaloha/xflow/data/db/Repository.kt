package com.alchemistaloha.xflow.data.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.alchemistaloha.xflow.AppGraph
import com.alchemistaloha.xflow.core.account.AccountLogic
import com.alchemistaloha.xflow.core.db.BookmarkFields
import com.alchemistaloha.xflow.core.db.RepositorySql
import com.alchemistaloha.xflow.core.db.tableAccounts
import com.alchemistaloha.xflow.core.db.tableCachedMedia
import com.alchemistaloha.xflow.core.db.tableHashtags
import com.alchemistaloha.xflow.core.db.tableSubscriptions
import com.alchemistaloha.xflow.core.model.Account
import com.alchemistaloha.xflow.core.model.MediaFilter
import com.alchemistaloha.xflow.core.model.Subscription
import com.alchemistaloha.xflow.core.model.Tweet
import com.alchemistaloha.xflow.core.feed.FeedSnapshot
import com.alchemistaloha.xflow.core.feed.FeedSnapshotLogic
import com.alchemistaloha.xflow.core.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app's SQLite store. It opens the very file the Flutter app (sqflite)
 * created, `databases/xflow.db`, at the same version with the same schema and
 * upgrade steps, so an existing database is used as it is. Nothing here ever
 * deletes or recreates the file: if it cannot be opened the error is logged
 * and rethrown.
 */
object Repository {
    private val lock = Any()
    private var helper: DbHelper? = null

    /**
     * The open database (Dart `Repository.database`). Opening can block on
     * disk the first time; prefer the suspend methods, or [open] at startup.
     */
    val database: SQLiteDatabase
        get() = synchronized(lock) {
            val h = helper ?: DbHelper(AppGraph.appContext).also { helper = it }
            try {
                h.writableDatabase
            } catch (e: Exception) {
                AppLogger.log("XFLOW: Could not open database ${RepositorySql.DATABASE_NAME}: $e")
                throw e
            }
        }

    /** Opens (and if needed creates or upgrades) the database off the main thread. */
    suspend fun open() {
        io { database }
    }

    private class DbHelper(context: Context) : SQLiteOpenHelper(
        context.applicationContext,
        RepositorySql.DATABASE_NAME,
        null,
        RepositorySql.DATABASE_VERSION,
        // The platform default handler deletes a database it believes is
        // corrupt. Never do that with the user's data: only report it.
        DatabaseErrorHandler { db ->
            AppLogger.log("XFLOW: SQLite reported corruption in ${db.path}; the file is left untouched")
        },
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            for (sql in RepositorySql.createStatements) db.execSQL(sql)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            for (sql in RepositorySql.upgradeStatements(oldVersion)) db.execSQL(sql)
        }

        // onDowngrade is not overridden: the platform default throws, which
        // leaves a database written by a newer version untouched.
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private inline fun <T> SQLiteDatabase.inTransaction(block: () -> T): T {
        beginTransaction()
        try {
            val result = block()
            setTransactionSuccessful()
            return result
        } finally {
            endTransaction()
        }
    }

    // ---- hashtags ----------------------------------------------------------

    suspend fun addHashtag(tag: String) = io {
        val values = ContentValues().apply {
            put("tag", tag)
            put("added_at", System.currentTimeMillis())
        }
        database.insertWithOnConflict(tableHashtags, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    suspend fun getHashtags(): List<String> = io {
        database.query(tableHashtags, null, null, null, null, null, "added_at DESC").use { c ->
            val out = ArrayList<String>(c.count)
            val tagIdx = c.getColumnIndexOrThrow("tag")
            while (c.moveToNext()) out.add(c.getString(tagIdx))
            out
        }
    }

    suspend fun deleteHashtag(tag: String) = io {
        database.delete(tableHashtags, "tag = ?", arrayOf(tag))
        Unit
    }

    // ---- accounts ----------------------------------------------------------
    // The accounts table is Flutter's (schema v10, untouched). Which account
    // is active is kept in preferences by AccountStore; subscription
    // ownership lives in auxiliary tables below, also outside the v10 schema.

    private const val tableAccountSubscriptions = "account_subscriptions"
    private const val tableAccountSync = "account_subscription_sync"

    @Volatile private var accountTablesReady = false

    private fun accountTables(db: SQLiteDatabase): Boolean {
        if (accountTablesReady) return true
        return try {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $tableAccountSubscriptions (" +
                    "account_key TEXT NOT NULL, subscription_id TEXT NOT NULL, " +
                    "updated_at INTEGER NOT NULL, PRIMARY KEY (account_key, subscription_id))",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_account_subscriptions_sub " +
                    "ON $tableAccountSubscriptions (subscription_id)",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $tableAccountSync (" +
                    "account_key TEXT PRIMARY KEY, last_synced_at INTEGER, " +
                    "last_attempt_at INTEGER, last_error TEXT)",
            )
            accountTablesReady = true
            true
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Could not create account tables: $e")
            false
        }
    }

    /** Stores [account], replacing any row for the same rest id or handle. Returns the stored row. */
    suspend fun insertAccount(account: Account): Account = io {
        val db = database
        val normalized = AccountLogic.mergeLogin(emptyList(), account).second
        db.inTransaction {
            if (normalized.restId.isNotBlank()) {
                db.delete(tableAccounts, "rest_id = ?", arrayOf(normalized.restId))
            }
            db.delete(
                tableAccounts,
                "LOWER(REPLACE(screen_name, '@', '')) = ?",
                arrayOf(AccountLogic.normalizeHandle(normalized.screenName)),
            )
            val values = ContentValues().apply {
                put("id", normalized.id)
                put("screen_name", normalized.screenName)
                put("rest_id", normalized.restId)
                put("auth_header", normalized.authHeader)
            }
            db.insertWithOnConflict(tableAccounts, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
        normalized
    }

    suspend fun getAccounts(): List<Account> = io {
        database.query(tableAccounts, null, null, null, null, null, null).use { c ->
            val out = ArrayList<Account>(c.count)
            while (c.moveToNext()) {
                out.add(
                    Account(
                        id = c.string("id") ?: "",
                        screenName = c.string("screen_name") ?: "",
                        restId = c.string("rest_id") ?: "",
                        authHeader = c.string("auth_header") ?: "",
                    )
                )
            }
            out
        }
    }

    /**
     * Removes one account and its subscription ownership mapping. The
     * subscription rows themselves stay: another account may follow the
     * same people, and the rows are shared.
     */
    suspend fun deleteAccount(account: Account) = io {
        val db = database
        db.inTransaction {
            if (account.restId.isNotBlank()) {
                db.delete(tableAccounts, "rest_id = ?", arrayOf(account.restId))
            }
            db.delete(
                tableAccounts,
                "LOWER(REPLACE(screen_name, '@', '')) = ?",
                arrayOf(AccountLogic.normalizeHandle(account.screenName)),
            )
            if (account.id.isNotBlank()) {
                db.delete(tableAccounts, "id = ?", arrayOf(account.id))
            }
            if (accountTables(db)) {
                val owner = AccountLogic.ownerKey(account)
                db.delete(tableAccountSubscriptions, "account_key = ?", arrayOf(owner))
                db.delete(tableAccountSync, "account_key = ?", arrayOf(owner))
            }
            if (snapshotTable(db)) {
                db.delete(tableFeedSnapshots, "account_key = ?", arrayOf(AccountLogic.ownerKey(account)))
            }
        }
        Unit
    }

    /** Removes every stored account. Not used by the UI any more; kept for completeness. */
    suspend fun deleteAllAccounts() = io {
        val db = database
        db.inTransaction {
            db.delete(tableAccounts, null, null)
            if (accountTables(db)) {
                db.delete(tableAccountSubscriptions, null, null)
                db.delete(tableAccountSync, null, null)
            }
            if (snapshotTable(db)) db.delete(tableFeedSnapshots, null, null)
        }
        Unit
    }

    // ---- subscriptions -----------------------------------------------------
    // Rows in the Flutter subscriptions table are shared; who follows whom
    // is the account_subscriptions mapping. Rows with no mapping are legacy
    // (pre-ownership) or imported while logged out.

    private fun Subscription.toValues() = ContentValues().apply {
        put("id", id)
        put("screen_name", screenName)
        put("name", name)
        put("profile_image_url", profileImageUrl)
        put("description", description)
        put("followers_count", followersCount)
        put("following_count", followingCount)
    }

    private fun Cursor.readSubscription(): Subscription = Subscription(
        id = string("id") ?: "",
        screenName = string("screen_name") ?: "",
        name = string("name") ?: "",
        profileImageUrl = string("profile_image_url"),
        description = string("description"),
        followersCount = intOrNull("followers_count"),
        followingCount = intOrNull("following_count"),
    )

    private fun upsertSubscriptions(db: SQLiteDatabase, subs: List<Subscription>) {
        for (sub in subs) {
            db.insertWithOnConflict(tableSubscriptions, null, sub.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    suspend fun insertSubscription(sub: Subscription) = io {
        database.insertWithOnConflict(tableSubscriptions, null, sub.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    suspend fun insertSubscriptions(subs: List<Subscription>) = io {
        val db = database
        db.inTransaction { upsertSubscriptions(db, subs) }
    }

    /** Every subscription row, whoever owns it. Prefer [getSubscriptionsForAccount]. */
    suspend fun getSubscriptions(): List<Subscription> = io {
        database.query(tableSubscriptions, null, null, null, null, null, null).use { c ->
            val out = ArrayList<Subscription>(c.count)
            while (c.moveToNext()) out.add(c.readSubscription())
            out
        }
    }

    /** The subscriptions owned by [ownerKey] (see AccountLogic.ownerKey). */
    suspend fun getSubscriptionsForAccount(ownerKey: String): List<Subscription> = io {
        val db = database
        if (!accountTables(db)) return@io emptyList()
        db.rawQuery(
            "SELECT s.* FROM $tableSubscriptions s " +
                "INNER JOIN $tableAccountSubscriptions m ON m.subscription_id = s.id " +
                "WHERE m.account_key = ?",
            arrayOf(ownerKey),
        ).use { c ->
            val out = ArrayList<Subscription>(c.count)
            while (c.moveToNext()) out.add(c.readSubscription())
            out
        }
    }

    /**
     * Gives unowned legacy subscriptions to [account] when no ownership
     * mapping exists yet, so upgrading does not lose the old list. No-op
     * once any account has its own list.
     */
    suspend fun assignLegacySubscriptions(account: Account) = io {
        val db = database
        if (!accountTables(db)) return@io
        val mappings = db.rawQuery("SELECT COUNT(*) FROM $tableAccountSubscriptions", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
        if (mappings > 0) return@io
        val legacyIds = db.query(tableSubscriptions, arrayOf("id"), null, null, null, null, null).use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) c.string("id")?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            out
        }
        if (legacyIds.isEmpty()) return@io
        val owner = AccountLogic.ownerKey(account)
        val now = System.currentTimeMillis()
        db.inTransaction {
            for (id in legacyIds) {
                val values = ContentValues().apply {
                    put("account_key", owner)
                    put("subscription_id", id)
                    put("updated_at", now)
                }
                db.insertWithOnConflict(
                    tableAccountSubscriptions, null, values, SQLiteDatabase.CONFLICT_IGNORE,
                )
            }
        }
        AppLogger.log("XFLOW: Assigned ${legacyIds.size} legacy subscriptions to the first account")
    }

    /** Replaces [ownerKey]'s following list with [subs]; other accounts are untouched. */
    suspend fun replaceSubscriptionsForAccount(ownerKey: String, subs: List<Subscription>) = io {
        val db = database
        val deduped = AccountLogic.dedupeSubscriptions(subs)
        db.inTransaction {
            upsertSubscriptions(db, deduped)
            if (accountTables(db)) {
                db.delete(tableAccountSubscriptions, "account_key = ?", arrayOf(ownerKey))
                val now = System.currentTimeMillis()
                for (sub in deduped) {
                    if (sub.id.isBlank()) continue
                    val values = ContentValues().apply {
                        put("account_key", ownerKey)
                        put("subscription_id", sub.id)
                        put("updated_at", now)
                    }
                    db.insertWithOnConflict(
                        tableAccountSubscriptions, null, values, SQLiteDatabase.CONFLICT_IGNORE,
                    )
                }
            }
        }
        Unit
    }

    /** Adds [subs] to [ownerKey]'s list without removing what is already there (imports). */
    suspend fun addSubscriptionsForAccount(ownerKey: String, subs: List<Subscription>) = io {
        val db = database
        val deduped = AccountLogic.dedupeSubscriptions(subs)
        db.inTransaction {
            upsertSubscriptions(db, deduped)
            if (accountTables(db)) {
                val now = System.currentTimeMillis()
                for (sub in deduped) {
                    if (sub.id.isBlank()) continue
                    val values = ContentValues().apply {
                        put("account_key", ownerKey)
                        put("subscription_id", sub.id)
                        put("updated_at", now)
                    }
                    db.insertWithOnConflict(
                        tableAccountSubscriptions, null, values, SQLiteDatabase.CONFLICT_IGNORE,
                    )
                }
            }
        }
        Unit
    }

    /** Follows [sub] for [ownerKey] only. */
    suspend fun addSubscriptionForAccount(ownerKey: String, sub: Subscription) =
        addSubscriptionsForAccount(ownerKey, listOf(sub))

    /** Unfollows [screenName] for [ownerKey] only; the shared row stays. */
    suspend fun removeSubscriptionForAccount(ownerKey: String, screenName: String) = io {
        val db = database
        if (!accountTables(db)) return@io
        db.execSQL(
            "DELETE FROM $tableAccountSubscriptions WHERE account_key = ? AND subscription_id IN " +
                "(SELECT id FROM $tableSubscriptions WHERE LOWER(REPLACE(screen_name, '@', '')) = ?)",
            arrayOf(ownerKey, AccountLogic.normalizeHandle(screenName)),
        )
        Unit
    }

    /** Clears [ownerKey]'s list only. Shared rows and other accounts stay. */
    suspend fun clearSubscriptionsForAccount(ownerKey: String) = io {
        val db = database
        if (accountTables(db)) {
            db.delete(tableAccountSubscriptions, "account_key = ?", arrayOf(ownerKey))
        }
        Unit
    }

    /** Following-sync bookkeeping for one account: last success / attempt / error. */
    data class SubscriptionSyncState(
        val lastSyncedAtMillis: Long? = null,
        val lastAttemptAtMillis: Long? = null,
        val lastError: String? = null,
    )

    suspend fun getSubscriptionSyncState(ownerKey: String): SubscriptionSyncState = io {
        val db = database
        if (!accountTables(db)) return@io SubscriptionSyncState()
        db.query(
            tableAccountSync, null, "account_key = ?", arrayOf(ownerKey), null, null, null,
        ).use { c ->
            if (!c.moveToFirst()) {
                SubscriptionSyncState()
            } else {
                SubscriptionSyncState(
                    lastSyncedAtMillis = c.longOrNull("last_synced_at"),
                    lastAttemptAtMillis = c.longOrNull("last_attempt_at"),
                    lastError = c.string("last_error"),
                )
            }
        }
    }

    suspend fun putSubscriptionSyncState(ownerKey: String, state: SubscriptionSyncState) = io {
        val db = database
        if (!accountTables(db)) return@io
        val values = ContentValues().apply {
            put("account_key", ownerKey)
            put("last_synced_at", state.lastSyncedAtMillis)
            put("last_attempt_at", state.lastAttemptAtMillis)
            put("last_error", state.lastError)
        }
        db.insertWithOnConflict(tableAccountSync, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    suspend fun clearSubscriptions() = io {
        val db = database
        db.inTransaction {
            db.delete(tableSubscriptions, null, null)
            if (accountTables(db)) db.delete(tableAccountSubscriptions, null, null)
        }
        Unit
    }

    /** Removes one subscription row by id, and every ownership mapping of it. */
    suspend fun deleteSubscription(id: String) = io {
        val db = database
        db.inTransaction {
            db.delete(tableSubscriptions, "id = ?", arrayOf(id))
            if (accountTables(db)) {
                db.delete(tableAccountSubscriptions, "subscription_id = ?", arrayOf(id))
            }
        }
        Unit
    }

    /** Removes subscription rows with this screen name, and their mappings. */
    suspend fun deleteSubscriptionByScreenName(screenName: String) = io {
        val db = database
        db.inTransaction {
            if (accountTables(db)) {
                db.execSQL(
                    "DELETE FROM $tableAccountSubscriptions WHERE subscription_id IN " +
                        "(SELECT id FROM $tableSubscriptions WHERE LOWER(REPLACE(screen_name, '@', '')) = ?)",
                    arrayOf(AccountLogic.normalizeHandle(screenName)),
                )
            }
            db.delete(
                tableSubscriptions,
                "LOWER(REPLACE(screen_name, '@', '')) = ?",
                arrayOf(AccountLogic.normalizeHandle(screenName)),
            )
        }
        Unit
    }


    // ---- feed snapshots ----------------------------------------------------
    // Last shown feed per account + mode + filters, in an auxiliary table so
    // the Flutter v10 schema is untouched. This is not the subscription
    // cache: X-native snapshots contain only that X timeline's own posts.

    private const val tableFeedSnapshots = "feed_snapshots"

    @Volatile private var snapshotReady = false

    private fun snapshotTable(db: SQLiteDatabase): Boolean {
        if (snapshotReady) return true
        return try {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $tableFeedSnapshots (" +
                    "snapshot_key TEXT PRIMARY KEY, account_key TEXT NOT NULL, " +
                    "mode TEXT NOT NULL, filters TEXT NOT NULL, saved_at INTEGER NOT NULL, " +
                    "cursor_bottom TEXT, payload TEXT NOT NULL)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_feed_snapshots_account " +
                    "ON $tableFeedSnapshots (account_key)",
            )
            snapshotReady = true
            true
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Could not create $tableFeedSnapshots: $e")
            false
        }
    }

    /** The stored snapshot for [key], or null when absent/corrupt. */
    suspend fun getFeedSnapshot(key: String): FeedSnapshot? = io {
        val db = database
        if (!snapshotTable(db)) return@io null
        try {
            db.query(
                tableFeedSnapshots, arrayOf("payload"), "snapshot_key = ?", arrayOf(key),
                null, null, null, "1",
            ).use { c ->
                if (!c.moveToFirst() || c.isNull(0)) null
                else FeedSnapshotLogic.decode(c.getString(0))
            }
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Could not read feed snapshot: $e")
            null
        }
    }

    /** Stores [snapshot], replacing the previous one for the same account/mode/filters. */
    suspend fun putFeedSnapshot(snapshot: FeedSnapshot) = io {
        if (snapshot.tweets.isEmpty()) return@io
        val db = database
        if (!snapshotTable(db)) return@io
        try {
            val key = FeedSnapshotLogic.key(snapshot.accountKey, snapshot.mode, snapshot.filters)
            val values = ContentValues().apply {
                put("snapshot_key", key)
                put("account_key", snapshot.accountKey)
                put("mode", snapshot.mode.name)
                put("filters", FeedSnapshotLogic.filterKey(snapshot.filters))
                put("saved_at", snapshot.savedAtMillis)
                put("cursor_bottom", snapshot.cursorBottom)
                put("payload", FeedSnapshotLogic.encode(snapshot))
            }
            db.insertWithOnConflict(tableFeedSnapshots, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            // Keep the table bounded even across many accounts/modes/filter sets.
            db.delete(
                tableFeedSnapshots,
                "saved_at < ?",
                arrayOf((snapshot.savedAtMillis - FeedSnapshotLogic.MAX_AGE_MILLIS).toString()),
            )
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Could not save feed snapshot: $e")
        }
        Unit
    }

    /** Drops every snapshot belonging to [accountKey]. */
    suspend fun deleteFeedSnapshotsForAccount(accountKey: String) = io {
        val db = database
        if (snapshotTable(db)) {
            db.delete(tableFeedSnapshots, "account_key = ?", arrayOf(accountKey))
        }
        Unit
    }

    // ---- post extras -------------------------------------------------------
    // The language and the HLS playlist of a post. The cached media table keeps the layout
    // the Flutter app gave it, so these live in a table of their own that Flutter never reads.

    private const val tableTweetExtras = "tweet_extras"

    @Volatile private var extrasReady = false

    private fun extrasTable(db: SQLiteDatabase): Boolean {
        if (extrasReady) return true
        return try {
            db.execSQL("CREATE TABLE IF NOT EXISTS $tableTweetExtras (id TEXT PRIMARY KEY, lang TEXT, hls_url TEXT)")
            extrasReady = true
            true
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Could not create $tableTweetExtras: $e")
            false
        }
    }

    private fun saveExtras(db: SQLiteDatabase, tweets: List<Tweet>) {
        val withExtras = tweets.filter { it.lang != null || it.hlsUrl != null }
        if (withExtras.isEmpty() || !extrasTable(db)) return
        try {
            db.inTransaction {
                for (tweet in withExtras) {
                    val values = ContentValues().apply {
                        put("id", tweet.id)
                        put("lang", tweet.lang)
                        put("hls_url", tweet.hlsUrl)
                    }
                    db.insertWithOnConflict(tableTweetExtras, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Could not save post extras: $e")
        }
    }

    /** Language and playlist of a post seen before: `lang to hlsUrl`, or null when nothing is stored. */
    suspend fun getTweetExtras(id: String): Pair<String?, String?>? = io {
        val db = database
        if (!extrasTable(db)) return@io null
        try {
            db.rawQuery("SELECT lang, hls_url FROM $tableTweetExtras WHERE id = ?", arrayOf(id)).use { c ->
                if (c.moveToFirst()) {
                    (if (c.isNull(0)) null else c.getString(0)) to (if (c.isNull(1)) null else c.getString(1))
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Could not read post extras: $e")
            null
        }
    }

    /** Keeps the extras of a post that was looked up on its own (it may not be in the cache). */
    suspend fun saveTweetExtras(tweet: Tweet) = io { saveExtras(database, listOf(tweet)) }

    /** Keeps only lang/HLS extras, without putting the posts in the subscription media cache. */
    suspend fun saveTweetExtras(tweets: List<Tweet>) = io { saveExtras(database, tweets) }

    // ---- cached media ------------------------------------------------------

    suspend fun insertCachedMedia(tweets: List<Tweet>) = io {
        val db = database
        saveExtras(db, tweets)
        db.inTransaction {
            for (tweet in tweets) {
                val values = ContentValues().apply {
                    put("id", tweet.id)
                    put("text", tweet.text)
                    put("user_handle", tweet.userHandle)
                    put("user_avatar_url", tweet.userAvatarUrl)
                    put("media_key", tweet.mediaKey)
                    put("media_urls", RepositorySql.encodeMediaUrls(tweet.mediaUrls))
                    put("thumbnail_url", tweet.thumbnailUrl)
                    put("is_video", if (tweet.isVideo) 1 else 0)
                    put("created_at", tweet.createdAtMillis)
                    put("favorite_count", tweet.favoriteCount)
                    put("reply_count", tweet.replyCount)
                    put("retweet_count", tweet.retweetCount)
                    put("view_count", tweet.viewCount)
                }
                // Don't overwrite play counts if already exists
                db.insertWithOnConflict(tableCachedMedia, null, values, SQLiteDatabase.CONFLICT_IGNORE)
            }
        }

        // Update stats for existing tweets (ignore doesn't update existing rows)
        for (tweet in tweets) {
            if (tweet.favoriteCount > 0 ||
                tweet.replyCount > 0 ||
                tweet.retweetCount > 0 ||
                tweet.viewCount > 0
            ) {
                val values = ContentValues().apply {
                    put("favorite_count", tweet.favoriteCount)
                    put("reply_count", tweet.replyCount)
                    put("retweet_count", tweet.retweetCount)
                    put("view_count", tweet.viewCount)
                }
                db.update(tableCachedMedia, values, "id = ?", arrayOf(tweet.id))
            }
        }
    }

    suspend fun getUnplayedCachedMedia(limit: Int, filters: Set<MediaFilter>? = null): List<Tweet> = io {
        unplayedCachedMedia(limit, filters)
    }

    private fun unplayedCachedMedia(
        limit: Int,
        filters: Set<MediaFilter>?,
        allowedHandles: Set<String>? = null,
    ): List<Tweet> {
        // Use a subquery to exclude any tweets whose media_key has been played elsewhere.
        // With an author allow-list (the active account's following) read a
        // wider window, then keep only those authors: another account's
        // cached posts must not leak into this account's Subs feed.
        val fetchLimit = if (allowedHandles == null) limit * 2 else maxOf(limit * 20, 1000)
        val queried = queryTweets(
            where = RepositorySql.unplayedWhereClause(filters),
            whereArgs = emptyArray(),
            orderBy = RepositorySql.ORDER_BY_SUGGESTED,
            limit = fetchLimit,
        )
        val results = filterByHandles(queried, allowedHandles)
        if (results.isEmpty()) return emptyList()

        val taken = results.shuffled().take(limit)
        markSuggested(taken.map { it.id })
        return taken
    }

    private fun filterByHandles(tweets: List<Tweet>, allowedHandles: Set<String>?): List<Tweet> {
        if (allowedHandles == null) return tweets
        if (allowedHandles.isEmpty()) return emptyList()
        return tweets.filter { AccountLogic.normalizeHandle(it.userHandle) in allowedHandles }
    }

    suspend fun getCachedMediaCandidates(
        limit: Int,
        avoidWatchedContent: Boolean,
        filters: Set<MediaFilter>? = null,
        allowedHandles: Set<String>? = null,
    ): List<Tweet> = io {
        if (avoidWatchedContent) {
            return@io unplayedCachedMedia(limit, filters, allowedHandles)
        }

        val whereClause = RepositorySql.candidatesWhereClause(filters)
        val fetchLimit = if (allowedHandles == null) limit * 2 else maxOf(limit * 20, 1000)
        val queried = queryTweets(
            where = whereClause,
            whereArgs = if (whereClause != null) emptyArray() else null,
            orderBy = RepositorySql.ORDER_BY_SUGGESTED,
            limit = fetchLimit, // Fetch more to allow for shuffling / author filtering
        )
        val results = filterByHandles(queried, allowedHandles)

        val taken = results.shuffled().take(limit)
        // Mark these as suggested so they go to the back of the queue
        if (taken.isNotEmpty()) {
            markSuggested(taken.map { it.id })
        }
        taken
    }

    suspend fun markAsSuggested(ids: List<String>) = io { markSuggested(ids) }

    private fun markSuggested(ids: List<String>) {
        val db = database
        val now = System.currentTimeMillis()
        db.inTransaction {
            for (id in ids) {
                val values = ContentValues().apply { put("last_suggested_at", now) }
                db.update(tableCachedMedia, values, "id = ?", arrayOf(id))
            }
        }
    }

    suspend fun getPlayedCountsByUser(): Map<String, Int> = io {
        database.rawQuery(RepositorySql.PLAYED_COUNTS_BY_USER_SQL, null).use { c ->
            val out = LinkedHashMap<String, Int>()
            val handleIdx = c.getColumnIndexOrThrow("normalized_handle")
            val totalIdx = c.getColumnIndexOrThrow("total_played")
            while (c.moveToNext()) {
                val handle = if (c.isNull(handleIdx)) null else c.getString(handleIdx)
                if (handle == null || handle.isEmpty()) continue
                out[handle] = if (c.isNull(totalIdx)) 0 else c.getInt(totalIdx)
            }
            out
        }
    }

    suspend fun getUserCachedMedia(userHandle: String, limit: Int, filters: Set<MediaFilter>? = null): List<Tweet> =
        io {
            queryTweets(
                where = RepositorySql.userMediaWhereClause(filters),
                whereArgs = arrayOf(RepositorySql.userMediaHandleArg(userHandle)),
                orderBy = RepositorySql.ORDER_BY_CREATED_DESC,
                limit = limit,
            )
        }

    suspend fun getHashtagCachedMedia(hashtag: String, limit: Int, filters: Set<MediaFilter>? = null): List<Tweet> =
        io {
            queryTweets(
                where = RepositorySql.hashtagWhereClause(filters),
                whereArgs = arrayOf(RepositorySql.hashtagLikeArg(hashtag)),
                orderBy = RepositorySql.ORDER_BY_CREATED_DESC,
                limit = limit,
            )
        }

    suspend fun markMediaAsPlayed(id: String) = io {
        database.execSQL(
            RepositorySql.MARK_MEDIA_AS_PLAYED_SQL,
            arrayOf<Any>(System.currentTimeMillis(), id),
        )
    }

    suspend fun getMediaPlayedCount(id: String): Int = io {
        database.query(tableCachedMedia, arrayOf("played_count"), "id = ?", arrayOf(id), null, null, null).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0
        }
    }

    suspend fun getUserPlayedCount(userHandle: String): Int = io {
        val normalized = RepositorySql.playedCountHandleArg(userHandle)
        database.rawQuery(RepositorySql.USER_PLAYED_COUNT_SQL, arrayOf(normalized)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0
        }
    }

    suspend fun getCachedMediaCount(): Int = io { cachedMediaCount(database) }

    private fun cachedMediaCount(db: SQLiteDatabase): Int =
        db.rawQuery(RepositorySql.CACHED_MEDIA_COUNT_SQL, null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    suspend fun pruneCachedMedia(threshold: Int = 5000) = io {
        val db = database

        // 1. Delete by age: Remove anything older than 7 days
        val sevenDaysAgo = RepositorySql.pruneCutoffMillis(System.currentTimeMillis())
        db.delete(tableCachedMedia, RepositorySql.PRUNE_BY_AGE_WHERE, arrayOf(sevenDaysAgo.toString()))

        // 2. Delete by count: If still over threshold, delete oldest watched items
        val count = cachedMediaCount(db)
        val deleteCount = RepositorySql.pruneDeleteCount(count, threshold)
        if (deleteCount > 0) {
            db.execSQL(RepositorySql.PRUNE_OLDEST_SQL, arrayOf<Any>(deleteCount))
        }

        // Extras of posts that are gone from the cache and are not bookmarked.
        if (extrasTable(db)) {
            try {
                db.execSQL(
                    "DELETE FROM $tableTweetExtras WHERE id NOT IN (SELECT id FROM $tableCachedMedia) " +
                        "AND id NOT IN (SELECT ${BookmarkFields.tweetId} FROM ${BookmarkFields.tableBookmarks})",
                )
            } catch (e: Exception) {
                AppLogger.log("XFLOW: Could not prune post extras: $e")
            }
        }
    }

    suspend fun purgeSeenMetadata() = io {
        database.delete(tableCachedMedia, RepositorySql.PURGE_SEEN_WHERE, null)
        Unit
    }

    // ---- bookmarks ---------------------------------------------------------

    suspend fun insertBookmark(tweet: Tweet) = io {
        val values = ContentValues().apply {
            put(BookmarkFields.tweetId, tweet.id)
            put(BookmarkFields.savedAt, System.currentTimeMillis())
        }
        database.insertWithOnConflict(BookmarkFields.tableBookmarks, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    suspend fun removeBookmark(tweetId: String) = io {
        database.delete(BookmarkFields.tableBookmarks, "${BookmarkFields.tweetId} = ?", arrayOf(tweetId))
        Unit
    }

    suspend fun isBookmarked(tweetId: String): Boolean = io {
        database.query(
            BookmarkFields.tableBookmarks,
            arrayOf(BookmarkFields.tweetId),
            "${BookmarkFields.tweetId} = ?",
            arrayOf(tweetId),
            null,
            null,
            null,
            "1",
        ).use { c -> c.count > 0 }
    }

    suspend fun getBookmarks(): List<Tweet> = io {
        database.rawQuery(RepositorySql.BOOKMARKS_SQL, null).use { c -> c.readTweets(isBookmarked = true) }
    }

    suspend fun close() = io {
        synchronized(lock) {
            helper?.close()
            helper = null
        }
    }

    // ---- row mapping -------------------------------------------------------

    private fun queryTweets(where: String?, whereArgs: Array<String>?, orderBy: String, limit: Int): List<Tweet> =
        database.query(tableCachedMedia, null, where, whereArgs, null, null, orderBy, limit.toString())
            .use { c -> c.readTweets(isBookmarked = false) }

    private fun Cursor.string(column: String): String? {
        val idx = getColumnIndex(column)
        return if (idx < 0 || isNull(idx)) null else getString(idx)
    }

    private fun Cursor.intOrNull(column: String): Int? {
        val idx = getColumnIndex(column)
        return if (idx < 0 || isNull(idx)) null else getInt(idx)
    }

    private fun Cursor.longOrNull(column: String): Long? {
        val idx = getColumnIndex(column)
        return if (idx < 0 || isNull(idx)) null else getLong(idx)
    }

    /**
     * Reads `cached_media` rows in the formats the Flutter app wrote:
     * `media_urls` a JSON array, `is_video` 0/1, `created_at` epoch millis.
     * isBookmarked is only set by the bookmarks query; the other queries do
     * not restore it.
     */
    private fun Cursor.readTweets(isBookmarked: Boolean): List<Tweet> {
        val out = ArrayList<Tweet>(count)
        while (moveToNext()) {
            out.add(
                Tweet(
                    id = string("id") ?: continue,
                    text = string("text") ?: "",
                    userHandle = string("user_handle") ?: "",
                    userAvatarUrl = string("user_avatar_url"),
                    mediaKey = string("media_key"),
                    mediaUrls = RepositorySql.decodeMediaUrls(string("media_urls")),
                    thumbnailUrl = string("thumbnail_url"),
                    isVideo = intOrNull("is_video") == 1,
                    createdAtMillis = longOrNull("created_at"),
                    favoriteCount = intOrNull("favorite_count") ?: 0,
                    replyCount = intOrNull("reply_count") ?: 0,
                    retweetCount = intOrNull("retweet_count") ?: 0,
                    viewCount = intOrNull("view_count") ?: 0,
                    isBookmarked = isBookmarked,
                )
            )
        }
        return withExtras(out)
    }

    /** Puts the stored language and playlist back on posts read from the cache. */
    private fun withExtras(tweets: List<Tweet>): List<Tweet> {
        if (tweets.isEmpty()) return tweets
        val db = database
        if (!extrasTable(db)) return tweets
        return try {
            val extras = HashMap<String, Pair<String?, String?>>()
            db.rawQuery("SELECT id, lang, hls_url FROM $tableTweetExtras", null).use { c ->
                while (c.moveToNext()) {
                    extras[c.getString(0)] =
                        (if (c.isNull(1)) null else c.getString(1)) to (if (c.isNull(2)) null else c.getString(2))
                }
            }
            if (extras.isEmpty()) return tweets
            tweets.map { tweet ->
                val found = extras[tweet.id] ?: return@map tweet
                tweet.copy(lang = found.first, hlsUrl = found.second)
            }
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Could not read post extras: $e")
            tweets
        }
    }
}

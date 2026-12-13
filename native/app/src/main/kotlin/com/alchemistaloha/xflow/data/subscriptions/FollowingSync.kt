package com.alchemistaloha.xflow.data.subscriptions

import com.alchemistaloha.xflow.AppGraph
import com.alchemistaloha.xflow.core.account.AccountLogic
import com.alchemistaloha.xflow.core.model.Account
import com.alchemistaloha.xflow.core.util.AppLogger
import com.alchemistaloha.xflow.data.client.AccountStore
import com.alchemistaloha.xflow.data.db.Repository
import com.alchemistaloha.xflow.data.feed.FeedStore
import com.alchemistaloha.xflow.data.feed.twitterClient
import com.alchemistaloha.xflow.data.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where the active account's following sync stands, for the UI to show. */
data class FollowingSyncState(
    val syncing: Boolean = false,
    val accountKey: String? = null,
    val lastSyncedAtMillis: Long? = null,
    val message: String? = null,
    val error: String? = null,
)

/**
 * Keeps each account's subscription list equal to the accounts it follows on
 * X. Runs after login, after an account switch, at start-up when the list is
 * missing or stale, and on demand. A failed or partial fetch keeps the
 * stored list; only a complete fetch replaces it.
 */
object FollowingSync {
    private val mutableState = MutableStateFlow(FollowingSyncState())
    val state: StateFlow<FollowingSyncState> = mutableState.asStateFlow()

    private val mutex = Mutex()
    private val inFlight = HashSet<String>()

    /** Syncs the active account if its list is missing/stale (or [force]). Returns at once. */
    fun maybeSync(force: Boolean = false, refreshFeed: Boolean = false) {
        val account = AccountStore.state.value ?: return
        AppGraph.scope.launch { sync(account, force = force, refreshFeed = refreshFeed) }
    }

    /** Syncs the active account now, bypassing staleness/cooldown. Returns at once. */
    fun syncNow(refreshFeed: Boolean = false) = maybeSync(force = true, refreshFeed = refreshFeed)

    suspend fun sync(account: Account, force: Boolean = false, refreshFeed: Boolean = false) {
        var owner = AccountLogic.ownerKey(account)
        mutex.withLock {
            if (!inFlight.add(owner)) return
        }
        try {
            val stored = Repository.getSubscriptionSyncState(owner)
            val existing = Repository.getSubscriptionsForAccount(owner)
            val now = System.currentTimeMillis()
            if (!AccountLogic.shouldSyncFollowing(
                    nowMillis = now,
                    lastSyncedAtMillis = stored.lastSyncedAtMillis,
                    lastAttemptAtMillis = stored.lastAttemptAtMillis,
                    hasSubscriptions = existing.isNotEmpty(),
                    force = force,
                )
            ) {
                publish(owner, stored.lastSyncedAtMillis, message = null, error = stored.lastError)
                return
            }

            publish(owner, stored.lastSyncedAtMillis, syncing = true)
            Repository.putSubscriptionSyncState(
                owner, stored.copy(lastAttemptAtMillis = now),
            )

            var restId = account.restId
            if (restId.isBlank()) {
                restId = twitterClient.fetchProfile(account.screenName)?.id.orEmpty()
                if (restId.isNotBlank()) {
                    // Remember it: identity and following lookups need it.
                    val updated = Repository.insertAccount(account.copy(restId = restId))
                    val newOwner = AccountLogic.ownerKey(updated)
                    if (newOwner != owner) {
                        // Move anything stored under the handle-only key.
                        if (existing.isNotEmpty() &&
                            Repository.getSubscriptionsForAccount(newOwner).isEmpty()
                        ) {
                            Repository.replaceSubscriptionsForAccount(newOwner, existing)
                        }
                        Repository.clearSubscriptionsForAccount(owner)
                        owner = newOwner
                    }
                    if (AccountStore.state.value?.let { AccountLogic.isSameAccount(it, account) } == true) {
                        AccountStore.onAccountUpdated(updated)
                    }
                }
            }
            if (restId.isBlank()) {
                fail(owner, stored, "Could not find this account on X")
                return
            }

            val result = twitterClient.fetchFollowingResult(
                userId = restId,
                maxCount = 10_000,
                cooldownMinutes = SettingsStore.state.value.cooldownDuration,
                useCache = !force,
            )
            if (!result.complete) {
                // Rate limit / error / truncated: the stored list stays.
                fail(owner, stored, result.error ?: "Following sync did not finish")
                return
            }

            Repository.replaceSubscriptionsForAccount(owner, result.subscriptions)
            val doneAt = System.currentTimeMillis()
            Repository.putSubscriptionSyncState(
                owner,
                Repository.SubscriptionSyncState(
                    lastSyncedAtMillis = doneAt,
                    lastAttemptAtMillis = now,
                    lastError = null,
                ),
            )
            AppLogger.log(
                "XFLOW: Following sync done: ${result.subscriptions.size} subscriptions for the active account",
            )
            publish(
                owner, doneAt,
                message = "Synced ${result.subscriptions.size} subscriptions from your account",
            )
            if (AccountStore.state.value?.let { AccountLogic.ownerKey(it) } == owner) {
                SubscriptionListStore.invalidate()
                if (refreshFeed) FeedStore.invalidate() else FeedStore.onSubscriptionsChanged()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Following sync failed (${e::class.simpleName})")
            val stored = runCatching { Repository.getSubscriptionSyncState(owner) }.getOrNull()
            if (stored != null) fail(owner, stored, "Following sync failed")
        } finally {
            mutex.withLock { inFlight.remove(owner) }
            if (mutableState.value.accountKey == owner && mutableState.value.syncing) {
                mutableState.value = mutableState.value.copy(syncing = false)
            }
        }
    }

    private suspend fun fail(
        owner: String,
        stored: Repository.SubscriptionSyncState,
        error: String,
    ) {
        Repository.putSubscriptionSyncState(owner, stored.copy(lastError = error))
        AppLogger.log("XFLOW: Following sync kept the stored list: $error")
        publish(owner, stored.lastSyncedAtMillis, error = error)
    }

    private fun publish(
        owner: String,
        lastSyncedAtMillis: Long?,
        syncing: Boolean = false,
        message: String? = null,
        error: String? = null,
    ) {
        // Only the active account's status is shown; a background sync for a
        // previous account must not overwrite it.
        val active = AccountStore.state.value ?: return
        if (AccountLogic.ownerKey(active) != owner) return
        mutableState.value = FollowingSyncState(
            syncing = syncing,
            accountKey = owner,
            lastSyncedAtMillis = lastSyncedAtMillis,
            message = message,
            error = error,
        )
    }
}

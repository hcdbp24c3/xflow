package com.alchemistaloha.xflow.core.account

import com.alchemistaloha.xflow.core.model.Account
import com.alchemistaloha.xflow.core.model.Subscription

/**
 * Pure rules for multiple signed-in accounts and per-account subscription
 * ownership. Kept free of Android/DB so they are unit-tested on the JVM.
 */
object AccountLogic {
    /** Stable identity of an account: rest id when known, else the handle. */
    fun identityKey(account: Account): String =
        if (account.restId.isNotBlank()) "id:${account.restId.trim()}"
        else "name:${normalizeHandle(account.screenName)}"

    /** Key under which an account's subscriptions are stored. Same as [identityKey]. */
    fun ownerKey(account: Account): String = identityKey(account)

    fun normalizeHandle(handle: String): String = handle.trim().removePrefix("@").lowercase()

    /** Two rows are the same account when rest ids match, or handles match. */
    fun isSameAccount(a: Account, b: Account): Boolean =
        (a.restId.isNotBlank() && b.restId.isNotBlank() && a.restId.trim() == b.restId.trim()) ||
            normalizeHandle(a.screenName) == normalizeHandle(b.screenName)

    /**
     * The account to activate on start: the persisted one when it still
     * exists, otherwise the first stored account, otherwise null.
     */
    fun chooseActive(accounts: List<Account>, persistedKey: String?): Account? {
        if (accounts.isEmpty()) return null
        if (!persistedKey.isNullOrBlank()) {
            accounts.firstOrNull { identityKey(it) == persistedKey }?.let { return it }
            // A persisted key from before rest ids were known (or the reverse).
            accounts.firstOrNull {
                persistedKey == "name:${normalizeHandle(it.screenName)}" ||
                    (it.restId.isNotBlank() && persistedKey == "id:${it.restId.trim()}")
            }?.let { return it }
        }
        return accounts.first()
    }

    /**
     * Stores [incoming] without duplicating an account that is already
     * stored (logging in again refreshes its session): any existing row for
     * the same rest id or handle is replaced, order otherwise kept, and the
     * incoming account becomes active.
     */
    fun mergeLogin(existing: List<Account>, incoming: Account): Pair<List<Account>, Account> {
        val normalized = incoming.copy(
            id = incoming.restId.ifBlank { normalizeHandle(incoming.screenName) },
            screenName = incoming.screenName.trim().removePrefix("@"),
            restId = incoming.restId.trim(),
        )
        val kept = existing.filterNot { isSameAccount(it, normalized) }
        return (kept + normalized) to normalized
    }

    /**
     * Which account is active after [removed] is deleted: the current one if
     * a different account was removed, else the next remaining account
     * (preferring the one after the removed row), else null (logged out).
     */
    fun activeAfterRemoval(
        accounts: List<Account>,
        removed: Account,
        active: Account?,
    ): Account? {
        val remaining = accounts.filterNot { isSameAccount(it, removed) }
        if (remaining.isEmpty()) return null
        if (active != null && !isSameAccount(active, removed)) {
            return remaining.firstOrNull { isSameAccount(it, active) } ?: remaining.first()
        }
        val removedIndex = accounts.indexOfFirst { isSameAccount(it, removed) }
        return remaining[removedIndex.coerceIn(0, remaining.lastIndex)]
    }

    /** Replaces one owner's subscription ids, leaving every other owner untouched. */
    fun replaceOwnerSubscriptions(
        ownership: Map<String, Set<String>>,
        ownerKey: String,
        subscriptionIds: Collection<String>,
    ): Map<String, Set<String>> =
        ownership + (ownerKey to subscriptionIds.filter { it.isNotBlank() }.toSet())

    /** Drops one owner's mapping; shared subscription rows themselves are kept. */
    fun removeOwner(
        ownership: Map<String, Set<String>>,
        ownerKey: String,
    ): Map<String, Set<String>> = ownership - ownerKey

    /**
     * Legacy subscriptions (stored before ownership existed) go to the first
     * account, but only when no ownership mapping exists yet; once any
     * account has its own list, unowned rows are left alone.
     */
    fun assignLegacySubscriptions(
        ownership: Map<String, Set<String>>,
        legacySubscriptionIds: Collection<String>,
        firstAccount: Account?,
    ): Map<String, Set<String>> {
        if (ownership.isNotEmpty() || legacySubscriptionIds.isEmpty() || firstAccount == null) {
            return ownership
        }
        return replaceOwnerSubscriptions(ownership, ownerKey(firstAccount), legacySubscriptionIds)
    }

    /** Dedupes a fetched following list by id, then by handle; order kept. */
    fun dedupeSubscriptions(subs: List<Subscription>): List<Subscription> {
        val seenIds = HashSet<String>()
        val seenHandles = HashSet<String>()
        return subs.filter { sub ->
            val handle = normalizeHandle(sub.screenName)
            val idOk = sub.id.isBlank() || seenIds.add(sub.id)
            val handleOk = handle.isEmpty() || seenHandles.add(handle)
            idOk && handleOk
        }
    }

    /**
     * Whether an automatic following sync should run: always when forced or
     * when the account has no list yet, otherwise only when the last success
     * is stale and the last attempt is outside the cooldown.
     */
    fun shouldSyncFollowing(
        nowMillis: Long,
        lastSyncedAtMillis: Long?,
        lastAttemptAtMillis: Long?,
        hasSubscriptions: Boolean,
        force: Boolean,
        staleAfterMillis: Long = 6 * 60 * 60_000L,
        cooldownMillis: Long = 15 * 60_000L,
    ): Boolean {
        if (force) return true
        if (!hasSubscriptions) {
            return lastAttemptAtMillis == null || nowMillis - lastAttemptAtMillis >= cooldownMillis
        }
        val stale = lastSyncedAtMillis == null || nowMillis - lastSyncedAtMillis >= staleAfterMillis
        if (!stale) return false
        return lastAttemptAtMillis == null || nowMillis - lastAttemptAtMillis >= cooldownMillis
    }
}

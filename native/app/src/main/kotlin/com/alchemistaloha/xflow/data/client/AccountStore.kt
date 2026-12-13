package com.alchemistaloha.xflow.data.client

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.alchemistaloha.xflow.AppGraph
import com.alchemistaloha.xflow.core.account.AccountLogic
import com.alchemistaloha.xflow.core.model.Account
import com.alchemistaloha.xflow.core.util.AppLogger
import com.alchemistaloha.xflow.data.db.Repository
import com.alchemistaloha.xflow.data.feed.FeedStore
import com.alchemistaloha.xflow.data.feed.TweetOverridesStore
import com.alchemistaloha.xflow.data.subscriptions.FollowingSync
import com.alchemistaloha.xflow.data.subscriptions.SubscriptionListStore
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Every signed-in account plus which one is active, for screens to observe.
 *
 * Switching, adding or removing an account resets the feed (cursor, list and
 * view position go with the old account), restores that account's WebView
 * cookies, and syncs its following list from X. API requests always use the
 * active account's stored headers, never the WebView session.
 */
object AccountStore {
    private const val PREFS_NAME = "xflow_accounts"
    private const val KEY_ACTIVE = "active_account_key"

    private val mutableState = MutableStateFlow<Account?>(null)

    /** The active account, or null when logged out. */
    val state: StateFlow<Account?> = mutableState.asStateFlow()

    private val mutableAccounts = MutableStateFlow<List<Account>>(emptyList())

    /** All stored accounts, in stored order. */
    val accounts: StateFlow<List<Account>> = mutableAccounts.asStateFlow()

    private fun prefs() = try {
        AppGraph.appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    } catch (e: Exception) {
        null
    }

    private fun persistActive(account: Account?) {
        val editor = prefs()?.edit() ?: return
        if (account == null) editor.remove(KEY_ACTIVE)
        else editor.putString(KEY_ACTIVE, AccountLogic.identityKey(account))
        editor.apply()
    }

    /**
     * Start-up: load every account, activate the persisted one (else the
     * first), give legacy subscriptions to the first account, restore its
     * WebView cookies, and sync its following list if missing or stale.
     */
    suspend fun restore() {
        val stored = Repository.getAccounts()
        val active = AccountLogic.chooseActive(stored, prefs()?.getString(KEY_ACTIVE, null))
        mutableAccounts.value = stored
        if (active != null) {
            Repository.assignLegacySubscriptions(stored.first())
            restoreWebCookies(active)
        }
        TwitterAccount.setCurrentAccount(active)
        mutableState.value = active
        if (active != null) {
            persistActive(active)
            FollowingSync.maybeSync()
        }
        AppLogger.log(
            "XFLOW: Accounts restored: ${stored.size} stored, active=${active?.screenName ?: "none"}",
        )
    }

    /** A freshly signed-in account becomes active; an existing one is updated, not duplicated. */
    suspend fun login(account: Account) {
        val stored = Repository.insertAccount(account)
        val all = Repository.getAccounts()
        mutableAccounts.value = all
        Repository.assignLegacySubscriptions(all.firstOrNull() ?: stored)
        activate(stored, syncFollowing = true)
    }

    /** Switches the active account. No-op when it is already active. */
    suspend fun switchTo(account: Account) {
        val current = mutableState.value
        if (current != null && AccountLogic.isSameAccount(current, account)) return
        val stored = mutableAccounts.value.firstOrNull { AccountLogic.isSameAccount(it, account) }
            ?: account
        activate(stored, syncFollowing = true)
    }

    /**
     * Removes one account (its session and subscription mapping). If it was
     * active, the next remaining account becomes active; with none left the
     * app is logged out. Other accounts are untouched.
     */
    suspend fun remove(account: Account) {
        val before = mutableAccounts.value.ifEmpty { Repository.getAccounts() }
        val wasActive = mutableState.value?.let { AccountLogic.isSameAccount(it, account) } == true
        val next = AccountLogic.activeAfterRemoval(before, account, mutableState.value)
        Repository.deleteAccount(account)
        mutableAccounts.value = Repository.getAccounts()
        if (wasActive) {
            if (next == null) {
                persistActive(null)
                TwitterAccount.setCurrentAccount(null)
                mutableState.value = null
                clearWebCookies()
                resetPerAccountState()
            } else {
                activate(next, syncFollowing = true)
            }
        }
        AppLogger.log("XFLOW: Account removed; ${mutableAccounts.value.size} remaining")
    }

    /** Removes the active account only (the old "Logout", now per-account). */
    suspend fun logout() {
        val active = mutableState.value ?: return
        remove(active)
    }

    /** Keeps the lists in step when an account row gains its rest id. */
    internal fun onAccountUpdated(updated: Account) {
        mutableAccounts.value = mutableAccounts.value.map {
            if (AccountLogic.isSameAccount(it, updated)) updated else it
        }
        val current = mutableState.value
        if (current != null && AccountLogic.isSameAccount(current, updated)) {
            TwitterAccount.setCurrentAccount(updated)
            mutableState.value = updated
            persistActive(updated)
        }
    }

    private suspend fun activate(account: Account, syncFollowing: Boolean) {
        // Cookies first: the transaction-id WebView reloads when the active
        // account changes, and it must load as the new account.
        restoreWebCookies(account)
        TwitterAccount.setCurrentAccount(account)
        mutableState.value = account
        persistActive(account)
        resetPerAccountState()
        if (syncFollowing) FollowingSync.maybeSync()
    }

    private fun resetPerAccountState() {
        TweetOverridesStore.clear()
        SubscriptionListStore.invalidate()
        FeedStore.reportViewIndex(0)
        FeedStore.invalidate()
    }

    // ---- WebView session ---------------------------------------------------
    // Android has one cookie jar per app, so accounts cannot each keep a live
    // WebView session. Adding an account clears the jar before sign-in (the
    // stored headers of the other accounts are untouched), and switching
    // rewrites the jar from the active account's stored cookies. That covers
    // the in-app browser and the transaction-id page; a page already open
    // keeps whatever session it loaded with until it reloads.

    /** Clears the WebView session so the next sign-in starts clean. */
    suspend fun prepareForLogin() {
        clearWebCookies()
        try {
            WebStorage.getInstance().deleteAllData()
        } catch (e: Exception) {
            AppLogger.log("XFLOW: WebView storage could not be cleared (${e::class.simpleName})")
        }
    }

    /** Puts the active account's cookies back after a cancelled sign-in. */
    suspend fun restoreActiveWebCookies() {
        val active = mutableState.value
        if (active == null) clearWebCookies() else restoreWebCookies(active)
    }

    private suspend fun clearWebCookies() {
        suspendCancellableCoroutine { continuation ->
            try {
                CookieManager.getInstance().removeAllCookies {
                    CookieManager.getInstance().flush()
                    if (continuation.isActive) continuation.resume(Unit)
                }
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
    }

    private suspend fun restoreWebCookies(account: Account) {
        clearWebCookies()
        val cookieHeader = try {
            ((Json.parseToJsonElement(account.authHeader) as? JsonObject)
                ?.get("Cookie") as? JsonPrimitive)?.content
        } catch (e: Exception) {
            null
        } ?: return
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        for (part in cookieHeader.split(";")) {
            val pair = part.trim()
            if (!pair.contains('=')) continue
            // Names/values are session data: set them, never log them.
            manager.setCookie("https://x.com", "$pair; Path=/; Secure")
            manager.setCookie("https://twitter.com", "$pair; Path=/; Secure")
        }
        manager.flush()
    }
}

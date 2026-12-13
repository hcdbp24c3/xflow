package com.alchemistaloha.xflow.core.account

import com.alchemistaloha.xflow.core.model.Account
import com.alchemistaloha.xflow.core.model.Subscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountLogicTest {
    private fun account(name: String, restId: String = "", id: String = "legacy-$name") =
        Account(id = id, screenName = name, restId = restId, authHeader = "{}")

    @Test
    fun `active account is restored from the persisted key`() {
        val a = account("alice", "1")
        val b = account("bob", "2")
        assertEquals(b, AccountLogic.chooseActive(listOf(a, b), AccountLogic.identityKey(b)))
        assertEquals(a, AccountLogic.chooseActive(listOf(a, b), "name:alice"))
        assertEquals(a, AccountLogic.chooseActive(listOf(a, b), "id:missing"))
        assertEquals(a, AccountLogic.chooseActive(listOf(a, b), null))
        assertNull(AccountLogic.chooseActive(emptyList(), "id:1"))
    }

    @Test
    fun `logging in again replaces the same account instead of duplicating it`() {
        val old = account("alice", "1")
        val other = account("bob", "2")
        val fresh = account("Alice", "1", id = "ct0-value")
        val (accounts, active) = AccountLogic.mergeLogin(listOf(old, other), fresh)
        assertEquals(2, accounts.size)
        assertEquals(listOf("bob", "Alice"), accounts.map { it.screenName })
        assertEquals("1", active.id)
        assertEquals(active, accounts.last())
    }

    @Test
    fun `login dedupes by handle when rest id is unknown`() {
        val old = account("alice", "")
        val fresh = account("@ALICE", "9")
        val (accounts, active) = AccountLogic.mergeLogin(listOf(old), fresh)
        assertEquals(1, accounts.size)
        assertEquals("9", active.restId)
        assertEquals("ALICE", active.screenName)
    }

    @Test
    fun `removing the active account picks the next remaining one`() {
        val a = account("alice", "1")
        val b = account("bob", "2")
        val c = account("carol", "3")
        assertEquals(c, AccountLogic.activeAfterRemoval(listOf(a, b, c), b, b))
        assertEquals(b, AccountLogic.activeAfterRemoval(listOf(a, b, c), c, c))
        assertEquals(a, AccountLogic.activeAfterRemoval(listOf(a, b), b, a))
        assertNull(AccountLogic.activeAfterRemoval(listOf(a), a, a))
    }

    @Test
    fun `replacing one owner subscriptions keeps the other owner`() {
        val before = mapOf("id:1" to setOf("s1", "s2"), "id:2" to setOf("s2", "s3"))
        val after = AccountLogic.replaceOwnerSubscriptions(before, "id:1", listOf("s9", "s9", ""))
        assertEquals(setOf("s9"), after["id:1"])
        assertEquals(setOf("s2", "s3"), after["id:2"])
        assertEquals(mapOf("id:2" to setOf("s2", "s3")), AccountLogic.removeOwner(after, "id:1"))
    }

    @Test
    fun `legacy subscriptions go to the first account only when unowned`() {
        val first = account("alice", "1")
        assertEquals(
            mapOf("id:1" to setOf("s1", "s2")),
            AccountLogic.assignLegacySubscriptions(emptyMap(), listOf("s1", "s2"), first),
        )
        val owned = mapOf("id:2" to setOf("s3"))
        assertEquals(owned, AccountLogic.assignLegacySubscriptions(owned, listOf("s1"), first))
        assertEquals(emptyMap<String, Set<String>>(), AccountLogic.assignLegacySubscriptions(emptyMap(), listOf("s1"), null))
    }

    @Test
    fun `following sync respects staleness and cooldown`() {
        val now = 100 * 60 * 60_000L
        assertTrue(AccountLogic.shouldSyncFollowing(now, null, null, hasSubscriptions = false, force = false))
        assertFalse(
            AccountLogic.shouldSyncFollowing(now, null, now - 60_000, hasSubscriptions = false, force = false),
        )
        assertFalse(
            AccountLogic.shouldSyncFollowing(now, now - 60_000, null, hasSubscriptions = true, force = false),
        )
        assertTrue(
            AccountLogic.shouldSyncFollowing(now, now - 7 * 60 * 60_000L, null, hasSubscriptions = true, force = false),
        )
        assertTrue(
            AccountLogic.shouldSyncFollowing(now, now - 60_000, now - 60_000, hasSubscriptions = true, force = true),
        )
    }

    @Test
    fun `dedupe subscriptions by id and handle`() {
        fun sub(id: String, name: String) = Subscription(id = id, screenName = name, name = name)
        val out = AccountLogic.dedupeSubscriptions(
            listOf(sub("1", "alice"), sub("1", "alice2"), sub("2", "@Alice"), sub("3", "bob")),
        )
        assertEquals(listOf("1", "3"), out.map { it.id })
    }
}

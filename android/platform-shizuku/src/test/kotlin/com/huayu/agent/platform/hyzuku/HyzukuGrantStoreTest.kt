package com.huayu.agent.platform.hyzuku

import com.huayu.agent.bridge.contracts.CredentialRef
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyzukuGrantStoreTest {

    @Test
    fun grantStore_resolvesGlobalDefaultAndProjectOverrideAcrossRestarts() = runTest {
        val backing = InMemoryGrantKeyValueStore()
        val store1 = SharedPreferencesHyzukuGrantStore(backing)
        assertNull(store1.resolveEffective(projectId = "proj-a"))

        val global = HyzukuGrantRecord(
            projectId = null,
            preferredMode = PrivilegeMode.WirelessAdb,
            granted = true,
            keyRef = CredentialRef("vault/hyzuku/wireless"),
            updatedAtMs = 1_000L,
            fullAccessGranted = true,
        )
        assertTrue(store1.save(global))

        // Simulate process restart with a fresh store instance over the same backing prefs.
        val store2 = SharedPreferencesHyzukuGrantStore(backing)
        val inherited = store2.resolveEffective(projectId = "proj-a")
        assertNotNull(inherited)
        assertTrue(inherited!!.granted)
        assertTrue(inherited.fullAccessGranted)
        assertEquals(PrivilegeMode.WirelessAdb, inherited.preferredMode)
        assertEquals("vault/hyzuku/wireless", inherited.keyRef?.key)

        // Add project override denying proj-a while proj-b keeps inheriting global.
        val overrideA = HyzukuGrantRecord(
            projectId = "proj-a",
            preferredMode = PrivilegeMode.DeviceOwner,
            granted = false,
            updatedAtMs = 2_000L,
            fullAccessGranted = false,
        )
        assertTrue(store2.save(overrideA))
        val effectiveA = store2.resolveEffective(projectId = "proj-a")
        assertFalse(effectiveA!!.granted)
        assertEquals(PrivilegeMode.DeviceOwner, effectiveA.preferredMode)

        val effectiveB = store2.resolveEffective(projectId = "proj-b")
        assertTrue(effectiveB!!.granted)
        assertEquals(PrivilegeMode.WirelessAdb, effectiveB.preferredMode)

        // Clearing project override falls back to global default.
        assertTrue(store2.clear(projectId = "proj-a"))
        assertTrue(store2.resolveEffective(projectId = "proj-a")!!.granted)

        // Clearing global leaves store empty when no overrides exist.
        assertTrue(store2.clear(projectId = null))
        assertNull(store2.resolveEffective(projectId = "proj-a"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun grantStore_rejectsSecretLikeKeyRef() = runTest {
        val store = SharedPreferencesHyzukuGrantStore(InMemoryGrantKeyValueStore())
        store.save(
            HyzukuGrantRecord(
                granted = true,
                keyRef = CredentialRef("sk-1234567890abcdefghijklmnop"),
                updatedAtMs = 1_000L,
            ),
        )
    }

    @Test
    fun grantStore_persistsOnlyNonSecretFlags() = runTest {
        val backing = InMemoryGrantKeyValueStore()
        val store = SharedPreferencesHyzukuGrantStore(backing)
        store.save(
            HyzukuGrantRecord(
                granted = true,
                keyRef = CredentialRef("vault/hyzuku/tls-identity"),
                updatedAtMs = 42L,
                fullAccessGranted = true,
            ),
        )
        val rawValues = backing.snapshotValues()
        assertFalse(rawValues.keys.any { it.contains("pairing", ignoreCase = true) })
        assertFalse(rawValues.keys.any { it.contains("password", ignoreCase = true) })
        assertFalse(rawValues.keys.any { it.contains("private", ignoreCase = true) })
    }

    @Test
    fun protectedPaths_hardBlockRedbKeystoreAndAppSecretsEvenWithFullAccess() = runTest {
        val store = SharedPreferencesHyzukuGrantStore(InMemoryGrantKeyValueStore())
        store.save(
            HyzukuGrantRecord(
                granted = true,
                updatedAtMs = 100L,
                fullAccessGranted = true,
            ),
        )

        val blockedPaths = listOf(
            "/data/data/com.huayu.agent/files/redb/huayu_main.redb",
            "/storage/emulated/0/backup/core.redb-lock",
            "/data/misc/keystore/user_0/key",
            "/data/misc/keychain/cacerts-added",
            "/home/user/signing/release.jks",
            "/data/data/com.huayu.agent/shared_prefs/hyzuku_grant_flags.xml",
            "/data/data/com.huayu.agent/files/secrets/api_auth.xml",
            "/data/data/com.huayu.agent/files/vault/tls.pem",
            "/storage/emulated/0/Download/../../data/data/com.huayu.agent/files/redb/main.redb",
            "file:///data/data/com.huayu.agent/files/%2e%2e/shared_prefs/app_secrets.xml",
            """C:\Users\dev\.ssh\id_ed25519""",
            "/custom/app/data/databases/legacy",
        )
        for (path in blockedPaths) {
            val verdict = store.evaluatePathAccess(
                path = path,
                projectId = "proj-full",
                appDataDir = "/custom/app/data",
            )
            assertTrue("Expected blocked path: $path, got $verdict", verdict is ProtectedPathVerdict.Denied)
        }

        val allowed = store.evaluatePathAccess(
            path = "/storage/emulated/0/Documents/workspace/README.md",
            projectId = "proj-full",
            appDataDir = "/custom/app/data",
        )
        assertEquals(ProtectedPathVerdict.Allowed, allowed)
    }

    @Test
    fun protectedPaths_findDeniedInArgsDetectsFlagAndQuotedPaths() {
        val deniedFlag = HyzukuProtectedPaths.findDeniedInArgs(
            listOf("--input=/data/data/com.huayu.agent/files/core.redb"),
        )
        assertNotNull(deniedFlag)
        assertEquals(HyzukuProtectedPaths.REASON_REDB_PROTECTED, deniedFlag!!.reasonCode)

        val deniedQuoted = HyzukuProtectedPaths.findDeniedInArgs(
            listOf("cat '/data/misc/keystore/user_0/cert'"),
        )
        assertNotNull(deniedQuoted)
        assertEquals(HyzukuProtectedPaths.REASON_KEYSTORE_PROTECTED, deniedQuoted!!.reasonCode)

        assertNull(HyzukuProtectedPaths.findDeniedInArgs(listOf("ls", "/storage/emulated/0/Download")))
    }

    @Test
    fun keyAliasPolicy_validatesSafeAliases() {
        assertTrue(HyzukuKeyAliasPolicy.isSafeKeyRef(CredentialRef("vault/hyzuku/wireless")))
        assertTrue(HyzukuKeyAliasPolicy.isSafeKeyRef(CredentialRef("hyzuku_tls_client_v1")))
        assertFalse(HyzukuKeyAliasPolicy.isSafeKeyRef(CredentialRef("sk-1234567890abcdef")))
        assertFalse(HyzukuKeyAliasPolicy.isSafeKeyRef(CredentialRef("eyJhbGciOiJIUzI1NiJ9.payload.sig")))
    }

    private class InMemoryGrantKeyValueStore : GrantKeyValueStore {
        private val committed = LinkedHashMap<String, Any?>()
        private val staged = LinkedHashMap<String, Any?>()
        private val removals = LinkedHashSet<String>()

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            (committed[key] as? Boolean) ?: defaultValue

        override fun getLong(key: String, defaultValue: Long): Long =
            (committed[key] as? Long) ?: defaultValue

        override fun getString(key: String, defaultValue: String?): String? =
            committed[key] as? String ?: defaultValue

        override fun contains(key: String): Boolean = committed.containsKey(key)

        override fun putBoolean(key: String, value: Boolean) {
            removals.remove(key)
            staged[key] = value
        }

        override fun putLong(key: String, value: Long) {
            removals.remove(key)
            staged[key] = value
        }

        override fun putString(key: String, value: String?) {
            if (value == null) {
                remove(key)
            } else {
                removals.remove(key)
                staged[key] = value
            }
        }

        override fun remove(key: String) {
            staged.remove(key)
            removals.add(key)
        }

        override fun commit(): Boolean {
            for (k in removals) committed.remove(k)
            for ((k, v) in staged) committed[k] = v
            removals.clear()
            staged.clear()
            return true
        }

        fun snapshotValues(): Map<String, Any?> = committed.toMap()
    }
}

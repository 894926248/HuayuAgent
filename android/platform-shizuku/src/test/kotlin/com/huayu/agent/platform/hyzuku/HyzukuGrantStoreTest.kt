package com.huayu.agent.platform.hyzuku

import com.huayu.agent.bridge.contracts.CredentialRef
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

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

    @Test
    fun protectedPaths_lexicalAndCanonicalPrefixAndDotDotBoundaries() = runTest {
        val tempRoot = Files.createTempDirectory("hyzuku-boundary-lexical-")
        try {
            val appDir = Files.createDirectories(tempRoot.resolve("app"))
            val appDatabases = Files.createDirectories(appDir.resolve("databases"))
            val appDatabasesPublic = Files.createDirectories(appDir.resolve("databases_public"))
            val appPublic = Files.createDirectories(appDir.resolve("files/public"))
            val appRedb = Files.createDirectories(appDir.resolve("files/redb"))
            val appKeystore = Files.createDirectories(appDir.resolve("no_backup/keystore"))
            val siblingApp = Files.createDirectories(tempRoot.resolve("app2"))
            val workspace = Files.createDirectories(tempRoot.resolve("workspace"))

            val dbFile = writeTextFile(appDatabases.resolve("legacy"), "db")
            val dbPublicFile = writeTextFile(appDatabasesPublic.resolve("ok.txt"), "ok")
            val redbFile = writeTextFile(appRedb.resolve("huayu_main.redb"), "redb")
            val ksFile = writeTextFile(appKeystore.resolve("keys.bin"), "ks")
            val siblingFile = writeTextFile(siblingApp.resolve("readme.md"), "ok")
            val safeFile = writeTextFile(workspace.resolve("notes.txt"), "ok")

            val store = SharedPreferencesHyzukuGrantStore(InMemoryGrantKeyValueStore())
            store.save(
                HyzukuGrantRecord(
                    granted = true,
                    updatedAtMs = 100L,
                    fullAccessGranted = true,
                ),
            )
            val appDataDir = appDir.toString()

            // Direct & canonical protected targets must be denied.
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                store.evaluatePathAccess(redbFile.toFile().canonicalPath, appDataDir = appDataDir),
            )
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_KEYSTORE_PROTECTED),
                store.evaluatePathAccess(ksFile.toString(), appDataDir = appDataDir),
            )
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_APP_SECRET_PROTECTED),
                store.evaluatePathAccess(dbFile.toString(), appDataDir = appDataDir),
            )

            // Dot-dot escapes and file:// URIs must be denied.
            val dotDotToRedb = workspace.resolve("../app/files/redb/huayu_main.redb").toString()
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                store.evaluatePathAccess(dotDotToRedb, appDataDir = appDataDir),
            )
            val dotDotFromPublicToDb = appPublic.resolve("../../databases/legacy").toString()
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_APP_SECRET_PROTECTED),
                store.evaluatePathAccess(dotDotFromPublicToDb, appDataDir = appDataDir),
            )
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                store.evaluatePathAccess(redbFile.toUri().toString(), appDataDir = appDataDir),
            )
            val encodedEscape = appPublic.toUri().toString() + "/%2e%2e/%2e%2e/databases/legacy"
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_APP_SECRET_PROTECTED),
                store.evaluatePathAccess(encodedEscape, appDataDir = appDataDir),
            )

            // Null-byte injection fails closed.
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_SYMLINK_UNRESOLVED),
                store.evaluatePathAccess("${safeFile}\u0000/../../redb/main.redb", appDataDir = appDataDir),
            )

            // Quoted path with spaces detected by findDeniedInArgs.
            val spacedDir = Files.createDirectories(tempRoot.resolve("dir with spaces"))
            val spacedSecret = writeTextFile(spacedDir.resolve("huayu_main.redb"), "secret")
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                HyzukuProtectedPaths.findDeniedInArgs(listOf("cat '${spacedSecret}'"), appDataDir = appDataDir),
            )

            // Benign sibling prefixes & safe files remain allowed.
            assertEquals(
                ProtectedPathVerdict.Allowed,
                store.evaluatePathAccess(safeFile.toString(), appDataDir = appDataDir),
            )
            assertEquals(
                ProtectedPathVerdict.Allowed,
                store.evaluatePathAccess(siblingFile.toString(), appDataDir = appDataDir),
            )
            assertEquals(
                ProtectedPathVerdict.Allowed,
                store.evaluatePathAccess(dbPublicFile.toString(), appDataDir = appDataDir),
            )
            assertEquals(
                ProtectedPathVerdict.Allowed,
                store.evaluatePathAccess("echo", appDataDir = appDataDir),
            )
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun protectedPaths_realSymlinksAcrossBoundariesAreRejectedAndFailClosed() = runTest {
        val tempRoot = Files.createTempDirectory("hyzuku-boundary-symlink-")
        try {
            val probeTarget = writeTextFile(tempRoot.resolve("probe_target.txt"), "ok")
            val probeLink = tempRoot.resolve("probe_link.txt")
            val canCreateSymlinks = tryCreateSymlink(probeLink, probeTarget)
            assumeTrue("OS/user lacks symlink creation privilege; skipping symlink assertions", canCreateSymlinks)

            val appDir = Files.createDirectories(tempRoot.resolve("app"))
            val appRedb = Files.createDirectories(appDir.resolve("files/redb"))
            val appSecrets = Files.createDirectories(appDir.resolve("files/secrets"))
            val appKeystore = Files.createDirectories(appDir.resolve("no_backup/keystore"))
            val appPublic = Files.createDirectories(appDir.resolve("files/public"))
            val appDatabases = Files.createDirectories(appDir.resolve("databases"))
            val ws = Files.createDirectories(tempRoot.resolve("ws"))
            val safeDir = Files.createDirectories(tempRoot.resolve("safe_dir"))

            val redbFile = writeTextFile(appRedb.resolve("huayu_main.redb"), "redb")
            val ksFile = writeTextFile(appKeystore.resolve("device.bin"), "ks")
            writeTextFile(appDatabases.resolve("store"), "db")
            val safeFile = writeTextFile(safeDir.resolve("hello.txt"), "hello")

            val store = SharedPreferencesHyzukuGrantStore(InMemoryGrantKeyValueStore())
            store.save(
                HyzukuGrantRecord(
                    granted = true,
                    updatedAtMs = 100L,
                    fullAccessGranted = true,
                ),
            )
            val appDataDir = appDir.toString()

            // 1. Direct symlink to protected redb file with benign lexical name.
            val linkToRedb = ws.resolve("notes.txt")
            Files.createSymbolicLink(linkToRedb, redbFile)
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                store.evaluatePathAccess(linkToRedb.toString(), appDataDir = appDataDir),
            )

            // 2. Direct symlink to Keystore material.
            val linkToKs = ws.resolve("avatar.png")
            Files.createSymbolicLink(linkToKs, ksFile)
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_KEYSTORE_PROTECTED),
                store.evaluatePathAccess(linkToKs.toString(), appDataDir = appDataDir),
            )

            // 3. Parent directory symlink to protected dir with non-existent child.
            val linkToSecretsDir = ws.resolve("docs")
            Files.createSymbolicLink(linkToSecretsDir, appSecrets)
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_APP_SECRET_PROTECTED),
                store.evaluatePathAccess(linkToSecretsDir.resolve("new_token.txt").toString(), appDataDir = appDataDir),
            )

            // 4. Chained symlink (hop1 -> hop2 -> redb).
            val hop2 = ws.resolve("hop2.txt")
            val hop1 = ws.resolve("hop1.txt")
            Files.createSymbolicLink(hop2, redbFile)
            Files.createSymbolicLink(hop1, hop2)
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                store.evaluatePathAccess(hop1.toString(), appDataDir = appDataDir),
            )

            // 5. Relative symlink pointing into protected redb dir.
            val nested = Files.createDirectories(ws.resolve("nested"))
            val relLink = nested.resolve("rel.txt")
            Files.createSymbolicLink(relLink, nested.relativize(redbFile))
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                store.evaluatePathAccess(relLink.toString(), appDataDir = appDataDir),
            )

            // 6. Symlink to benign app/files/public followed by dot-dot into app/databases.
            val pubLink = ws.resolve("pub_link")
            Files.createSymbolicLink(pubLink, appPublic)
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_APP_SECRET_PROTECTED),
                store.evaluatePathAccess(pubLink.resolve("../../databases/store").toString(), appDataDir = appDataDir),
            )

            // 7. Dangling symlink to non-existent benign path fails closed.
            val danglingBenign = ws.resolve("dangling.txt")
            Files.createSymbolicLink(danglingBenign, ws.resolve("does_not_exist.txt"))
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_SYMLINK_UNRESOLVED),
                store.evaluatePathAccess(danglingBenign.toString(), appDataDir = appDataDir),
            )

            // 8. Dangling symlink to non-existent protected path reports exact protected reason.
            val danglingRedb = ws.resolve("dangling_redb.txt")
            Files.createSymbolicLink(danglingRedb, appRedb.resolve("future.redb"))
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                store.evaluatePathAccess(danglingRedb.toString(), appDataDir = appDataDir),
            )

            // 9. Circular symlink loop fails closed.
            val loopA = ws.resolve("loop_a")
            val loopB = ws.resolve("loop_b")
            Files.createSymbolicLink(loopA, loopB)
            Files.createSymbolicLink(loopB, loopA)
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_SYMLINK_UNRESOLVED),
                store.evaluatePathAccess(loopA.toString(), appDataDir = appDataDir),
            )

            // 10. Canonical appDataDir alias (app_alias -> app) protects access via real path.
            val appAlias = tempRoot.resolve("app_alias")
            Files.createSymbolicLink(appAlias, appDir)
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_APP_SECRET_PROTECTED),
                store.evaluatePathAccess(appDatabases.resolve("store").toString(), appDataDir = appAlias.toString()),
            )

            // 11. findDeniedInArgs detects symlinks in flags and file:// URIs.
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                HyzukuProtectedPaths.findDeniedInArgs(listOf("--input=$linkToRedb"), appDataDir = appDataDir),
            )
            assertEquals(
                ProtectedPathVerdict.Denied(HyzukuProtectedPaths.REASON_REDB_PROTECTED),
                HyzukuProtectedPaths.findDeniedInArgs(listOf(linkToRedb.toUri().toString()), appDataDir = appDataDir),
            )

            // 12. Symlinks pointing to genuinely benign targets remain allowed.
            val safeFileLink = ws.resolve("safe_file_link.txt")
            val safeDirLink = ws.resolve("safe_dir_link")
            Files.createSymbolicLink(safeFileLink, safeFile)
            Files.createSymbolicLink(safeDirLink, safeDir)
            assertEquals(
                ProtectedPathVerdict.Allowed,
                store.evaluatePathAccess(safeFileLink.toString(), appDataDir = appDataDir),
            )
            assertEquals(
                ProtectedPathVerdict.Allowed,
                store.evaluatePathAccess(safeDirLink.resolve("hello.txt").toString(), appDataDir = appDataDir),
            )
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    private fun writeTextFile(path: Path, content: String): Path =
        Files.write(path, content.toByteArray(Charsets.UTF_8))

    private fun tryCreateSymlink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: UnsupportedOperationException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: IOException) {
        false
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

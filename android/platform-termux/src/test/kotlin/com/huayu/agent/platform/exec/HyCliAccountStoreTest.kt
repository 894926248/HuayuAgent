package com.huayu.agent.platform.exec

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class MemoryCliVault : HyCliSecretVault {
    private val values = mutableMapOf<String, String>()
    override fun put(key: String, value: String) { values[key] = value }
    override fun get(key: String) = values[key]
    override fun remove(key: String) { values.remove(key) }
}

class HyCliAccountStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val vault = MemoryCliVault()
    private fun store() = HyCliAccountStore(temp.root, vault)

    @Test fun privateHomesAndMetadataSurviveRestartWithoutKeys() {
        val accounts = store()
        val first = accounts.addApiKey("gemini", "工作 \\" + "\"one\"", "secret-first")
        val second = accounts.addApiKey("gemini", "second", "secret-second")
        val other = accounts.addOAuthHome("codex", "other")
        assertEquals(listOf(first, second), store().list("gemini"))
        assertEquals(File(temp.root, "gemini/${first.id}"), first.isolatedHomeDir)
        assertTrue(second.isolatedHomeDir.isDirectory)
        assertNotEquals(first.isolatedHomeDir, second.isolatedHomeDir)
        val path = first.isolatedHomeDir.toPath()
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
        }
        assertFalse(File(temp.root, "accounts.json").readText().contains("secret-"))
        assertEquals("secret-first", vault.get(first.id))
        accounts.setActive(second.id)
        assertEquals(second.id, store().list("gemini").single { it.active }.id)
        assertEquals(other, store().list("codex").single())
        File(second.isolatedHomeDir, "state").writeText("test")
        accounts.remove(second.id)
        assertFalse(second.isolatedHomeDir.exists())
        assertNull(vault.get(second.id))
        assertEquals(first, store().list("gemini").single())
        accounts.remove(first.id)
        accounts.remove(other.id)
        assertTrue(store().list("gemini").isEmpty())
    }

    @Test fun rotationSkipsCoolingAndOptedOutAccountsAndWraps() {
        val store = store()
        val a = store.addOAuthHome("gemini", "a", true)
        val b = store.addOAuthHome("gemini", "b", true)
        val c = store.addOAuthHome("gemini", "c")
        val d = store.addOAuthHome("gemini", "d", true)
        store.markRateLimitedAndRotate("gemini", b.id, 100, 10)
        assertEquals(d.id, store.markRateLimitedAndRotate("gemini", a.id, 50, 20)?.id)
        assertNull(store.markRateLimitedAndRotate("gemini", d.id, 10, 30))
        assertEquals(a.id, store.markRateLimitedAndRotate("gemini", d.id, 10, 70)?.id)
        store.setAutoRotate(a.id, false)
        assertNull(store.markRateLimitedAndRotate("gemini", a.id, 10, 120))
        assertFalse(store.list("gemini").single { it.id == c.id }.active)
    }

    @Test fun keysAndAccountsNeverMixEvenWhenRotationIsEnabled() {
        val store = store()
        val key = store.addApiKey("gemini", "work", "secret-value", true)
        val id = java.util.UUID.randomUUID().toString()
        val oauth = store.addOAuthAccount("gemini", "personal", id)
        store.addOAuthAccount("codex", "other")
        assertEquals(id, oauth.id)
        assertEquals(listOf(oauth), store.listAccounts("gemini"))
        assertEquals(listOf(key), store.listApiKeys("gemini"))
        store.setAutoRotate(oauth.id, true)
        assertNull(store.markRateLimitedAndRotate("gemini", key.id, 100, 10))
        assertThrows(IllegalArgumentException::class.java) { store.addOAuthAccount("gemini", "bad", "../outside") }
    }

    @Test fun credentialPresenceIsLocalAndNeverCopiedToMetadata() {
        val store = store()
        val a = store.addOAuthAccount("gemini", "a")
        val b = store.addOAuthAccount("gemini", "b")
        val dir = File(a.isolatedHomeDir, ".gemini").apply { mkdir() }
        for (name in listOf("oauth_creds.json", "google_accounts.json")) {
            val marker = File(dir, name)
            marker.writeText("opaque-test-marker")
            assertTrue(store.hasOAuthCredentials(a))
            assertFalse(store.hasOAuthCredentials(b))
            store.setActive(a.id)
            assertFalse(File(temp.root, "accounts.json").readText().contains("opaque-test-marker"))
            assertNull(vault.get(a.id))
            assertTrue(marker.delete())
            assertFalse(store.hasOAuthCredentials(a))
        }
    }

    @Test fun invalidInputsAndTamperedHomeFailClosed() {
        val accounts = store()
        assertThrows(IllegalArgumentException::class.java) { accounts.addApiKey(" Gemini ", "a", "key") }
        assertThrows(IllegalArgumentException::class.java) { accounts.addApiKey("../gemini", "a", "key") }
        assertThrows(IllegalArgumentException::class.java) { accounts.addApiKey("gemini", "my-key", "my-key") }
        val a = accounts.addOAuthHome("gemini", "a")
        val registry = File(temp.root, "accounts.json")
        registry.writeText(registry.readText().replace("\"isolatedHomeDir\":\"", "\"isolatedHomeDir\":\"../"))
        assertThrows(IllegalArgumentException::class.java) { accounts.remove(a.id) }
        assertTrue(a.isolatedHomeDir.exists())
    }
}

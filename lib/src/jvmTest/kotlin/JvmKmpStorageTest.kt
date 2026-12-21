package dev.brahmkshatriya.kmpstorage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class JvmKmpStorageTest {
    @Test
    fun persistsFilesKvAndEncryptedVaultAcrossRestarts() = runTest {
        val root = Files.createTempDirectory("kmpstorage-jvm-test").toFile()
        try {
            val secret = "super-secret-oauth-token-98765"
            run {
                val storage = createDirectoryKmpStorage("echo-test", root.absolutePath)
                storage.files.writeText(KmpStorageArea.Persistent, "cache/state.txt", "persisted-body")
                storage.scopedFiles("ext-sc").writeText(KmpStorageArea.Cache, "client.id", "cid_123")
                val kv = storage.keyValue("prefs")
                kv.putString("client_id", "abc")
                kv.putBoolean("hide_snip", true)
                storage.vault.put("scopeA", "token", secret)
                storage.vault.put("scopeB", "token", "scope-b-token")
                assertEquals("abc", kv.observeString("client_id").first())
            }

            // Re-open fresh KmpStorage on the same root directory (simulates app restart)
            val reopened = createDirectoryKmpStorage("echo-test", root.absolutePath)
            val kv2 = reopened.keyValue("prefs")
            assertEquals("abc", kv2.observeString("client_id").first())
            assertEquals("persisted-body", reopened.files.readText(KmpStorageArea.Persistent, "cache/state.txt"))
            assertEquals("cid_123", reopened.scopedFiles("ext-sc").readText(KmpStorageArea.Cache, "client.id"))
            assertEquals("abc", kv2.getString("client_id"))
            assertEquals(true, kv2.getBoolean("hide_snip"))
            assertEquals(secret, reopened.vault.get("scopeA", "token"))
            assertEquals("scope-b-token", reopened.vault.get("scopeB", "token"))

            // Verify vault ciphertext on disk does NOT contain plaintext secret
            val vaultFile = File(root, "data/vault/credentials.enc")
            assertTrue(vaultFile.isFile, "Expected encrypted vault file at ${vaultFile.absolutePath}")
            val rawText = vaultFile.readBytes().decodeToString()
            assertFalse(secret in rawText, "Vault file must not store plaintext secrets")
            assertNotEquals(secret, rawText)

            // Verify master.key POSIX permissions on POSIX hosts (Linux/macOS)
            val keyFile = File(root, "data/vault/master.key")
            assertTrue(keyFile.isFile)
            val perms = runCatching { Files.getPosixFilePermissions(keyFile.toPath()) }.getOrNull()
            if (perms != null) {
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    perms,
                )
            }

            assertTrue(reopened.vault.remove("scopeA", "token"))
            assertNull(reopened.vault.get("scopeA", "token"))
            reopened.files.clear(KmpStorageArea.Persistent)
            assertFalse(reopened.files.exists(KmpStorageArea.Persistent, "cache/state.txt"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun jvmLibSecretVaultRoundTripWhenAvailable() = runTest {
        if (!JvmLibSecretNative.isLibSecretAvailable()) return@runTest
        val pid = ProcessHandle.current().pid()
        val appId = "kmpstorage-jvm-test-$pid"
        val vault = JvmLibSecretKmpSecureVault(appId)
        try {
            assertNull(vault.get("scopeA", "missing"))
            vault.put("scopeA", "token", "jvm-secret-1")
            assertEquals("jvm-secret-1", vault.get("scopeA", "token"))

            vault.put("scopeA", "token", "jvm-secret-2")
            assertEquals("jvm-secret-2", vault.get("scopeA", "token"))

            vault.put("scopeA", "extra", "drop-me")
            vault.put("scopeB", "token", "jvm-scope-b")

            assertTrue(vault.remove("scopeA", "token"))
            assertNull(vault.get("scopeA", "token"))
            assertFalse(vault.remove("scopeA", "token"))

            vault.clearScope("scopeA")
            assertNull(vault.get("scopeA", "extra"))
            assertEquals("jvm-scope-b", vault.get("scopeB", "token"))
        } finally {
            try {
                vault.clearScope("scopeA")
            } catch (_: Throwable) {
            }
            try {
                vault.clearScope("scopeB")
            } catch (_: Throwable) {
            }
        }
    }

    @Test
    fun observesExistingAndNewlyCreatedDirectoriesWithoutPolling() = runBlocking {
        val root = Files.createTempDirectory("kmpstorage-jvm-watch-test").toFile()
        try {
            val existingDir = File(root, "existing").apply { mkdirs() }
            val futureDir = File(root, "future/nested")
            val events = Channel<KmpDirectoryChange>(Channel.UNLIMITED)
            val watchJob = launch(Dispatchers.IO) {
                observeDirectoryChanges(listOf(existingDir.absolutePath, futureDir.absolutePath)).collect {
                    events.trySend(it)
                }
            }
            try {
                delay(150.milliseconds)

                File(existingDir, "sample.ewasm").writeText("hello")
                val created = events.awaitDirectoryChange {
                    it.directory == existingDir.absolutePath && it.entryName == "sample.ewasm"
                }
                assertEquals("sample.ewasm", created.entryName)

                assertTrue(futureDir.mkdirs())
                val materialized = events.awaitDirectoryChange {
                    it.directory == futureDir.absolutePath
                }
                assertEquals(futureDir.absolutePath, materialized.directory)

                File(futureDir, "later.ewasm").writeText("world")
                val laterEvent = events.awaitDirectoryChange {
                    it.directory == futureDir.absolutePath && it.entryName == "later.ewasm"
                }
                assertEquals("later.ewasm", laterEvent.entryName)
            } finally {
                watchJob.cancel()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun Channel<KmpDirectoryChange>.awaitDirectoryChange(
        predicate: (KmpDirectoryChange) -> Boolean,
    ): KmpDirectoryChange = withTimeout(5.seconds) {
        var match: KmpDirectoryChange? = null
        while (match == null) {
            val event = receive()
            if (predicate(event)) {
                match = event
            }
        }
        match
    }
}

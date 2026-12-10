@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmpstorage

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.stat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinuxKmpStorageTest {
    @Test
    fun opensslVaultAndFilesPersistWithStrictPosixModes() = runTest {
        val tmpBase = getenv("TMPDIR")?.toKString()?.takeIf { it.isNotBlank() } ?: "/tmp"
        val root = "${tmpBase.trimEnd('/')}/kmpstorage-linux-test-${getpid()}"
        val secret = "linux-openssl-aes-gcm-secret-999"
        try {
            val s1 = createDirectoryKmpStorage("echo-linux", root)
            s1.files.writeText(KmpStorageArea.Persistent, "ext/meta.json", """{"ok":true}""")
            s1.keyValue("ui").putString("mode", "compact")
            s1.vault.put("soundcloud", "oauth_token", secret)

            val s2 = createDirectoryKmpStorage("echo-linux", root)
            assertEquals("""{"ok":true}""", s2.files.readText(KmpStorageArea.Persistent, "ext/meta.json"))
            assertEquals("compact", s2.keyValue("ui").getString("mode"))
            assertEquals(secret, s2.vault.get("soundcloud", "oauth_token"))

            val vaultPath = Path("$root/data/vault/credentials.enc")
            assertTrue(SystemFileSystem.exists(vaultPath))
            val encText = SystemFileSystem.source(vaultPath).buffered().use { it.readByteArray() }.decodeToString()
            assertFalse(secret in encText, "Encrypted Linux vault must not contain plaintext secret")

            memScoped {
                val stDir = alloc<stat>()
                assertEquals(0, stat("$root/data/vault", stDir.ptr))
                assertEquals(448u, stDir.st_mode and 511u) // 0700

                val stKey = alloc<stat>()
                assertEquals(0, stat("$root/data/vault/master.key", stKey.ptr))
                assertEquals(384u, stKey.st_mode and 511u) // 0600
            }

            assertTrue(s2.vault.remove("soundcloud", "oauth_token"))
            assertNull(createDirectoryKmpStorage("echo-linux", root).vault.get("soundcloud", "oauth_token"))
        } finally {
            platform.posix.system("rm -rf \"$root\"")
        }
    }

    @Test
    fun libSecretVaultRoundTripWhenAvailable() = runTest {
        if (!isLinuxLibSecretAvailable()) return@runTest
        val appId = "kmpstorage-linux-test-${getpid()}"
        val platformAppId = "kmpstorage-linux-platform-test-${getpid()}"
        val vault = LibSecretKmpSecureVault(appId)
        val platformStorage = createPlatformKmpStorage(platformAppId)
        try {
            assertNull(vault.get("scopeA", "missing"))
            vault.put("scopeA", "token", "secret-1")
            assertEquals("secret-1", vault.get("scopeA", "token"))

            vault.put("scopeA", "token", "secret-2")
            assertEquals("secret-2", vault.get("scopeA", "token"))

            vault.put("scopeA", "extra", "keep-until-clear")
            vault.put("scopeB", "token", "other-scope")

            assertTrue(vault.remove("scopeA", "token"))
            assertNull(vault.get("scopeA", "token"))
            assertFalse(vault.remove("scopeA", "token"))

            vault.clearScope("scopeA")
            assertNull(vault.get("scopeA", "extra"))
            assertEquals("other-scope", vault.get("scopeB", "token"))

            assertTrue(platformStorage.vault is LibSecretKmpSecureVault)
            platformStorage.vault.put("sc", "oauth", "platform-secret")
            assertEquals("platform-secret", platformStorage.vault.get("sc", "oauth"))
        } finally {
            try {
                vault.clearScope("scopeA")
            } catch (_: Throwable) {
            }
            try {
                vault.clearScope("scopeB")
            } catch (_: Throwable) {
            }
            try {
                platformStorage.vault.clearScope("sc")
            } catch (_: Throwable) {
            }
        }
    }
}

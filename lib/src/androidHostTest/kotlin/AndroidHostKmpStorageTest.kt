package dev.brahmkshatriya.kmpstorage

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidHostKmpStorageTest {
    @Test
    fun directoryKmpStoragePersistsAndEncryptsVault() = runTest {
        val root = Files.createTempDirectory("kmpstorage-android-host-test").toFile()
        try {
            val secret = "android-host-secret-token"
            val s1 = createDirectoryKmpStorage("echo-android", root.absolutePath)
            s1.files.writeText(KmpStorageArea.Temporary, "tmp.txt", "temp-val")
            s1.keyValue("settings").putInt("bitrate", 320)
            s1.vault.put("sc", "refresh", secret)

            val s2 = createDirectoryKmpStorage("echo-android", root.absolutePath)
            assertEquals("temp-val", s2.files.readText(KmpStorageArea.Temporary, "tmp.txt"))
            assertEquals(320, s2.keyValue("settings").getInt("bitrate"))
            assertEquals(secret, s2.vault.get("sc", "refresh"))

            val vaultBytes = File(root, "data/vault/credentials.enc").readBytes()
            assertFalse(secret in vaultBytes.decodeToString())

            s2.vault.clearScope("sc")
            assertNull(createDirectoryKmpStorage("echo-android", root.absolutePath).vault.get("sc", "refresh"))
            assertTrue(s2.files.delete(KmpStorageArea.Temporary, "tmp.txt"))
            assertFalse(s2.files.exists(KmpStorageArea.Temporary, "tmp.txt"))
        } finally {
            root.deleteRecursively()
        }
    }
}

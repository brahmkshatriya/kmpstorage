package dev.brahmkshatriya.kmpstorage

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KmpStorageCommonTest {
    @Test
    fun rejectsUnsafePathsAndAppIds() {
        assertFailsWith<IllegalArgumentException> { KmpStoragePaths.sanitizeAppId("") }
        assertFailsWith<IllegalArgumentException> { KmpStoragePaths.sanitizeAppId("a/b") }
        assertFailsWith<IllegalArgumentException> { KmpStoragePaths.sanitizeAppId("..") }
        assertFailsWith<IllegalArgumentException> { KmpStoragePaths.sanitizeRelativePath("") }
        assertFailsWith<IllegalArgumentException> { KmpStoragePaths.sanitizeRelativePath("/etc/passwd") }
        assertFailsWith<IllegalArgumentException> { KmpStoragePaths.sanitizeRelativePath("foo/../bar") }
        assertFailsWith<IllegalArgumentException> { KmpStoragePaths.sanitizeRelativePath("a\u0000b") }
        assertEquals("nested/file.txt", KmpStoragePaths.sanitizeRelativePath("nested\\./file.txt"))
    }

    @Test
    fun inMemoryFilesKvFlowAndVaultAreIsolatedAndFunctional() = runTest {
        val storage = InMemoryKmpStorage("test-app")
        val extA = storage.scopedFiles("ext-a")
        val extB = storage.scopedFiles("ext-b")

        extA.writeText(KmpStorageArea.Persistent, "dir/hello.txt", "world")
        assertTrue(extA.exists(KmpStorageArea.Persistent, "dir/hello.txt"))
        assertFalse(extB.exists(KmpStorageArea.Persistent, "dir/hello.txt"))
        assertEquals("world", extA.readText(KmpStorageArea.Persistent, "dir/hello.txt"))
        assertEquals(listOf("dir"), extA.list(KmpStorageArea.Persistent))
        assertEquals(listOf("hello.txt"), extA.list(KmpStorageArea.Persistent, "dir"))

        val bytes = byteArrayOf(1, 2, 3, 4)
        storage.files.writeBytes(KmpStorageArea.Cache, "blob.bin", bytes)
        assertContentEquals(bytes, storage.files.readBytes(KmpStorageArea.Cache, "blob.bin"))
        storage.files.clear(KmpStorageArea.Cache)
        assertNull(storage.files.readBytes(KmpStorageArea.Cache, "blob.bin"))

        val kv = storage.keyValue("settings")
        val observed = mutableListOf<String?>()
        val job = launch {
            kv.observeString("theme").collect { observed += it }
        }
        assertNull(kv.observeString("theme").first())
        kv.putString("theme", "dark")
        kv.putBoolean("hd", true)
        kv.putInt("limit", 42)
        kv.putLong("ts", 123456789L)
        kv.putDouble("gain", 1.5)
        assertEquals("dark", kv.observeString("theme").first())
        assertEquals(true, kv.getBoolean("hd"))
        assertEquals(42, kv.getInt("limit"))
        assertEquals(123456789L, kv.getLong("ts"))
        assertEquals(1.5, kv.getDouble("gain"))
        assertTrue(kv.remove("theme"))
        assertNull(kv.getString("theme"))
        job.cancel()

        storage.vault.put("ext:sc", "oauth", "secret-token")
        storage.vault.put("ext:yt", "oauth", "other-token")
        assertEquals("secret-token", storage.vault.get("ext:sc", "oauth"))
        assertEquals("other-token", storage.vault.get("ext:yt", "oauth"))
        storage.vault.clearScope("ext:sc")
        assertNull(storage.vault.get("ext:sc", "oauth"))
        assertEquals("other-token", storage.vault.get("ext:yt", "oauth"))
    }

    @Test
    fun inMemoryFileStorageEmitsDirectoryChanges() = runTest {
        val storage = InMemoryKmpStorage("watch-test")
        val ext = storage.scopedFiles("packages")

        val created = async { ext.observeChanges(KmpStorageArea.Persistent).first() }
        testScheduler.runCurrent()
        ext.writeText(KmpStorageArea.Persistent, "demo.ewasm", "payload")
        assertEquals("demo.ewasm", created.await().entryName)

        val deleted = async { ext.observeChanges(KmpStorageArea.Persistent).first() }
        testScheduler.runCurrent()
        assertTrue(ext.delete(KmpStorageArea.Persistent, "demo.ewasm"))
        assertEquals("demo.ewasm", deleted.await().entryName)
    }
}

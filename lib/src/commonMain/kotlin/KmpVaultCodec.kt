package dev.brahmkshatriya.kmpstorage

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal interface KmpVaultCipher {
    suspend fun encrypt(plaintext: ByteArray): ByteArray

    suspend fun decrypt(ciphertext: ByteArray): ByteArray
}

internal object KmpVaultCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
    }

    fun encodeKv(map: Map<String, String>): ByteArray =
        json.encodeToString(map).encodeToByteArray()

    fun decodeKv(bytes: ByteArray): MutableMap<String, String> =
        if (bytes.isEmpty()) {
            linkedMapOf()
        } else {
            try {
                json.decodeFromString<Map<String, String>>(bytes.decodeToString()).toMutableMap()
            } catch (e: SerializationException) {
                throw IllegalStateException("Corrupted kmpstorage key-value store data", e)
            }
        }

    fun encodeVault(map: Map<String, Map<String, String>>): ByteArray =
        json.encodeToString(map).encodeToByteArray()

    fun decodeVault(bytes: ByteArray): MutableMap<String, MutableMap<String, String>> =
        if (bytes.isEmpty()) {
            linkedMapOf()
        } else {
            json.decodeFromString<Map<String, Map<String, String>>>(bytes.decodeToString())
                .mapValuesTo(linkedMapOf()) { entry -> entry.value.toMutableMap() }
        }
}

internal class FileBackedKmpKeyValueStore(
    private val files: KmpFileStorage,
    private val relativePath: String,
) : KmpKeyValueStore {
    private val lock = Mutex()
    private val state = MutableStateFlow<Map<String, String>>(emptyMap())
    private var loaded = false

    private suspend fun ensureLoadedLocked(): MutableMap<String, String> {
        if (!loaded) {
            val raw = files.readBytes(KmpStorageArea.Persistent, relativePath)
            val initial = if (raw == null) linkedMapOf() else KmpVaultCodec.decodeKv(raw)
            state.value = initial.toMap()
            loaded = true
            return initial
        }
        return state.value.toMutableMap()
    }

    private suspend fun persistLocked(updated: Map<String, String>) {
        withContext(NonCancellable) {
            if (updated.isEmpty()) {
                files.delete(KmpStorageArea.Persistent, relativePath)
            } else {
                files.writeBytes(KmpStorageArea.Persistent, relativePath, KmpVaultCodec.encodeKv(updated))
            }
            state.value = updated.toMap()
        }
    }

    override suspend fun getString(key: String): String? = lock.withLock {
        ensureLoadedLocked()[key]
    }

    override suspend fun putString(key: String, value: String) {
        lock.withLock {
            val current = ensureLoadedLocked()
            if (current[key] == value) return
            current[key] = value
            persistLocked(current)
        }
    }

    override suspend fun getAll(): Map<String, String> = lock.withLock {
        ensureLoadedLocked().toMap()
    }

    override suspend fun remove(key: String): Boolean = lock.withLock {
        val current = ensureLoadedLocked()
        val removed = current.remove(key) != null
        if (removed) {
            persistLocked(current)
        }
        removed
    }

    override suspend fun clear() {
        lock.withLock {
            withContext(NonCancellable) {
                files.delete(KmpStorageArea.Persistent, relativePath)
                loaded = true
                state.value = emptyMap()
            }
        }
    }

    override fun observeAll(): Flow<Map<String, String>> = flow {
        lock.withLock { ensureLoadedLocked() }
        emitAll(state)
    }
}

internal class EncryptedFileKmpSecureVault(
    private val files: KmpFileStorage,
    private val relativePath: String,
    private val cipher: KmpVaultCipher,
) : KmpSecureVault {
    private val lock = Mutex()

    private suspend fun loadMapLocked(): MutableMap<String, MutableMap<String, String>> {
        val encrypted = files.readBytes(KmpStorageArea.Persistent, relativePath) ?: return linkedMapOf()
        val plaintext = cipher.decrypt(encrypted)
        return KmpVaultCodec.decodeVault(plaintext)
    }

    private suspend fun persistLocked(map: Map<String, Map<String, String>>) {
        if (map.isEmpty()) {
            files.delete(KmpStorageArea.Persistent, relativePath)
        } else {
            val encrypted = cipher.encrypt(KmpVaultCodec.encodeVault(map))
            files.writeBytes(KmpStorageArea.Persistent, relativePath, encrypted)
        }
    }

    override suspend fun get(scope: String, key: String): String? = lock.withLock {
        loadMapLocked()[scope]?.get(key)
    }

    override suspend fun put(scope: String, key: String, value: String) {
        lock.withLock {
            val data = loadMapLocked()
            val scopeMap = data.getOrPut(scope) { linkedMapOf() }
            if (scopeMap[key] == value) return
            scopeMap[key] = value
            persistLocked(data)
        }
    }

    override suspend fun remove(scope: String, key: String): Boolean = lock.withLock {
        val data = loadMapLocked()
        val scopeMap = data[scope] ?: return false
        val removed = scopeMap.remove(key) != null
        if (removed) {
            if (scopeMap.isEmpty()) {
                data.remove(scope)
            }
            persistLocked(data)
        }
        removed
    }

    override suspend fun clearScope(scope: String) {
        lock.withLock {
            val data = loadMapLocked()
            if (data.remove(scope) != null) {
                persistLocked(data)
            }
        }
    }
}

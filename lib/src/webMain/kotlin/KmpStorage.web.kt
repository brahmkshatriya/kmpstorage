package dev.brahmkshatriya.kmpstorage

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64

internal expect object WebStorageBridge {
    suspend fun readFileBase64(appId: String, areaKey: String, relativePath: String): String?

    suspend fun writeFileBase64(appId: String, areaKey: String, relativePath: String, base64: String)

    suspend fun deleteFile(appId: String, areaKey: String, relativePath: String): Boolean

    suspend fun existsFile(appId: String, areaKey: String, relativePath: String): Boolean

    suspend fun listFiles(appId: String, areaKey: String, relativeDir: String): List<String>

    suspend fun clearArea(appId: String, areaKey: String, relativePrefix: String)

    suspend fun readVaultBlobBase64(appId: String, entryKey: String): String?

    suspend fun writeVaultBlobBase64(appId: String, entryKey: String, base64: String)

    suspend fun deleteVaultBlob(appId: String, entryKey: String): Boolean
}

private fun KmpStorageArea.areaKey(): String = when (this) {
    KmpStorageArea.Persistent -> "data"
    KmpStorageArea.Cache -> "cache"
    KmpStorageArea.Temporary -> "tmp"
}

internal class WebKmpFileStorage(
    private val appId: String,
    private val prefix: String = "",
    private val lock: Mutex = Mutex(),
    private val mutations: MutableSharedFlow<StorageMutationEvent> = MutableSharedFlow(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    ),
) : KmpFileStorage {
    override suspend fun readBytes(area: KmpStorageArea, path: String): ByteArray? = lock.withLock {
        val clean = KmpStoragePaths.joinRelative(prefix, path)
        val encoded = WebStorageBridge.readFileBase64(appId, area.areaKey(), clean) ?: return@withLock null
        if (encoded.isEmpty()) ByteArray(0) else Base64.decode(encoded)
    }

    override suspend fun writeBytes(area: KmpStorageArea, path: String, bytes: ByteArray) {
        lock.withLock {
            withContext(NonCancellable) {
                val clean = KmpStoragePaths.joinRelative(prefix, path)
                val encoded = if (bytes.isEmpty()) "" else Base64.encode(bytes)
                WebStorageBridge.writeFileBase64(appId, area.areaKey(), clean, encoded)
                mutations.tryEmit(StorageMutationEvent(area = area, path = clean))
            }
        }
    }

    override suspend fun delete(area: KmpStorageArea, path: String): Boolean = lock.withLock {
        withContext(NonCancellable) {
            val clean = KmpStoragePaths.joinRelative(prefix, path)
            val removed = WebStorageBridge.deleteFile(appId, area.areaKey(), clean)
            if (removed) {
                mutations.tryEmit(StorageMutationEvent(area = area, path = clean))
            }
            removed
        }
    }

    override suspend fun exists(area: KmpStorageArea, path: String): Boolean = lock.withLock {
        val clean = KmpStoragePaths.joinRelative(prefix, path)
        WebStorageBridge.existsFile(appId, area.areaKey(), clean)
    }

    override suspend fun list(area: KmpStorageArea, dir: String): List<String> = lock.withLock {
        val clean = KmpStoragePaths.joinRelative(prefix, dir, allowEmpty = true)
        WebStorageBridge.listFiles(appId, area.areaKey(), clean)
    }

    override suspend fun clear(area: KmpStorageArea) {
        lock.withLock {
            withContext(NonCancellable) {
                WebStorageBridge.clearArea(appId, area.areaKey(), prefix)
                val dirPrefix = if (prefix.isEmpty()) "" else "$prefix/"
                mutations.tryEmit(StorageMutationEvent(area = area, clearedPrefix = dirPrefix))
            }
        }
    }

    override fun observeChanges(area: KmpStorageArea, dir: String): Flow<KmpDirectoryChange> {
        val cleanDir = KmpStoragePaths.joinRelative(prefix, dir, allowEmpty = true)
        return mutations.mapNotNull { it.toDirectoryChangeOrNull(area, cleanDir) }
    }
}

private class WebVaultFileProxy(
    private val appId: String,
) : KmpFileStorage {
    override suspend fun readBytes(area: KmpStorageArea, path: String): ByteArray? {
        val encoded = WebStorageBridge.readVaultBlobBase64(appId, KmpStoragePaths.sanitizeRelativePath(path)) ?: return null
        return if (encoded.isEmpty()) ByteArray(0) else Base64.decode(encoded)
    }

    override suspend fun writeBytes(area: KmpStorageArea, path: String, bytes: ByteArray) {
        val encoded = if (bytes.isEmpty()) "" else Base64.encode(bytes)
        WebStorageBridge.writeVaultBlobBase64(appId, KmpStoragePaths.sanitizeRelativePath(path), encoded)
    }

    override suspend fun delete(area: KmpStorageArea, path: String): Boolean =
        WebStorageBridge.deleteVaultBlob(appId, KmpStoragePaths.sanitizeRelativePath(path))

    override suspend fun exists(area: KmpStorageArea, path: String): Boolean =
        WebStorageBridge.readVaultBlobBase64(appId, KmpStoragePaths.sanitizeRelativePath(path)) != null

    override suspend fun list(area: KmpStorageArea, dir: String): List<String> = emptyList()

    override suspend fun clear(area: KmpStorageArea) {}
}

/**
 * Web [KmpSecureVault] stores encrypted JSON map entries in browser IndexedDB using Web Crypto
 * `AES-GCM` with a non-extractable `CryptoKey` managed by [WebStorageBridge].
 */
private class WebKmpSecureVault(
    appId: String,
) : KmpSecureVault {
    private val lock = Mutex()
    private val proxy = WebVaultFileProxy(appId)

    private suspend fun loadMapLocked(): MutableMap<String, MutableMap<String, String>> {
        val bytes = proxy.readBytes(KmpStorageArea.Persistent, "credentials.enc") ?: return linkedMapOf()
        return KmpVaultCodec.decodeVault(bytes)
    }

    private suspend fun persistLocked(map: Map<String, Map<String, String>>) {
        withContext(NonCancellable) {
            if (map.isEmpty()) {
                proxy.delete(KmpStorageArea.Persistent, "credentials.enc")
            } else {
                proxy.writeBytes(KmpStorageArea.Persistent, "credentials.enc", KmpVaultCodec.encodeVault(map))
            }
        }
    }

    override suspend fun get(scope: String, key: String): String? = lock.withLock {
        loadMapLocked()[scope]?.get(key)
    }

    override suspend fun put(scope: String, key: String, value: String) {
        lock.withLock {
            withContext(NonCancellable) {
                val data = loadMapLocked()
                val scopeMap = data.getOrPut(scope) { linkedMapOf() }
                if (scopeMap[key] == value) return@withContext
                scopeMap[key] = value
                persistLocked(data)
            }
        }
    }

    override suspend fun remove(scope: String, key: String): Boolean = lock.withLock {
        withContext(NonCancellable) {
            val data = loadMapLocked()
            val scopeMap = data[scope] ?: return@withContext false
            val removed = scopeMap.remove(key) != null
            if (removed) {
                if (scopeMap.isEmpty()) data.remove(scope)
                persistLocked(data)
            }
            removed
        }
    }

    override suspend fun clearScope(scope: String) {
        lock.withLock {
            withContext(NonCancellable) {
                val data = loadMapLocked()
                if (data.remove(scope) != null) {
                    persistLocked(data)
                }
            }
        }
    }
}

@OptIn(ExperimentalAtomicApi::class)
internal class WebKmpStorage(
    appId: String,
) : KmpStorage {
    override val appId: String = KmpStoragePaths.sanitizeAppId(appId)

    // Relative OPFS-safe paths without leading slash for direct compatibility with browser OPFS and wasmtime-kmp.
    override val dirs: KmpAppDirs = KmpAppDirs(
        dataDir = "${this.appId}/data",
        cacheDir = "${this.appId}/cache",
        tempDir = "${this.appId}/tmp",
        configDir = "${this.appId}/config",
    )

    private val sharedLock = Mutex()
    private val fileMutations = MutableSharedFlow<StorageMutationEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val files: KmpFileStorage = WebKmpFileStorage(this.appId, prefix = "files", lock = sharedLock, mutations = fileMutations)
    private val kvFiles: KmpFileStorage = WebKmpFileStorage(this.appId, prefix = "kv", lock = sharedLock)
    override val vault: KmpSecureVault = WebKmpSecureVault(this.appId)
    private val kvStores = AtomicReference<Map<String, FileBackedKmpKeyValueStore>>(emptyMap())

    override fun scopedFiles(namespace: String): KmpFileStorage {
        val clean = KmpStoragePaths.sanitizeNamespace(namespace)
        return WebKmpFileStorage(appId, prefix = "files/$clean", lock = sharedLock, mutations = fileMutations)
    }

    override fun keyValue(namespace: String): KmpKeyValueStore {
        val clean = KmpStoragePaths.sanitizeNamespace(namespace).replace('/', '_')
        return kvStores.getOrCreateStore(clean) {
            FileBackedKmpKeyValueStore(kvFiles, "$clean.json")
        }
    }
}

public actual fun createPlatformKmpStorage(appId: String): KmpStorage = WebKmpStorage(appId)

public actual fun observeDirectoryChanges(directories: Collection<String>): Flow<KmpDirectoryChange> =
    emptyFlow()

internal val WEB_STORAGE_JS_HELPER: String = """
(() => {
    const dbCache = new Map();
    const memMap = new Map();

    const base64ToBytes = (b64) => {
        if (!b64) return new Uint8Array(0);
        const bin = atob(b64);
        const out = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
        return out;
    };
    const bytesToBase64 = (bytes) => {
        if (!bytes || bytes.length === 0) return "";
        let bin = "";
        const chunk = 0x8000;
        for (let i = 0; i < bytes.length; i += chunk) {
            bin += String.fromCharCode(...bytes.subarray(i, i + chunk));
        }
        return btoa(bin);
    };
    const hasOpfs = () =>
        typeof navigator !== "undefined" &&
        navigator.storage &&
        typeof navigator.storage.getDirectory === "function";

    const openDb = (appId) => {
        const dbName = "kmpstorage:" + appId;
        if (dbCache.has(dbName)) return dbCache.get(dbName);
        if (typeof indexedDB === "undefined") return Promise.resolve(null);
        const promise = new Promise((resolve, reject) => {
            const req = indexedDB.open(dbName, 1);
            req.onupgradeneeded = () => {
                const db = req.result;
                if (!db.objectStoreNames.contains("files")) db.createObjectStore("files");
                if (!db.objectStoreNames.contains("vault")) db.createObjectStore("vault");
                if (!db.objectStoreNames.contains("keys")) db.createObjectStore("keys");
            };
            req.onsuccess = () => {
                const db = req.result;
                db.onclose = () => {
                    if (dbCache.get(dbName) === promise) dbCache.delete(dbName);
                };
                resolve(db);
            };
            req.onerror = () => {
                if (dbCache.get(dbName) === promise) dbCache.delete(dbName);
                reject(req.error);
            };
        });
        dbCache.set(dbName, promise);
        return promise;
    };

    const idbGet = async (appId, storeName, key) => {
        const db = await openDb(appId);
        if (!db) return memMap.get(appId + ":" + storeName + ":" + key) ?? null;
        return new Promise((resolve, reject) => {
            const tx = db.transaction(storeName, "readonly");
            const req = tx.objectStore(storeName).get(key);
            req.onsuccess = () => resolve(req.result ?? null);
            req.onerror = () => reject(req.error);
        });
    };

    const idbPut = async (appId, storeName, key, value) => {
        const db = await openDb(appId);
        if (!db) { memMap.set(appId + ":" + storeName + ":" + key, value); return; }
        return new Promise((resolve, reject) => {
            const tx = db.transaction(storeName, "readwrite");
            tx.objectStore(storeName).put(value, key);
            tx.oncomplete = () => resolve(undefined);
            tx.onerror = () => reject(tx.error);
        });
    };

    const idbDelete = async (appId, storeName, key) => {
        const db = await openDb(appId);
        if (!db) return memMap.delete(appId + ":" + storeName + ":" + key);
        const existing = await idbGet(appId, storeName, key);
        if (existing == null) return false;
        return new Promise((resolve, reject) => {
            const tx = db.transaction(storeName, "readwrite");
            tx.objectStore(storeName).delete(key);
            tx.oncomplete = () => resolve(true);
            tx.onerror = () => reject(tx.error);
        });
    };

    const idbKeys = async (appId, storeName) => {
        const db = await openDb(appId);
        if (!db) {
            const prefix = appId + ":" + storeName + ":";
            return [...memMap.keys()].filter(k => k.startsWith(prefix)).map(k => k.slice(prefix.length));
        }
        return new Promise((resolve, reject) => {
            const tx = db.transaction(storeName, "readonly");
            const req = tx.objectStore(storeName).getAllKeys();
            req.onsuccess = () => resolve(req.result || []);
            req.onerror = () => reject(req.error);
        });
    };

    const opfsAreaDir = async (appId, areaKey, create) => {
        let dir = await navigator.storage.getDirectory();
        for (const seg of ["kmpstorage", appId, areaKey]) {
            dir = await dir.getDirectoryHandle(seg, { create });
        }
        return dir;
    };

    const splitParts = (rel) => rel ? rel.split("/").filter(Boolean) : [];

    const opfsNavigateDir = async (root, parts, create) => {
        let cur = root;
        for (const part of parts) {
            cur = await cur.getDirectoryHandle(part, { create });
        }
        return cur;
    };

    const getOrCreateCryptoKey = async (appId) => {
        let key = await idbGet(appId, "keys", "master");
        if (key) return key;
        key = await crypto.subtle.generateKey(
            { name: "AES-GCM", length: 256 },
            false,
            ["encrypt", "decrypt"]
        );
        await idbPut(appId, "keys", "master", key);
        return key;
    };

    return {
        readFileBase64: async (appId, areaKey, relPath) => {
            if (hasOpfs()) {
                try {
                    const parts = splitParts(relPath);
                    const fileName = parts.pop();
                    let dir = await opfsAreaDir(appId, areaKey, false);
                    dir = await opfsNavigateDir(dir, parts, false);
                    const fh = await dir.getFileHandle(fileName, { create: false });
                    const file = await fh.getFile();
                    const buf = new Uint8Array(await file.arrayBuffer());
                    return bytesToBase64(buf);
                } catch (e) {
                    if (e && (e.name === "NotFoundError" || e.name === "TypeMismatchError")) return null;
                }
            }
            return await idbGet(appId, "files", areaKey + "/" + relPath);
        },
        writeFileBase64: async (appId, areaKey, relPath, b64) => {
            if (hasOpfs()) {
                try {
                    const parts = splitParts(relPath);
                    const fileName = parts.pop();
                    let dir = await opfsAreaDir(appId, areaKey, true);
                    dir = await opfsNavigateDir(dir, parts, true);
                    const fh = await dir.getFileHandle(fileName, { create: true });
                    const writable = await fh.createWritable();
                    await writable.write(base64ToBytes(b64));
                    await writable.close();
                    return;
                } catch (_) {
                }
            }
            await idbPut(appId, "files", areaKey + "/" + relPath, b64);
        },
        deleteFile: async (appId, areaKey, relPath) => {
            if (hasOpfs()) {
                try {
                    const parts = splitParts(relPath);
                    const targetName = parts.pop();
                    let dir = await opfsAreaDir(appId, areaKey, false);
                    dir = await opfsNavigateDir(dir, parts, false);
                    await dir.removeEntry(targetName, { recursive: true });
                    return true;
                } catch (e) {
                    if (e && e.name === "NotFoundError") return false;
                }
            }
            const prefix = areaKey + "/" + relPath;
            let deleted = await idbDelete(appId, "files", prefix);
            const allKeys = await idbKeys(appId, "files");
            for (const k of allKeys) {
                if (typeof k === "string" && k.startsWith(prefix + "/")) {
                    if (await idbDelete(appId, "files", k)) deleted = true;
                }
            }
            return deleted;
        },
        existsFile: async (appId, areaKey, relPath) => {
            if (hasOpfs()) {
                try {
                    const parts = splitParts(relPath);
                    const targetName = parts.pop();
                    let dir = await opfsAreaDir(appId, areaKey, false);
                    dir = await opfsNavigateDir(dir, parts, false);
                    try {
                        await dir.getFileHandle(targetName, { create: false });
                        return true;
                    } catch (_) {
                        await dir.getDirectoryHandle(targetName, { create: false });
                        return true;
                    }
                } catch (e) {
                    if (e && e.name === "NotFoundError") return false;
                }
            }
            const exact = await idbGet(appId, "files", areaKey + "/" + relPath);
            if (exact != null) return true;
            const prefix = areaKey + "/" + relPath + "/";
            const allKeys = await idbKeys(appId, "files");
            return allKeys.some(k => typeof k === "string" && k.startsWith(prefix));
        },
        listFiles: async (appId, areaKey, relDir) => {
            if (hasOpfs()) {
                try {
                    const parts = splitParts(relDir);
                    let dir = await opfsAreaDir(appId, areaKey, false);
                    dir = await opfsNavigateDir(dir, parts, false);
                    const names = [];
                    for await (const [name] of dir.entries()) names.push(name);
                    names.sort();
                    return names.join("\n");
                } catch (e) {
                    if (e && (e.name === "NotFoundError" || e.name === "TypeMismatchError")) return "";
                }
            }
            const cleanPrefix = relDir ? (areaKey + "/" + relDir + "/") : (areaKey + "/");
            const allKeys = await idbKeys(appId, "files");
            const names = new Set();
            for (const k of allKeys) {
                if (typeof k === "string" && k.startsWith(cleanPrefix)) {
                    const next = k.slice(cleanPrefix.length).split("/")[0];
                    if (next) names.add(next);
                }
            }
            return [...names].sort().join("\n");
        },
        clearArea: async (appId, areaKey, relPrefix) => {
            if (hasOpfs()) {
                try {
                    if (!relPrefix) {
                        let base = await navigator.storage.getDirectory();
                        base = await base.getDirectoryHandle("kmpstorage", { create: false });
                        base = await base.getDirectoryHandle(appId, { create: false });
                        await base.removeEntry(areaKey, { recursive: true });
                        return;
                    }
                    const parts = splitParts(relPrefix);
                    const targetName = parts.pop();
                    let dir = await opfsAreaDir(appId, areaKey, false);
                    dir = await opfsNavigateDir(dir, parts, false);
                    await dir.removeEntry(targetName, { recursive: true });
                    return;
                } catch (_) {
                }
            }
            const cleanPrefix = relPrefix ? (areaKey + "/" + relPrefix + "/") : (areaKey + "/");
            const allKeys = await idbKeys(appId, "files");
            for (const k of allKeys) {
                if (typeof k === "string" && k.startsWith(cleanPrefix)) {
                    await idbDelete(appId, "files", k);
                }
            }
        },
        readVaultBlobBase64: async (appId, entryKey) => {
            const raw = await idbGet(appId, "vault", entryKey);
            if (!raw) return null;
            if (typeof crypto !== "undefined" && crypto.subtle && typeof raw === "object" && raw.iv && raw.ct) {
                const key = await getOrCreateCryptoKey(appId);
                const plainBuf = await crypto.subtle.decrypt(
                    { name: "AES-GCM", iv: base64ToBytes(raw.iv) },
                    key,
                    base64ToBytes(raw.ct)
                );
                return bytesToBase64(new Uint8Array(plainBuf));
            }
            return typeof raw === "string" ? raw : null;
        },
        writeVaultBlobBase64: async (appId, entryKey, b64) => {
            if (typeof crypto !== "undefined" && crypto.subtle) {
                const key = await getOrCreateCryptoKey(appId);
                const iv = crypto.getRandomValues(new Uint8Array(12));
                const ctBuf = await crypto.subtle.encrypt(
                    { name: "AES-GCM", iv },
                    key,
                    base64ToBytes(b64)
                );
                await idbPut(appId, "vault", entryKey, {
                    iv: bytesToBase64(iv),
                    ct: bytesToBase64(new Uint8Array(ctBuf))
                });
            } else {
                await idbPut(appId, "vault", entryKey, b64);
            }
        },
        deleteVaultBlob: async (appId, entryKey) => {
            return await idbDelete(appId, "vault", entryKey);
        }
    };
})()
""".trimIndent()

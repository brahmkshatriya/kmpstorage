package dev.brahmkshatriya.kmpstorage

import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Path as NioPath
import java.nio.file.Paths
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

private data class JvmWatchBinding(
    val targetPath: String,
    val watchedPath: String,
    val isDirect: Boolean,
)

private fun processJvmWatchEvents(
    events: List<WatchEvent<*>>,
    bindings: List<JvmWatchBinding>,
    pendingChanges: MutableSet<KmpDirectoryChange>,
): Boolean {
    var needsRefresh = false
    for (event in events) {
        if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
            needsRefresh = true
            for (binding in bindings) {
                val (targetPath, _, isDirect) = binding
                if (isDirect) {
                    pendingChanges += KmpDirectoryChange(directory = targetPath, entryName = null)
                }
            }
            continue
        }
        val entryName = (event.context() as? NioPath)?.fileName?.toString()
        if (applyJvmWatchBindings(entryName, bindings, pendingChanges)) {
            needsRefresh = true
        }
    }
    return needsRefresh
}

private fun applyJvmWatchBindings(
    entryName: String?,
    bindings: List<JvmWatchBinding>,
    pendingChanges: MutableSet<KmpDirectoryChange>,
): Boolean {
    var needsRefresh = false
    for (binding in bindings) {
        val (targetPath, watchedPath, isDirect) = binding
        if (isDirect) {
            if (entryName != null && entryName.startsWith(KMP_STORAGE_TEMP_FILE_PREFIX)) continue
            pendingChanges += KmpDirectoryChange(directory = targetPath, entryName = entryName)
        } else if (isExistingDirectory(targetPath) || nearestExistingDirectory(targetPath) != watchedPath) {
            needsRefresh = true
        }
    }
    return needsRefresh
}

private fun handleInvalidatedJvmWatchKey(
    key: WatchKey,
    bindings: List<JvmWatchBinding>,
    bindingsByKey: MutableMap<WatchKey, List<JvmWatchBinding>>,
    keyByPath: MutableMap<String, WatchKey>,
    pendingChanges: MutableSet<KmpDirectoryChange>,
) {
    bindingsByKey.remove(key)
    for (binding in bindings) {
        val (targetPath, watchedPath, isDirect) = binding
        keyByPath.remove(watchedPath)
        if (isDirect) {
            pendingChanges += KmpDirectoryChange(directory = targetPath, entryName = null)
        }
    }
}

public actual fun observeDirectoryChanges(directories: Collection<String>): Flow<KmpDirectoryChange> = callbackFlow {
    val targets = directories.mapNotNull(::normalizeWatchDirectoryPath).distinct()
    if (targets.isEmpty()) {
        close()
        return@callbackFlow
    }

    val watchService = runCatching { FileSystems.getDefault().newWatchService() }.getOrNull()
    if (watchService == null) {
        close()
        return@callbackFlow
    }

    val watcherJob = launch(Dispatchers.IO) {
        val bindingsByKey = mutableMapOf<WatchKey, List<JvmWatchBinding>>()
        val keyByPath = mutableMapOf<String, WatchKey>()
        val directTargetPaths = mutableSetOf<String>()

        fun refreshWatches(initial: Boolean): List<KmpDirectoryChange> {
            val desiredByPath = linkedMapOf<String, MutableList<JvmWatchBinding>>()
            val newlyMaterialized = mutableListOf<KmpDirectoryChange>()
            val nextDirect = mutableSetOf<String>()

            for (target in targets) {
                val direct = isExistingDirectory(target)
                val watchedPath = if (direct) {
                    nextDirect += target
                    if (!initial && target !in directTargetPaths) {
                        newlyMaterialized += KmpDirectoryChange(directory = target, entryName = null)
                    }
                    target
                } else {
                    nearestExistingDirectory(target) ?: continue
                }
                desiredByPath.getOrPut(watchedPath) { mutableListOf() }.add(
                    JvmWatchBinding(
                        targetPath = target,
                        watchedPath = watchedPath,
                        isDirect = direct,
                    ),
                )
            }
            directTargetPaths.clear()
            directTargetPaths.addAll(nextDirect)

            val stalePaths = keyByPath.keys.filter { it !in desiredByPath }
            for (stalePath in stalePaths) {
                val key = keyByPath.remove(stalePath) ?: continue
                bindingsByKey.remove(key)
                key.cancel()
            }

            for ((key, value) in desiredByPath) {
                val existingKey = keyByPath[key]
                if (existingKey != null && existingKey.isValid) {
                    bindingsByKey[existingKey] = value
                    continue
                }
                val newKey = runCatching {
                    Paths.get(key).register(
                        watchService,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.ENTRY_DELETE,
                        StandardWatchEventKinds.OVERFLOW,
                    )
                }.getOrNull()
                if (newKey != null) {
                    keyByPath[key] = newKey
                    bindingsByKey[newKey] = value
                } else {
                    keyByPath.remove(key)
                }
            }
            return newlyMaterialized
        }

        try {
            refreshWatches(initial = true)
            while (true) {
                val key = try {
                    watchService.take()
                } catch (_: ClosedWatchServiceException) {
                    break
                } catch (_: InterruptedException) {
                    break
                }

                val bindings = bindingsByKey[key].orEmpty()
                val pendingChanges = linkedSetOf<KmpDirectoryChange>()
                var needsRefresh = processJvmWatchEvents(key.pollEvents(), bindings, pendingChanges)

                val stillValid = key.reset()
                if (!stillValid) {
                    needsRefresh = true
                    handleInvalidatedJvmWatchKey(key, bindings, bindingsByKey, keyByPath, pendingChanges)
                }

                if (needsRefresh) {
                    pendingChanges += refreshWatches(initial = false)
                }
                for (change in pendingChanges) {
                    trySend(change)
                }
            }
        } finally {
            for (key in keyByPath.values) {
                key.cancel()
            }
            keyByPath.clear()
            bindingsByKey.clear()
            try {
                watchService.close()
            } catch (_: Throwable) {
            }
        }
    }

    awaitClose {
        try {
            watchService.close()
        } catch (_: Throwable) {
        }
        watcherJob.cancel()
    }
}

package dev.brahmkshatriya.kmpstorage

import android.os.Build
import android.os.FileObserver
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

private const val ANDROID_DIRECT_OBSERVER_MASK: Int =
    FileObserver.CLOSE_WRITE or
        FileObserver.MOVED_TO or
        FileObserver.MOVED_FROM or
        FileObserver.DELETE or
        FileObserver.CREATE or
        FileObserver.DELETE_SELF or
        FileObserver.MOVE_SELF or
        FileObserver.ATTRIB

private const val ANDROID_ANCESTOR_OBSERVER_MASK: Int =
    FileObserver.CREATE or
        FileObserver.MOVED_TO or
        FileObserver.DELETE_SELF or
        FileObserver.MOVE_SELF

private const val ANDROID_SELF_INVALIDATED_MASK: Int =
    FileObserver.DELETE_SELF or FileObserver.MOVE_SELF

private data class AndroidWatchBinding(
    val targetPath: String,
    val watchedPath: String,
    val isDirect: Boolean,
)

private fun createAndroidFileObserver(
    dir: File,
    mask: Int,
    onEventCallback: (Int, String?) -> Unit,
): FileObserver = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    object : FileObserver(dir, mask) {
        override fun onEvent(event: Int, path: String?) = onEventCallback(event, path)
    }
} else {
    @Suppress("DEPRECATION")
    object : FileObserver(dir.absolutePath, mask) {
        override fun onEvent(event: Int, path: String?) = onEventCallback(event, path)
    }
}

private fun handleAndroidObserverEvent(
    event: Int,
    path: String?,
    bindings: List<AndroidWatchBinding>,
    onChange: (KmpDirectoryChange) -> Unit,
): Boolean {
    val clean = event and FileObserver.ALL_EVENTS
    if (clean == 0) return false
    var needsRebuild = false
    for (binding in bindings) {
        val (targetPath, watchedPath, isDirect) = binding
        if (isDirect) {
            if (path != null && path.startsWith(KMP_STORAGE_TEMP_FILE_PREFIX)) continue
            if ((clean and ANDROID_SELF_INVALIDATED_MASK) != 0) {
                needsRebuild = true
                onChange(KmpDirectoryChange(directory = targetPath, entryName = null))
            } else {
                onChange(KmpDirectoryChange(directory = targetPath, entryName = path))
            }
        } else if (isExistingDirectory(targetPath) || nearestExistingDirectory(targetPath) != watchedPath) {
            needsRebuild = true
        }
    }
    return needsRebuild
}

public actual fun observeDirectoryChanges(directories: Collection<String>): Flow<KmpDirectoryChange> = callbackFlow {
    val targets = directories.mapNotNull(::normalizeWatchDirectoryPath).distinct()
    if (targets.isEmpty()) {
        close()
        return@callbackFlow
    }

    val stateLock = Any()
    val activeObservers = mutableListOf<FileObserver>()
    val directTargetPaths = mutableSetOf<String>()
    val rebuildSignals = Channel<Unit>(Channel.CONFLATED)
    var closed = false

    fun stopAllObserversLocked() {
        for (observer in activeObservers) {
            try {
                observer.stopWatching()
            } catch (_: Throwable) {
            }
        }
        activeObservers.clear()
    }

    fun rebuildObserversLocked(initial: Boolean): List<KmpDirectoryChange> {
        stopAllObserversLocked()
        if (closed) return emptyList()

        val desiredByPath = linkedMapOf<String, Pair<Int, MutableList<AndroidWatchBinding>>>()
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
            val mask = if (direct) ANDROID_DIRECT_OBSERVER_MASK else ANDROID_ANCESTOR_OBSERVER_MASK
            val binding = AndroidWatchBinding(
                targetPath = target,
                watchedPath = watchedPath,
                isDirect = direct,
            )
            val existing = desiredByPath[watchedPath]
            if (existing == null) {
                desiredByPath[watchedPath] = mask to mutableListOf(binding)
            } else {
                existing.second += binding
                desiredByPath[watchedPath] = (existing.first or mask) to existing.second
            }
        }
        directTargetPaths.clear()
        directTargetPaths.addAll(nextDirect)

        for ((key, value) in desiredByPath) {
            val mask = value.first
            val bindings = value.second
            val observer = runCatching {
                createAndroidFileObserver(File(key), mask) { event, path ->
                    if (handleAndroidObserverEvent(event, path, bindings, ::trySend)) {
                        rebuildSignals.trySend(Unit)
                    }
                }.also { it.startWatching() }
            }.getOrNull()
            if (observer != null) {
                activeObservers += observer
            }
        }
        return newlyMaterialized
    }

    val managerJob = launch(Dispatchers.IO) {
        try {
            synchronized(stateLock) {
                rebuildObserversLocked(initial = true)
            }
            for (ignored in rebuildSignals) {
                val materialized = synchronized(stateLock) {
                    rebuildObserversLocked(initial = false)
                }
                for (change in materialized) {
                    trySend(change)
                }
            }
        } finally {
            synchronized(stateLock) {
                closed = true
                stopAllObserversLocked()
            }
        }
    }

    awaitClose {
        synchronized(stateLock) {
            closed = true
            stopAllObserversLocked()
        }
        rebuildSignals.close()
        managerJob.cancel()
    }
}

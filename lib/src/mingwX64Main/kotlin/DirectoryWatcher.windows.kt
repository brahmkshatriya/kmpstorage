@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.brahmkshatriya.kmpstorage

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.windows.CloseHandle
import platform.windows.CreateEventW
import platform.windows.FILE_NOTIFY_CHANGE_CREATION
import platform.windows.FILE_NOTIFY_CHANGE_DIR_NAME
import platform.windows.FILE_NOTIFY_CHANGE_FILE_NAME
import platform.windows.FILE_NOTIFY_CHANGE_LAST_WRITE
import platform.windows.FILE_NOTIFY_CHANGE_SIZE
import platform.windows.FindCloseChangeNotification
import platform.windows.FindFirstChangeNotificationW
import platform.windows.FindNextChangeNotification
import platform.windows.HANDLE
import platform.windows.HANDLEVar
import platform.windows.INFINITE
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.SetEvent
import platform.windows.WAIT_FAILED
import platform.windows.WAIT_OBJECT_0
import platform.windows.WaitForMultipleObjects

private const val WINDOWS_MAX_WAIT_OBJECTS = 64

private val WindowsDirectNotifyFilter: UInt = (
    FILE_NOTIFY_CHANGE_FILE_NAME or
        FILE_NOTIFY_CHANGE_SIZE or
        FILE_NOTIFY_CHANGE_LAST_WRITE or
        FILE_NOTIFY_CHANGE_CREATION
    ).toUInt()

private val WindowsAncestorNotifyFilter: UInt = FILE_NOTIFY_CHANGE_DIR_NAME.toUInt()

private data class WindowsActiveWatch(
    val handle: HANDLE,
    val watchedPath: String,
    val isDirect: Boolean,
    val targetPaths: List<String>,
)

private fun handleWindowsWatchSignal(
    watch: WindowsActiveWatch,
    rebuildWatches: () -> List<KmpDirectoryChange>,
    onChange: (KmpDirectoryChange) -> Unit,
) {
    if (watch.isDirect) {
        val pending = linkedSetOf<KmpDirectoryChange>()
        for (target in watch.targetPaths) {
            pending += KmpDirectoryChange(directory = target, entryName = null)
        }
        val ok = FindNextChangeNotification(watch.handle) != 0
        if (!ok || !isExistingDirectory(watch.watchedPath)) {
            pending += rebuildWatches()
        }
        for (change in pending) {
            onChange(change)
        }
        return
    }
    val ok = FindNextChangeNotification(watch.handle) != 0
    val progressed = !ok || watch.targetPaths.any { target ->
        isExistingDirectory(target) || nearestExistingDirectory(target) != watch.watchedPath
    }
    if (progressed) {
        for (change in rebuildWatches()) {
            onChange(change)
        }
    }
}

@OptIn(DelicateCoroutinesApi::class)
public actual fun observeDirectoryChanges(directories: Collection<String>): Flow<KmpDirectoryChange> = callbackFlow {
    val targets = directories.mapNotNull(::normalizeWatchDirectoryPath).distinct()
    if (targets.isEmpty()) {
        close()
        return@callbackFlow
    }

    val cancelEvent = CreateEventW(null, 1, 0, null)
    if (cancelEvent == null) {
        close()
        return@callbackFlow
    }
    val stopped = AtomicInt(0)
    val remainingCancelEventOwners = AtomicInt(2)
    fun releaseCancelEvent() {
        if (remainingCancelEventOwners.addAndFetch(-1) == 0) {
            CloseHandle(cancelEvent)
        }
    }

    val watcherJob = launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
        val activeWatches = mutableListOf<WindowsActiveWatch>()
        val directTargetPaths = mutableSetOf<String>()

        fun closeWatches() {
            for ((handle) in activeWatches) {
                FindCloseChangeNotification(handle)
            }
            activeWatches.clear()
        }

        fun rebuildWatches(initial: Boolean): List<KmpDirectoryChange> {
            closeWatches()
            val grouped = linkedMapOf<Pair<String, Boolean>, MutableList<String>>()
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
                grouped.getOrPut(watchedPath to direct) { mutableListOf() }.add(target)
            }
            directTargetPaths.clear()
            directTargetPaths.addAll(nextDirect)

            for ((key, value) in grouped) {
                if (activeWatches.size >= WINDOWS_MAX_WAIT_OBJECTS - 1) break
                val watchedPath = key.first
                val isDirect = key.second
                val handle = FindFirstChangeNotificationW(
                    lpPathName = watchedPath,
                    bWatchSubtree = if (isDirect) 0 else 1,
                    dwNotifyFilter = if (isDirect) WindowsDirectNotifyFilter else WindowsAncestorNotifyFilter,
                )
                if (handle != null && handle != INVALID_HANDLE_VALUE) {
                    activeWatches += WindowsActiveWatch(
                        handle = handle,
                        watchedPath = watchedPath,
                        isDirect = isDirect,
                        targetPaths = value,
                    )
                }
            }
            return newlyMaterialized
        }

        try {
            if (!isActive || stopped.load() != 0) return@launch
            rebuildWatches(initial = true)
            while (isActive && stopped.load() == 0 && activeWatches.isNotEmpty()) {
                val waitIndex = memScoped {
                    val count = 1 + activeWatches.size
                    val handles = allocArray<HANDLEVar>(count)
                    handles[0] = cancelEvent
                    for (i in activeWatches.indices) {
                        handles[i + 1] = activeWatches[i].handle
                    }
                    WaitForMultipleObjects(count.toUInt(), handles, 0, INFINITE)
                }
                if (waitIndex == WAIT_FAILED || stopped.load() != 0) break
                val signaledIndex = (waitIndex - WAIT_OBJECT_0).toInt()
                if (signaledIndex == 0) break
                val watchIdx = signaledIndex - 1
                if (watchIdx !in activeWatches.indices) continue

                handleWindowsWatchSignal(
                    watch = activeWatches[watchIdx],
                    rebuildWatches = { rebuildWatches(initial = false) },
                    onChange = ::trySend,
                )
            }
        } finally {
            stopped.store(1)
            closeWatches()
            releaseCancelEvent()
            this@callbackFlow.close()
        }
    }

    awaitClose {
        try {
            if (stopped.exchange(1) == 0) {
                SetEvent(cancelEvent)
            }
            watcherJob.cancel()
        } finally {
            releaseCancelEvent()
        }
    }
}

@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.brahmkshatriya.kmpstorage

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.darwin.EVFILT_READ
import platform.darwin.EVFILT_VNODE
import platform.darwin.EV_ADD
import platform.darwin.EV_CLEAR
import platform.darwin.NOTE_ATTRIB
import platform.darwin.NOTE_DELETE
import platform.darwin.NOTE_EXTEND
import platform.darwin.NOTE_LINK
import platform.darwin.NOTE_RENAME
import platform.darwin.NOTE_REVOKE
import platform.darwin.NOTE_WRITE
import platform.darwin.kevent
import platform.darwin.kqueue
import platform.posix.EINTR
import platform.posix.O_EVTONLY
import platform.posix.close
import platform.posix.errno
import platform.posix.open
import platform.posix.pipe
import platform.posix.write

private const val APPLE_MAX_TRACKED_FILES_PER_DIR = 64

private val AppleVnodeEventFlags: UInt = (
    NOTE_WRITE or
        NOTE_DELETE or
        NOTE_EXTEND or
        NOTE_ATTRIB or
        NOTE_LINK or
        NOTE_RENAME or
        NOTE_REVOKE
    ).toUInt()

private data class AppleWatchedFd(
    val fd: Int,
    val path: String,
    val isDirect: Boolean,
    val entryName: String?,
    val targetPaths: List<String>,
)

private data class AppleTrackedFile(
    val fileName: String,
    val filePath: String,
)

private fun listAppleTrackedFiles(dirPath: String): List<AppleTrackedFile> =
    runCatching {
        SystemFileSystem.list(Path(dirPath))
            .asSequence()
            .filter { !it.name.startsWith(KMP_STORAGE_TEMP_FILE_PREFIX) }
            .filter { SystemFileSystem.metadataOrNull(it)?.isRegularFile == true }
            .map { AppleTrackedFile(fileName = it.name, filePath = it.toString()) }
            .sortedBy { it.fileName }
            .take(APPLE_MAX_TRACKED_FILES_PER_DIR)
            .toList()
    }.getOrDefault(emptyList())

private fun openAppleWatchedFds(
    watchedPath: String,
    isDirect: Boolean,
    dirTargets: List<String>,
    out: MutableList<AppleWatchedFd>,
) {
    val fd = open(watchedPath, O_EVTONLY)
    if (fd >= 0) {
        out += AppleWatchedFd(
            fd = fd,
            path = watchedPath,
            isDirect = isDirect,
            entryName = null,
            targetPaths = dirTargets,
        )
    }
    // Watch regular files too so in-place overwrites trigger EVFILT_VNODE on Darwin.
    if (!isDirect) return
    for (tracked in listAppleTrackedFiles(watchedPath)) {
        val (fileName, filePath) = tracked
        val fileFd = open(filePath, O_EVTONLY)
        if (fileFd >= 0) {
            out += AppleWatchedFd(
                fd = fileFd,
                path = filePath,
                isDirect = true,
                entryName = fileName,
                targetPaths = dirTargets,
            )
        }
    }
}

private fun processAppleWatchedEvent(
    watched: AppleWatchedFd,
    pendingChanges: MutableSet<KmpDirectoryChange>,
): Boolean {
    if (watched.isDirect) {
        for (target in watched.targetPaths) {
            pendingChanges += KmpDirectoryChange(
                directory = target,
                entryName = watched.entryName,
            )
        }
        return true
    }
    return watched.targetPaths.any { target ->
        isExistingDirectory(target) || nearestExistingDirectory(target) != watched.path
    }
}

private fun processAppleKqueueBatch(
    events: CArrayPointer<kevent>,
    count: Int,
    wakeReadFd: Int,
    watchedByFd: Map<Int, AppleWatchedFd>,
    pendingChanges: MutableSet<KmpDirectoryChange>,
): AppleBatchResult {
    var needsRebuild = false
    for (i in 0 until count) {
        val identFd = events[i].ident.toInt()
        if (identFd == wakeReadFd) return AppleBatchResult.WAKE_STOP
        val watched = watchedByFd[identFd] ?: continue
        if (processAppleWatchedEvent(watched, pendingChanges)) {
            needsRebuild = true
        }
    }
    return if (needsRebuild) AppleBatchResult.REBUILD else AppleBatchResult.CONTINUE
}

private enum class AppleBatchResult {
    CONTINUE,
    REBUILD,
    WAKE_STOP,
}

@OptIn(DelicateCoroutinesApi::class)
public actual fun observeDirectoryChanges(directories: Collection<String>): Flow<KmpDirectoryChange> = callbackFlow {
    val targets = directories.mapNotNull(::normalizeWatchDirectoryPath).distinct()
    if (targets.isEmpty()) {
        close()
        return@callbackFlow
    }

    val kq = kqueue()
    if (kq < 0) {
        close()
        return@callbackFlow
    }

    var wakeReadFd = -1
    val wakeWriteFd = AtomicInt(-1)
    val pipeOk = memScoped {
        val fds = allocArray<IntVar>(2)
        if (pipe(fds) == 0) {
            wakeReadFd = fds[0]
            wakeWriteFd.store(fds[1])
            true
        } else {
            false
        }
    }
    if (!pipeOk) {
        close(kq)
        close()
        return@callbackFlow
    }

    fun signalAndCloseWakeWriter() {
        val fd = wakeWriteFd.exchange(-1)
        if (fd >= 0) {
            memScoped {
                val byte = alloc<ByteVar>()
                byte.value = 1
                write(fd, byte.ptr, 1u)
            }
            close(fd)
        }
    }

    val watcherJob = launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
        val watchedByFd = mutableMapOf<Int, AppleWatchedFd>()
        val directTargetPaths = mutableSetOf<String>()

        fun closeAllWatchedFds() {
            for (fd in watchedByFd.keys) {
                close(fd)
            }
            watchedByFd.clear()
        }

        fun registerWakePipe(): Boolean = memScoped {
            val change = alloc<kevent>()
            change.ident = wakeReadFd.toULong()
            change.filter = EVFILT_READ.toShort()
            change.flags = (EV_ADD or EV_CLEAR).toUShort()
            change.fflags = 0u
            change.data = 0
            change.udata = null
            kevent(kq, change.ptr, 1, null, 0, null) >= 0
        }

        fun rebuildWatches(initial: Boolean): List<KmpDirectoryChange> {
            closeAllWatchedFds()
            val newlyMaterialized = mutableListOf<KmpDirectoryChange>()
            val nextDirect = mutableSetOf<String>()
            val groupedDirs = linkedMapOf<Pair<String, Boolean>, MutableList<String>>()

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
                groupedDirs.getOrPut(watchedPath to direct) { mutableListOf() }.add(target)
            }
            directTargetPaths.clear()
            directTargetPaths.addAll(nextDirect)

            val toRegister = mutableListOf<AppleWatchedFd>()
            for ((key, value) in groupedDirs) {
                openAppleWatchedFds(
                    watchedPath = key.first,
                    isDirect = key.second,
                    dirTargets = value,
                    out = toRegister,
                )
            }

            if (toRegister.isNotEmpty()) {
                memScoped {
                    val changes = allocArray<kevent>(toRegister.size)
                    for (i in toRegister.indices) {
                        val item = toRegister[i]
                        changes[i].ident = item.fd.toULong()
                        changes[i].filter = EVFILT_VNODE.toShort()
                        changes[i].flags = (EV_ADD or EV_CLEAR).toUShort()
                        changes[i].fflags = AppleVnodeEventFlags
                        changes[i].data = 0
                        changes[i].udata = null
                        watchedByFd[item.fd] = item
                    }
                    kevent(kq, changes, toRegister.size, null, 0, null)
                }
            }
            return newlyMaterialized
        }

        try {
            if (!isActive || wakeWriteFd.load() < 0) return@launch
            if (!registerWakePipe()) return@launch
            rebuildWatches(initial = true)

            memScoped {
                val events = allocArray<kevent>(32)
                while (isActive && wakeWriteFd.load() >= 0) {
                    val count = kevent(kq, null, 0, events, 32, null)
                    if (count < 0) {
                        if (errno == EINTR) continue
                        break
                    }
                    val pendingChanges = linkedSetOf<KmpDirectoryChange>()
                    when (processAppleKqueueBatch(events, count, wakeReadFd, watchedByFd, pendingChanges)) {
                        AppleBatchResult.WAKE_STOP -> return@launch
                        AppleBatchResult.REBUILD -> pendingChanges += rebuildWatches(initial = false)
                        AppleBatchResult.CONTINUE -> Unit
                    }
                    for (change in pendingChanges) {
                        trySend(change)
                    }
                }
            }
        } finally {
            closeAllWatchedFds()
            signalAndCloseWakeWriter()
            close(wakeReadFd)
            close(kq)
            this@callbackFlow.close()
        }
    }

    awaitClose {
        signalAndCloseWakeWriter()
        watcherJob.cancel()
    }
}

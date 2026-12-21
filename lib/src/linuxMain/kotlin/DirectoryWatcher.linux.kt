@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.brahmkshatriya.kmpstorage

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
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
import platform.linux.IN_ATTRIB
import platform.linux.IN_CLOEXEC
import platform.linux.IN_CLOSE_WRITE
import platform.linux.IN_CREATE
import platform.linux.IN_DELETE
import platform.linux.IN_DELETE_SELF
import platform.linux.IN_IGNORED
import platform.linux.IN_MOVED_FROM
import platform.linux.IN_MOVED_TO
import platform.linux.IN_MOVE_SELF
import platform.linux.IN_NONBLOCK
import platform.linux.IN_Q_OVERFLOW
import platform.linux.inotify_add_watch
import platform.linux.inotify_event
import platform.linux.inotify_init1
import platform.linux.inotify_rm_watch
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.POLLIN
import platform.posix.close
import platform.posix.errno
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.write

private val LinuxDirectWatchMask: UInt = (
    IN_CLOSE_WRITE or
        IN_MOVED_TO or
        IN_MOVED_FROM or
        IN_DELETE or
        IN_CREATE or
        IN_DELETE_SELF or
        IN_MOVE_SELF or
        IN_ATTRIB
    ).toUInt()

private val LinuxAncestorWatchMask: UInt = (
    IN_CREATE or
        IN_MOVED_TO or
        IN_DELETE_SELF or
        IN_MOVE_SELF
    ).toUInt()

private val LinuxSelfInvalidatedMask: UInt = (
    IN_DELETE_SELF or
        IN_MOVE_SELF or
        IN_IGNORED
    ).toUInt()

private data class LinuxWatchBinding(
    val targetPath: String,
    val watchedPath: String,
    val isDirect: Boolean,
)

private fun processInotifyBindings(
    bindings: List<LinuxWatchBinding>,
    mask: UInt,
    name: String?,
    pendingChanges: MutableSet<KmpDirectoryChange>,
): Boolean {
    var needsRefresh = false
    for (binding in bindings) {
        val (targetPath, watchedPath, isDirect) = binding
        if (isDirect) {
            if (name != null && name.startsWith(KMP_STORAGE_TEMP_FILE_PREFIX)) continue
            if ((mask and LinuxSelfInvalidatedMask) != 0u) {
                needsRefresh = true
                pendingChanges += KmpDirectoryChange(directory = targetPath, entryName = null)
            } else {
                pendingChanges += KmpDirectoryChange(directory = targetPath, entryName = name)
            }
        } else if (nearestExistingDirectory(targetPath) != watchedPath || isExistingDirectory(targetPath)) {
            needsRefresh = true
        }
    }
    return needsRefresh
}

private fun parseInotifyBuffer(
    readBuffer: ByteArray,
    bytesRead: Int,
    eventHeaderSize: Int,
    targets: List<String>,
    watchesByWd: Map<Int, List<LinuxWatchBinding>>,
    pendingChanges: MutableSet<KmpDirectoryChange>,
): Boolean {
    var needsRefresh = false
    var offset = 0
    readBuffer.usePinned { pinned ->
        while (offset + eventHeaderSize <= bytesRead) {
            val event = pinned.addressOf(offset).reinterpret<inotify_event>().pointed
            val len = event.len.toInt()
            val mask = event.mask
            val wd = event.wd
            val name = if (len > 0 && offset + eventHeaderSize < bytesRead) {
                event.name.toKString()
            } else {
                null
            }
            if ((mask and IN_Q_OVERFLOW.toUInt()) != 0u) {
                needsRefresh = true
                for (target in targets) {
                    pendingChanges += KmpDirectoryChange(directory = target, entryName = null)
                }
            } else if (processInotifyBindings(watchesByWd[wd].orEmpty(), mask, name, pendingChanges)) {
                needsRefresh = true
            }
            offset += eventHeaderSize + len
        }
    }
    return needsRefresh
}

@OptIn(UnsafeNumber::class)
private fun drainInotifyEvents(
    inotifyFd: Int,
    readBuffer: ByteArray,
    eventHeaderSize: Int,
    targets: List<String>,
    watchesByWd: Map<Int, List<LinuxWatchBinding>>,
    pendingChanges: MutableSet<KmpDirectoryChange>,
): Boolean {
    var needsRefresh = false
    while (true) {
        val bytesRead = readBuffer.usePinned { pinned ->
            read(inotifyFd, pinned.addressOf(0), readBuffer.size.convert()).toInt()
        }
        if (bytesRead <= 0) {
            if (bytesRead < 0 && (errno == EAGAIN || errno == EINTR)) break
            break
        }
        if (parseInotifyBuffer(readBuffer, bytesRead, eventHeaderSize, targets, watchesByWd, pendingChanges)) {
            needsRefresh = true
        }
    }
    return needsRefresh
}

@OptIn(DelicateCoroutinesApi::class, UnsafeNumber::class)
public actual fun observeDirectoryChanges(directories: Collection<String>): Flow<KmpDirectoryChange> = callbackFlow {
    val targets = directories.mapNotNull(::normalizeWatchDirectoryPath).distinct()
    if (targets.isEmpty()) {
        close()
        return@callbackFlow
    }

    val inotifyFd = inotify_init1(IN_NONBLOCK or IN_CLOEXEC)
    if (inotifyFd < 0) {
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
        close(inotifyFd)
        close()
        return@callbackFlow
    }

    fun signalAndCloseWakeWriter() {
        val fd = wakeWriteFd.exchange(-1)
        if (fd >= 0) {
            memScoped {
                val byte = alloc<ByteVar>()
                byte.value = 1
                write(fd, byte.ptr, 1u.convert())
            }
            close(fd)
        }
    }

    val watcherJob = launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
        val watchesByWd = mutableMapOf<Int, MutableList<LinuxWatchBinding>>()
        val wdByPath = mutableMapOf<String, Int>()

        fun refreshWatches(initial: Boolean): List<KmpDirectoryChange> {
            val desiredByPath = linkedMapOf<String, Pair<UInt, MutableList<LinuxWatchBinding>>>()
            val newlyMaterialized = mutableListOf<KmpDirectoryChange>()

            val previouslyDirect = watchesByWd.values
                .flatten()
                .filter { it.isDirect }
                .mapTo(mutableSetOf()) { it.targetPath }

            for (target in targets) {
                val directExists = isExistingDirectory(target)
                val watchedPath = if (directExists) {
                    if (!initial && target !in previouslyDirect) {
                        newlyMaterialized += KmpDirectoryChange(directory = target, entryName = null)
                    }
                    target
                } else {
                    nearestExistingDirectory(target) ?: continue
                }
                val mask = if (directExists) LinuxDirectWatchMask else LinuxAncestorWatchMask
                val binding = LinuxWatchBinding(
                    targetPath = target,
                    watchedPath = watchedPath,
                    isDirect = directExists,
                )
                val existing = desiredByPath[watchedPath]
                if (existing == null) {
                    desiredByPath[watchedPath] = mask to mutableListOf(binding)
                } else {
                    existing.second += binding
                    desiredByPath[watchedPath] = (existing.first or mask) to existing.second
                }
            }

            val stalePaths = wdByPath.keys.filter { it !in desiredByPath }
            for (stalePath in stalePaths) {
                val wd = wdByPath.remove(stalePath) ?: continue
                watchesByWd.remove(wd)
                inotify_rm_watch(inotifyFd, wd)
            }

            watchesByWd.clear()
            for ((key, value) in desiredByPath) {
                val mask = value.first
                val bindings = value.second
                val wd = inotify_add_watch(inotifyFd, key, mask)
                if (wd >= 0) {
                    wdByPath[key] = wd
                    watchesByWd.getOrPut(wd) { mutableListOf() }.addAll(bindings)
                } else {
                    wdByPath.remove(key)
                }
            }
            return newlyMaterialized
        }

        try {
            if (!isActive || wakeWriteFd.load() < 0) return@launch
            refreshWatches(initial = true)
            val readBuffer = ByteArray(16 * 1024)
            val eventHeaderSize = sizeOf<inotify_event>().toInt()

            memScoped {
                val pollFds = allocArray<pollfd>(2)
                pollFds[0].fd = inotifyFd
                pollFds[0].events = POLLIN.toShort()
                pollFds[1].fd = wakeReadFd
                pollFds[1].events = POLLIN.toShort()

                while (isActive && wakeWriteFd.load() >= 0) {
                    pollFds[0].revents = 0
                    pollFds[1].revents = 0
                    val ready = poll(pollFds, 2u.convert(), -1)
                    if (ready < 0) {
                        if (errno == EINTR) continue
                        break
                    }
                    if (pollFds[1].revents.toInt() != 0) break
                    if ((pollFds[0].revents.toInt() and POLLIN) == 0) continue

                    val pendingChanges = linkedSetOf<KmpDirectoryChange>()
                    val needsRefresh = drainInotifyEvents(
                        inotifyFd = inotifyFd,
                        readBuffer = readBuffer,
                        eventHeaderSize = eventHeaderSize,
                        targets = targets,
                        watchesByWd = watchesByWd,
                        pendingChanges = pendingChanges,
                    )

                    if (needsRefresh) {
                        pendingChanges += refreshWatches(initial = false)
                    }
                    for (change in pendingChanges) {
                        trySend(change)
                    }
                }
            }
        } finally {
            signalAndCloseWakeWriter()
            close(wakeReadFd)
            close(inotifyFd)
            this@callbackFlow.close()
        }
    }

    awaitClose {
        signalAndCloseWakeWriter()
        watcherJob.cancel()
    }
}

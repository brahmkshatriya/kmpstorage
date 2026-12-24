package dev.brahmkshatriya.kmpstorage.db

import dev.brahmkshatriya.kmpstorage.KmpStorage
import dev.brahmkshatriya.kmpstorage.createPlatformKmpStorage

internal actual fun createPlatformTestStorage(appId: String): KmpStorage? =
    createPlatformKmpStorage(appId)

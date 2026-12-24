package dev.brahmkshatriya.kmpstorage.db

import dev.brahmkshatriya.kmpstorage.KmpStorage

// Android host tests run without an Android Context/SQLite runtime; cover in-memory engine here.
internal actual fun createPlatformTestStorage(appId: String): KmpStorage? = null

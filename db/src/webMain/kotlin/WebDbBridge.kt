package dev.brahmkshatriya.kmpstorage.db

internal expect object WebDbBridge {
    fun isIndexedDbAvailable(): Boolean

    suspend fun open(
        dbName: String,
        schemaJson: String,
        version: Int,
        destructiveDowngrade: Boolean,
    ): String

    suspend fun getRow(handleId: String, table: String, keyJson: String): String?

    suspend fun getAllRows(handleId: String, table: String): String

    suspend fun commitBatch(handleId: String, opsJson: String)

    fun close(handleId: String)

    suspend fun deleteDb(dbName: String): Boolean
}

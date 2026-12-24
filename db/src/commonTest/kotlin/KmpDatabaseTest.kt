package dev.brahmkshatriya.kmpstorage.db

import dev.brahmkshatriya.kmpstorage.KmpStorage
import dev.brahmkshatriya.kmpstorage.KmpStorageArea
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal expect fun createPlatformTestStorage(appId: String): KmpStorage?

class KmpDatabaseTest {
    private fun uniqueId(prefix: String): String =
        "$prefix-${Random.nextInt(100_000, 999_999)}-${Random.nextInt(100_000, 999_999)}"

    private suspend fun withTestDb(
        tag: String,
        usePlatform: Boolean = true,
        configure: KmpDbConfigBuilder.() -> Unit,
        block: suspend (KmpDatabase, KmpStorage?, String) -> Unit,
    ) {
        val dbName = uniqueId(tag)
        val storage = if (usePlatform) createPlatformTestStorage(uniqueId("kmpdb")) else null
        val db = if (storage != null) {
            storage.openDatabase(dbName, KmpStorageArea.Persistent, configure)
        } else {
            openInMemoryDatabase(dbName, configure)
        }
        try {
            block(db, storage, dbName)
        } finally {
            db.close()
            if (storage != null) {
                storage.deleteDatabase(dbName, KmpStorageArea.Persistent)
            }
        }
    }

    @Test
    fun allTypesCompositeKeysAndAutoIncrementRoundTrip() = runTest {
        val schemaBlock: KmpDbConfigBuilder.() -> Unit = {
            version = 1
            table("entries") {
                text("ext")
                text("acct")
                text("scope")
                integer("big_num")
                real("ratio")
                boolean("active")
                blob("raw")
                text("note", nullable = true)
                primaryKey("ext", "acct", "scope")
                index("idx_entries_scope", "scope", "big_num")
            }
            table("events") {
                autoIncrementId("id")
                text("label")
            }
        }
        val payload = byteArrayOf(0, 1, 2, 127, -128, -1)
        withTestDb("types", configure = schemaBlock) { db, storage, dbName ->
            db.put("entries") {
                "ext" to "sc"
                "acct" to "u1"
                "scope" to "home"
                "big_num" to Long.MAX_VALUE
                "ratio" to 3.14159
                "active" to true
                "raw" to payload
                "note" to null
            }
            db.put("entries") {
                "ext" to "sc"
                "acct" to "u1"
                "scope" to "empty_blob"
                "big_num" to Long.MIN_VALUE
                "ratio" to -0.5
                "active" to false
                "raw" to ByteArray(0)
                "note" to "hello 🎵 %_\\"
            }

            val id1 = db.insert("events") { "label" to "first" }
            val id2 = db.insert("events") { "label" to "second" }
            assertTrue(id1 >= 1L)
            assertTrue(id2 > id1)

            val row1 = db.get("entries", "sc", "u1", "home")
            assertNotNull(row1)
            assertEquals(Long.MAX_VALUE, row1.getLong("big_num"))
            assertEquals(3.14159, row1.getDouble("ratio"), 1e-6)
            assertTrue(row1.getBoolean("active"))
            assertContentEquals(payload, row1.getBlob("raw"))
            assertNull(row1.getStringOrNull("note"))

            val row2 = db.get("entries", "sc", "u1", "empty_blob")
            assertNotNull(row2)
            assertEquals(Long.MIN_VALUE, row2.getLong("big_num"))
            assertFalse(row2.getBoolean("active"))
            assertEquals(0, row2.getBlob("raw").size)
            assertEquals("hello 🎵 %_\\", row2.getString("note"))

            // Verify persistence across close & reopen on real platform backends.
            if (storage != null) {
                db.close()
                val reopened = storage.openDatabase(dbName, KmpStorageArea.Persistent, schemaBlock)
                try {
                    val persisted = reopened.get("entries", "sc", "u1", "home")
                    assertNotNull(persisted)
                    assertEquals(Long.MAX_VALUE, persisted.getLong("big_num"))
                    val id3 = reopened.insert("events") { "label" to "third" }
                    assertTrue(id3 > id2)
                } finally {
                    reopened.close()
                }
            }
        }
    }

    @Test
    fun predicatesSortingAggregatesAndUpdatesWork() = runTest {
        withTestDb("queries", configure = {
            version = 1
            table("tracks") {
                text("id")
                text("title")
                text("artist")
                integer("plays")
                integer("bytes")
                boolean("liked")
                text("album", nullable = true)
                primaryKey("id")
                index("idx_tracks_artist_plays", "artist", "plays")
            }
        }) { db, _, _ ->
            db.putAll(
                "tracks",
                listOf(
                    Triple("t1", "Veridis Quo", "Daft Punk") to Triple(5L, 1000L, true),
                    Triple("t2", "One More Time", "Daft Punk") to Triple(12L, 2500L, true),
                    Triple("t3", "Strobe (100%_Mix)", "Deadmau5") to Triple(8L, 1500L, false),
                    Triple("t4", "Ghost_Note", "Deadmau5") to Triple(2L, 500L, false),
                ),
            ) { (meta, stats) ->
                "id" to meta.first
                "title" to meta.second
                "artist" to meta.third
                "plays" to stats.first
                "bytes" to stats.second
                "liked" to stats.third
                "album" to if (meta.first == "t1") "Discovery" else null
            }

            assertEquals(4L, db.count("tracks"))
            assertEquals(2L, db.count("tracks") { "artist" eq "Daft Punk" })
            assertEquals(5500L, db.sumLong("tracks", "bytes"))
            assertEquals(3500L, db.sumLong("tracks", "bytes") { "liked" eq true })

            val top2 = db.query("tracks") {
                orderBy("plays", KmpDbSortOrder.Desc)
                limit(2)
            }
            assertEquals(listOf("t2", "t3"), top2.map { it.getString("id") })

            val paged = db.query("tracks") {
                orderBy("plays", KmpDbSortOrder.Desc)
                limit(2)
                offset(1)
            }
            assertEquals(listOf("t3", "t1"), paged.map { it.getString("id") })

            val specialContains = db.query("tracks") {
                where { "title".contains("100%_", ignoreCase = true) }
            }
            assertEquals(listOf("t3"), specialContains.map { it.getString("id") })

            val starts = db.query("tracks") {
                where { "title".startsWith("verid", ignoreCase = true) }
            }
            assertEquals(listOf("t1"), starts.map { it.getString("id") })

            val withAlbum = db.query("tracks") {
                where { "album".isNotNull() }
            }
            assertEquals(listOf("t1"), withAlbum.map { it.getString("id") })

            val orQuery = db.query("tracks") {
                where {
                    or {
                        "id" eq "t1"
                        "plays" gte 10L
                    }
                }
                orderBy("id", KmpDbSortOrder.Asc)
            }
            assertEquals(listOf("t1", "t2"), orQuery.map { it.getString("id") })

            val inQuery = db.query("tracks") {
                where { "id" isIn listOf("t2", "t4") }
                orderBy("id", KmpDbSortOrder.Asc)
            }
            assertEquals(listOf("t2", "t4"), inQuery.map { it.getString("id") })

            assertTrue(db.updateByKey("tracks", "t4") { "plays" to 20L; "liked" to true })
            assertEquals(20L, db.get("tracks", "t4")?.getLong("plays"))
            assertEquals(true, db.get("tracks", "t4")?.getBoolean("liked"))

            val deleted = db.deleteWhere("tracks") { "plays" lt 6L }
            assertEquals(1L, deleted)
            assertEquals(3L, db.count("tracks"))
        }
    }

    @Test
    fun transactionsRollBackAtomicallyAndNotifyOnlyOnCommit() = runTest {
        withTestDb("tx", configure = {
            version = 1
            table("items") {
                text("id")
                integer("value")
                primaryKey("id")
            }
        }) { db, _, _ ->
            db.put("items") { "id" to "a"; "value" to 1L }
            assertEquals(1L, db.observeCount("items").first())

            var committedCb = false
            var rolledBackCb = false
            assertFailsWith<IllegalStateException> {
                db.write {
                    afterCommit { committedCb = true }
                    afterRollback { rolledBackCb = true }
                    put("items") { "id" to "b"; "value" to 2L }
                    // Read-your-own-writes inside transaction!
                    assertEquals(2L, get("items", "b")?.getLong("value"))
                    throw IllegalStateException("abort tx")
                }
            }
            assertFalse(committedCb)
            assertTrue(rolledBackCb)
            assertNull(db.get("items", "b"))
            assertEquals(1L, db.count("items"))

            // Successful write fires afterCommit.
            db.write {
                afterCommit { committedCb = true }
                put("items") { "id" to "c"; "value" to 3L }
            }
            assertTrue(committedCb)
            assertEquals(2L, db.observeCount("items").first())
        }
    }

    @Test
    fun upgradeMigrationAndDestructiveDowngradeWork() = runTest {
        val storage = createPlatformTestStorage(uniqueId("kmpdb-mig")) ?: return@runTest
        val dbName = uniqueId("mig")
        try {
            val v1 = storage.openDatabase(dbName, KmpStorageArea.Persistent) {
                version = 1
                table("notes") {
                    text("id")
                    text("body")
                    primaryKey("id")
                }
            }
            v1.put("notes") { "id" to "n1"; "body" to "hello" }
            v1.close()

            var migratedFrom = -1
            var migratedTo = -1
            val v2 = storage.openDatabase(dbName, KmpStorageArea.Persistent) {
                version = 2
                table("notes") {
                    text("id")
                    text("body")
                    text("tag", nullable = true)
                    primaryKey("id")
                }
                onMigrate { oldV, newV ->
                    migratedFrom = oldV
                    migratedTo = newV
                    updateByKey("notes", "n1") { "tag" to "migrated" }
                }
            }
            assertEquals(1, migratedFrom)
            assertEquals(2, migratedTo)
            assertEquals("migrated", v2.get("notes", "n1")?.getString("tag"))
            v2.close()

            // Downgrade with Throw fails.
            assertFailsWith<KmpDbException> {
                storage.openDatabase(dbName, KmpStorageArea.Persistent) {
                    version = 1
                    downgradePolicy = KmpDbDowngradePolicy.Throw
                    table("notes") {
                        text("id")
                        text("body")
                        primaryKey("id")
                    }
                }
            }

            // Downgrade with DestructiveRecreate succeeds cleanly with empty table.
            val recreated = storage.openDatabase(dbName, KmpStorageArea.Persistent) {
                version = 1
                downgradePolicy = KmpDbDowngradePolicy.DestructiveRecreate
                table("notes") {
                    text("id")
                    text("body")
                    primaryKey("id")
                }
            }
            assertEquals(0L, recreated.count("notes"))
            recreated.close()
        } finally {
            storage.deleteDatabase(dbName, KmpStorageArea.Persistent)
        }
    }

    @Test
    fun inMemoryEngineAlwaysWorksDirectly() = runTest {
        withTestDb("mem", usePlatform = false, configure = {
            version = 1
            table("kv") {
                text("k")
                text("v")
                primaryKey("k")
            }
        }) { db, _, _ ->
            db.put("kv") { "k" to "x"; "v" to "1" }
            assertEquals("1", db.get("kv", "x")?.getString("v"))
            assertTrue(db.deleteByKey("kv", "x"))
            assertNull(db.get("kv", "x"))
        }
    }
}

package dev.brahmkshatriya.kmpstorage.db

internal const val WEB_DB_JS_HELPER: String = """
(() => {
  const handles = new Map();
  let seq = 1;

  function reqToPromise(req) {
    return new Promise((resolve, reject) => {
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error || new Error('IndexedDB request failed'));
    });
  }

  function deleteRawDb(dbName) {
    return new Promise((resolve, reject) => {
      const req = indexedDB.deleteDatabase(dbName);
      req.onsuccess = () => resolve(true);
      req.onerror = () => reject(req.error || new Error('IndexedDB deleteDatabase failed'));
      req.onblocked = () => resolve(false);
    });
  }

  function ensureStores(db, tx, tables) {
    for (const table of tables) {
      let store;
      if (!db.objectStoreNames.contains(table.name)) {
        const keyPath = table.primaryKey.length === 1 ? table.primaryKey[0] : table.primaryKey;
        store = db.createObjectStore(table.name, {
          keyPath,
          autoIncrement: false
        });
      } else {
        store = tx.objectStore(table.name);
      }
      for (const idx of table.indexes || []) {
        if (!store.indexNames.contains(idx.name)) {
          const idxPath = idx.columns.length === 1 ? idx.columns[0] : idx.columns;
          store.createIndex(idx.name, idxPath, { unique: !!idx.unique });
        }
      }
    }
  }

  function openVersioned(dbName, version, tables) {
    return new Promise((resolve, reject) => {
      let oldVersion = version;
      const req = indexedDB.open(dbName, version);
      req.onupgradeneeded = (event) => {
        oldVersion = event.oldVersion || 0;
        ensureStores(req.result, req.transaction, tables);
      };
      req.onsuccess = () => resolve({ db: req.result, oldVersion });
      req.onerror = () => reject(req.error || new Error('IndexedDB open failed'));
    });
  }

  async function computeNextAutoIds(db, tables) {
    const autoTables = tables.filter((t) => t.autoIncrement);
    const nextIds = {};
    if (autoTables.length === 0) return nextIds;
    const names = autoTables.map((t) => t.name);
    const tx = db.transaction(names, 'readonly');
    for (const table of autoTables) {
      const store = tx.objectStore(table.name);
      const maxId = await new Promise((resolve, reject) => {
        const cursorReq = store.openKeyCursor(null, 'prev');
        cursorReq.onsuccess = () => {
          const cursor = cursorReq.result;
          resolve(cursor ? Number(cursor.key) : 0);
        };
        cursorReq.onerror = () => reject(cursorReq.error);
      });
      nextIds[table.name] = maxId + 1;
    }
    return nextIds;
  }

  return {
    isAvailable() {
      return typeof indexedDB !== 'undefined' && indexedDB !== null;
    },

    async open(dbName, schemaJson, targetVersion, destructiveDowngrade) {
      const tables = JSON.parse(schemaJson);
      let opened;
      try {
        opened = await openVersioned(dbName, targetVersion, tables);
      } catch (err) {
        if (err && err.name === 'VersionError') {
          if (!destructiveDowngrade) {
            throw new Error('Cannot downgrade database ' + dbName + ' to version ' + targetVersion);
          }
          await deleteRawDb(dbName);
          opened = await openVersioned(dbName, targetVersion, tables);
        } else {
          throw err;
        }
      }

      const db = opened.db;
      const oldVersion = opened.oldVersion;
      const nextIds = await computeNextAutoIds(db, tables);
      const handleId = 'idb_' + (seq++);
      handles.set(handleId, db);
      return JSON.stringify({ handleId, oldVersion, nextIds });
    },

    async getRow(handleId, table, keyJson) {
      const db = handles.get(handleId);
      if (!db) throw new Error('IndexedDB handle closed');
      const key = JSON.parse(keyJson);
      const tx = db.transaction([table], 'readonly');
      const result = await reqToPromise(tx.objectStore(table).get(key));
      return result === undefined ? null : JSON.stringify(result);
    },

    async getAllRows(handleId, table) {
      const db = handles.get(handleId);
      if (!db) throw new Error('IndexedDB handle closed');
      const tx = db.transaction([table], 'readonly');
      const result = await reqToPromise(tx.objectStore(table).getAll());
      return JSON.stringify(result || []);
    },

    async commitBatch(handleId, opsJson) {
      const db = handles.get(handleId);
      if (!db) throw new Error('IndexedDB handle closed');
      const ops = JSON.parse(opsJson);
      if (!ops || ops.length === 0) return;
      const storeNames = Array.from(new Set(ops.map((o) => o.table)));
      await new Promise((resolve, reject) => {
        const tx = db.transaction(storeNames, 'readwrite');
        tx.oncomplete = () => resolve();
        tx.onerror = () => reject(tx.error || new Error('IndexedDB transaction failed'));
        tx.onabort = () => reject(tx.error || new Error('IndexedDB transaction aborted'));
        try {
          for (const op of ops) {
            const store = tx.objectStore(op.table);
            if (op.op === 'put') {
              store.put(op.row);
            } else if (op.op === 'delete') {
              store.delete(op.key);
            } else if (op.op === 'clear') {
              store.clear();
            }
          }
        } catch (err) {
          try { tx.abort(); } catch (_) {}
          reject(err);
        }
      });
    },

    close(handleId) {
      const db = handles.get(handleId);
      if (db) {
        handles.delete(handleId);
        db.close();
      }
    },

    async deleteDb(dbName) {
      return await deleteRawDb(dbName);
    }
  };
})();
"""

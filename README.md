# KmpStorage

[![Maven Central](https://img.shields.io/maven-central/v/dev.brahmkshatriya.kmpstorage/lib?label=Maven%20Central)](https://central.sonatype.com/artifact/dev.brahmkshatriya.kmpstorage/lib)
[![Publish](https://github.com/brahmkshatriya/kmpstorage/actions/workflows/publish.yml/badge.svg)](https://github.com/brahmkshatriya/kmpstorage/actions/workflows/publish.yml)

One storage API for your Kotlin Multiplatform app across Android, iOS, macOS, Linux, Windows, JVM, JavaScript, and WasmJS.

KmpStorage gives you platform-standard app directories, sandboxed file storage, reactive key-value preferences, an encrypted secret vault, and an optional zero-bundle structured database (`kmpstorage:db`) — all suspend-friendly, thread-safe, and without requiring Compose.

## Installation

Add `mavenCentral()` and `google()` to your dependency repositories, then add the library to your shared module using the version shown in the Maven Central badge:

```kotlin
commonMain.dependencies {
    implementation("dev.brahmkshatriya.kmpstorage:lib:<version>")
    // Optional zero-bundle structured database (OS SQLite + browser IndexedDB):
    implementation("dev.brahmkshatriya.kmpstorage:db:<version>")
}
```

## Getting started

Create one `KmpStorage` instance for your app using a stable `appId` (such as your reverse-DNS package name) and share it across your app:

```kotlin
import dev.brahmkshatriya.kmpstorage.KmpStorageArea
import dev.brahmkshatriya.kmpstorage.createPlatformKmpStorage

val storage = createPlatformKmpStorage("com.example.myapp")
```

> **Android:** Register your application `Context` once in `Application.onCreate()` before calling `createPlatformKmpStorage`:
>
> ```kotlin
> KmpStorageAndroid.init(this)
> ```
>
> Or construct an instance directly in Android code without global init:
>
> ```kotlin
> val storage = KmpStorageAndroid.createKmpStorage(context, appId = "com.example.myapp")
> ```

### Standard app directories

Read OS-appropriate paths for persistent data, caches, temporary files, and configuration via `storage.dirs`:

```kotlin
val dataDir = storage.dirs.dataDir
val cacheDir = storage.dirs.dirFor(KmpStorageArea.Cache)
val configDir = storage.dirs.configDir
```

### Files & scoped storage

Read and write bytes or UTF-8 text partitioned into `KmpStorageArea.Persistent`, `KmpStorageArea.Cache`, and `KmpStorageArea.Temporary`. Writes on filesystem targets use atomic file replacement, and relative paths are validated so paths cannot escape their root (`..`, leading `/`, and NUL bytes are rejected with `IllegalArgumentException`).

```kotlin
storage.files.writeText(KmpStorageArea.Persistent, "profile/user.json", """{"name":"Ada"}""")
val json = storage.files.readText(KmpStorageArea.Persistent, "profile/user.json")

val entries = storage.files.list(KmpStorageArea.Persistent, "profile")
storage.files.clear(KmpStorageArea.Cache)
```

Use `scopedFiles(namespace)` to give individual features or plugins their own isolated file sandbox, and `observeChanges(...)` / `observeDirectoryChanges(...)` to react to OS-driven filesystem updates without polling:

```kotlin
val pluginFiles = storage.scopedFiles("plugins/soundcloud")
pluginFiles.writeBytes(KmpStorageArea.Cache, "cover.jpg", bytes)

pluginFiles.observeChanges(KmpStorageArea.Persistent).collect { change ->
    println("Changed: ${change.directory}/${change.entryName}")
}

observeDirectoryChanges(listOf("/usr/lib/myapp/plugins", storage.dirs.dataDir)).collect { change ->
    println("Directory updated: ${change.directory}")
}
```

### Observable key-value preferences

Open named stores with `storage.keyValue(namespace)`. Typed helpers are provided for `String`, `Boolean`, `Int`, `Long`, and `Double`, and `observeAll()` / `observeString(key)` emit updates as Kotlin `Flow`s:

```kotlin
val prefs = storage.keyValue("settings")
prefs.putBoolean("dark_mode", true)
prefs.putInt("volume", 80)

prefs.observeString("dark_mode").collect { value ->
    println("dark_mode=$value")
}
```

### Encrypted secret vault

Store tokens, passwords, and API keys per scope in `storage.vault`. Secrets are backed by each platform's native credential store or encrypted at rest:

```kotlin
storage.vault.put(scope = "account:primary", key = "refresh_token", value = token)
val saved = storage.vault.get(scope = "account:primary", key = "refresh_token")

storage.vault.remove(scope = "account:primary", key = "refresh_token")
storage.vault.clearScope("account:primary")
```

### Custom / portable directories

On filesystem targets (Android, JVM, Linux, Windows, macOS, iOS), you can root storage in any directory — useful for portable desktop installs or integration tests:

```kotlin
val portable = createDirectoryKmpStorage(
    appId = "com.example.myapp",
    rootDir = "/path/to/data",
)
```

### Zero-bundle structured database (`kmpstorage:db`)

Add `dev.brahmkshatriya.kmpstorage:db:<version>` for a zero-bundle, coroutine-safe structured database across every target backed by each platform's built-in engine:

- **Android:** built-in `android.database.sqlite.SQLiteDatabase` (zero bundled native `.so`)
- **Apple / Linux / Windows / JVM:** OS `libsqlite3` / `winsqlite3.dll` (via a tiny JNI shim on JVM)
- **Browser (`js` / `wasmJs`):** native `IndexedDB`
- **Reactive `Flow` queries & atomic transactions:** typed schema & query DSL, composite primary keys, auto-increment IDs, indexes, post-commit table invalidation, and automatic in-memory fallback on `InMemoryKmpStorage` for tests.

```kotlin
import dev.brahmkshatriya.kmpstorage.db.KmpDbOrder
import dev.brahmkshatriya.kmpstorage.db.openDatabase

val db = storage.openDatabase("library") {
    version = 1
    table("tracks") {
        text("id")
        text("title")
        integer("play_count")
        primaryKey("id")
        index("idx_tracks_title", "title")
    }
}

db.write {
    put("tracks") {
        "id" to "t1"
        "title" to "Acid Love"
        "play_count" to 1L
    }
}

db.observeQuery("tracks") {
    orderBy("title", KmpDbOrder.Asc)
}.collect { rows ->
    println(rows.map { it.getString("id") to it.getString("title") })
}
```

Standalone in-memory databases are available via `openInMemoryDatabase(...)`, and calling `openDatabase(...)` on `InMemoryKmpStorage` automatically opens an isolated in-memory database for tests.

### Unit testing

Use `InMemoryKmpStorage` (or the individual `InMemoryKmpFileStorage`, `InMemoryKmpKeyValueStore`, and `InMemoryKmpSecureVault` classes) in `commonTest` without touching disk or OS keychains:

```kotlin
val storage = InMemoryKmpStorage("test-app")
```

## Platform support

| Platform | Targets | Directories (`KmpAppDirs`) | Files & KV | Directory watching | Secret vault (`KmpSecureVault`) |
| --- | --- | --- | --- | --- | --- |
| Android | API 24+ | `filesDir`, `cacheDir`, `noBackupFilesDir` | Local filesystem | `FileObserver` | AES-256-GCM key in `AndroidKeyStore` |
| Apple | `macosArm64`, `iosArm64`, `iosSimulatorArm64` | `Application Support`, `Caches`, `Preferences`, `NSTemporaryDirectory` | Local filesystem | `kqueue` (`EVFILT_VNODE`) | Apple Keychain (`kSecAttrAccessibleAfterFirstUnlock`) |
| Windows | `mingwX64` | `%LOCALAPPDATA%`, `%APPDATA%`, `%TEMP%` | Local filesystem | `FindFirstChangeNotificationW` | Windows DPAPI (per-user, non-interactive) |
| Linux | `linuxX64`, `linuxArm64` | XDG (`XDG_DATA_HOME`, `XDG_CACHE_HOME`, `XDG_CONFIG_HOME`, `TMPDIR`) | Local filesystem | `inotify` + `poll` | Secret Service (`libsecret`) when available; falls back to `0600` AES-256-GCM encrypted file |
| JVM | Linux, Windows, macOS | OS-standard (XDG / AppData / Library) | Local filesystem | `java.nio.file.WatchService` | Bundled Linux x64/ARM64 `libsecret` bridge when available; falls back to `0600` AES-256-GCM encrypted file |
| Browser | `js`, `wasmJs` | Relative OPFS prefixes (`data`, `cache`, `tmp`, `config`) | OPFS with IndexedDB fallback | In-process `KmpFileStorage` mutation events | IndexedDB encrypted with Web Crypto AES-GCM using a non-extractable `CryptoKey` |

### Platform notes

- **Linux & JVM:** If a desktop Secret Service (such as GNOME Keyring or KWallet) and `libsecret-1` are available, secrets are stored there automatically. On headless servers or environments without a keyring daemon, `KmpSecureVault` falls back to a user-only (`0600`) AES-256-GCM encrypted vault file.
- **Browser:** OPFS is preferred for files with automatic fallback to IndexedDB. Vault encryption uses `crypto.subtle`, which browsers require a secure context (`https://` or `localhost`) to expose.
- **Portability:** `createDirectoryKmpStorage` encrypts the vault locally inside `rootDir` on Android, JVM, and Linux (using Windows DPAPI on Windows and Keychain on Apple) so tests do not require Android Keystore or a Linux keyring daemon.

## License

[Apache License 2.0](LICENSE).

@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    `maven-publish`
}

kotlin {
    explicitApi()
    jvmToolchain(21)

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm()

    android {
        namespace = "dev.brahmkshatriya.kmpstorage.db"
        compileSdk {
            val (major, minor) = providers.gradleProperty("androidCompileSdk").get().split('.').map(String::toInt)
            version = release(major) { minorApiLevel = minor }
        }
        minSdk = providers.gradleProperty("androidMinSdk").get().toInt()
        withHostTest {}
    }

    val nativeTargets = listOf(
        linuxX64(),
        linuxArm64(),
        mingwX64(),
        macosArm64(),
        iosArm64(),
        iosSimulatorArm64(),
    )
    nativeTargets.forEach { target ->
        target.compilations.getByName("main").cinterops.create("kmpstorageSysSqlite") {
            definitionFile.set(file("src/nativeInterop/cinterop/kmpstorage_sys_sqlite.def"))
            includeDirs(file("src/nativeInterop/cinterop/include"))
        }
    }

    js { browser() }
    wasmJs { browser() }

    sourceSets {
        commonMain.dependencies {
            api(project(":lib"))
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
        }

        val commonTest = commonTest.get().apply {
            dependencies {
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
            }
        }

        val sqliteCommonMain = create("sqliteCommonMain") {
            dependsOn(commonMain.get())
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-io-core:0.9.3")
            }
        }

        jvmMain { dependsOn(sqliteCommonMain) }
        androidMain { dependsOn(sqliteCommonMain) }

        val nativeSqliteMain = create("nativeSqliteMain") {
            dependsOn(sqliteCommonMain)
        }
        linuxX64Main { dependsOn(nativeSqliteMain) }
        linuxArm64Main { dependsOn(nativeSqliteMain) }
        mingwX64Main { dependsOn(nativeSqliteMain) }
        macosArm64Main { dependsOn(nativeSqliteMain) }
        iosArm64Main { dependsOn(nativeSqliteMain) }
        iosSimulatorArm64Main { dependsOn(nativeSqliteMain) }

        val webMain = create("webMain") {
            dependsOn(commonMain.get())
        }
        jsMain { dependsOn(webMain) }
        wasmJsMain { dependsOn(webMain) }

        jvmTest { dependsOn(commonTest) }
        val nativeTest = create("nativeTest") { dependsOn(commonTest) }
        linuxX64Test { dependsOn(nativeTest) }
        linuxArm64Test { dependsOn(nativeTest) }
        mingwX64Test { dependsOn(nativeTest) }
        macosArm64Test { dependsOn(nativeTest) }
        iosArm64Test { dependsOn(nativeTest) }
        iosSimulatorArm64Test { dependsOn(nativeTest) }
        named("androidHostTest") { dependsOn(commonTest) }
        jsTest { dependsOn(commonTest) }
        wasmJsTest { dependsOn(commonTest) }
    }
}

@DisableCachingByDefault(because = "Compiles host-specific system-SQLite JNI shim for JVM")
abstract class CompileJvmSysSqliteTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Input
    abstract val hostOs: Property<String>

    @get:Input
    abstract val compiler: Property<String>

    @get:Input
    abstract val javaHomePath: Property<String>

    @get:InputFile
    abstract val sourceFile: RegularFileProperty

    @get:InputDirectory
    abstract val includeDir: DirectoryProperty

    @get:OutputFile
    abstract val outputLibrary: RegularFileProperty

    @TaskAction
    fun compile() {
        val os = hostOs.get()
        val outFile = outputLibrary.get().asFile
        outFile.parentFile.mkdirs()
        val jHome = javaHomePath.get()
        val ccCmd = compiler.get().trim().split(Regex("\\s+"))
        val args = when (os) {
            "linux" -> ccCmd + listOf(
                "-shared", "-O2", "-Wall", "-Wextra", "-fPIC",
                "-I$jHome/include", "-I$jHome/include/linux",
                "-I${includeDir.get().asFile.absolutePath}",
                sourceFile.get().asFile.absolutePath,
                "-o", outFile.absolutePath,
                "-ldl",
            )
            "macos" -> ccCmd + listOf(
                "-dynamiclib", "-O2", "-Wall", "-Wextra", "-fPIC",
                "-I$jHome/include", "-I$jHome/include/darwin",
                "-I${includeDir.get().asFile.absolutePath}",
                sourceFile.get().asFile.absolutePath,
                "-o", outFile.absolutePath,
                "-lsqlite3",
            )
            "windows" -> ccCmd + listOf(
                "-shared", "-O2", "-Wall", "-Wextra",
                "-I$jHome/include", "-I$jHome/include/win32",
                "-I${includeDir.get().asFile.absolutePath}",
                sourceFile.get().asFile.absolutePath,
                "-o", outFile.absolutePath,
            )
            else -> error("Unsupported JVM host OS for system SQLite JNI shim: $os")
        }
        execOperations.exec { commandLine(args) }
    }
}

val dbHostOs = providers.systemProperty("os.name").map { raw ->
    val lower = raw.lowercase()
    when {
        "mac" in lower || "darwin" in lower -> "macos"
        "win" in lower -> "windows"
        else -> "linux"
    }
}
val dbHostArch = providers.systemProperty("os.arch").map { arch ->
    if (arch.lowercase() in setOf("aarch64", "arm64")) "aarch64" else "x86_64"
}
val dbJvmCc = providers.environmentVariable("KMPSTORAGE_JVM_CC").orElse(
    dbHostOs.map { if (it == "windows") "gcc" else "cc" },
)
val dbJvmHome = providers.systemProperty("java.home")
val dbJvmNativeOutDir = layout.buildDirectory.dir("generated/jvmNative")
val dbJvmNativeLib = dbHostOs.zip(dbHostArch) { os, arch ->
    val fileName = when (os) {
        "macos" -> "libkmpstorage_sys_sqlite.dylib"
        "windows" -> "kmpstorage_sys_sqlite.dll"
        else -> "libkmpstorage_sys_sqlite.so"
    }
    "native/$os-$arch/$fileName"
}.flatMap { rel -> dbJvmNativeOutDir.map { it.file(rel) } }

val compileJvmSysSqliteBridge = tasks.register<CompileJvmSysSqliteTask>("compileJvmSysSqliteBridge") {
    description = "Compiles the thin JVM JNI bridge to the OS system SQLite library."
    hostOs.set(dbHostOs)
    compiler.set(dbJvmCc)
    javaHomePath.set(dbJvmHome)
    sourceFile.set(layout.projectDirectory.file("src/nativeInterop/cinterop/kmpstorage_sys_sqlite_jni.c"))
    includeDir.set(layout.projectDirectory.dir("src/nativeInterop/cinterop/include"))
    outputLibrary.set(dbJvmNativeLib)
}

val dbJvmExtraNativeDir = providers.environmentVariable("KMPSTORAGE_DB_JVM_NATIVE_DIR")

tasks.named<org.gradle.language.jvm.tasks.ProcessResources>("jvmProcessResources") {
    dependsOn(compileJvmSysSqliteBridge)
    from(dbJvmNativeOutDir)
    dbJvmExtraNativeDir.orNull?.let { extraDir ->
        from(extraDir) {
            into("native")
            exclude("${dbHostOs.get()}-${dbHostArch.get()}/**")
        }
    }
}

val javadocJar = tasks.register<Jar>("javadocJar") {
    description = "Packages a stub Javadoc JAR from README.md for Maven publishing."
    archiveClassifier.set("javadoc")
    from(rootProject.file("README.md"))
}

publishing.publications.withType<MavenPublication>().configureEach {
    artifact(javadocJar)
    pom {
        name.set("KmpStorage DB")
        description.set("Zero-bundle Kotlin Multiplatform structured database backed by OS SQLite and browser IndexedDB")
        url.set("https://github.com/brahmkshatriya/kmpstorage")
        inceptionYear.set("2026")
        licenses {
            license {
                name.set("The Apache Software License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("brahmkshatriya")
                name.set("Brahm Kshatriya")
                url.set("https://github.com/brahmkshatriya")
            }
        }
        scm {
            url.set("https://github.com/brahmkshatriya/kmpstorage")
            connection.set("scm:git:https://github.com/brahmkshatriya/kmpstorage.git")
            developerConnection.set("scm:git:ssh://git@github.com/brahmkshatriya/kmpstorage.git")
        }
    }
}

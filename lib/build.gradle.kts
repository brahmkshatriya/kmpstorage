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
        namespace = "dev.brahmkshatriya.kmpstorage"
        compileSdk {
            val (major, minor) = providers.gradleProperty("androidCompileSdk").get().split('.').map(String::toInt)
            version = release(major) { minorApiLevel = minor }
        }
        minSdk = providers.gradleProperty("androidMinSdk").get().toInt()
        withHostTest {}
    }

    listOf(linuxX64(), linuxArm64()).forEach { target ->
        target.compilations.getByName("main").cinterops.create("kmpstorageLibsecret") {
            definitionFile.set(file("src/nativeInterop/cinterop/kmpstorage_libsecret.def"))
            includeDirs(file("src/nativeInterop/cinterop/include"))
        }
    }
    mingwX64()
    macosArm64()
    iosArm64()
    iosSimulatorArm64()
    js { browser() }
    wasmJs { browser() }

    sourceSets {
        commonMain.dependencies {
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

        val fileSystemMain = create("fileSystemMain") {
            dependsOn(commonMain.get())
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-io-core:0.9.3")
            }
        }

        jvmMain { dependsOn(fileSystemMain) }
        androidMain { dependsOn(fileSystemMain) }

        val nativeFsMain = create("nativeFsMain") {
            dependsOn(fileSystemMain)
        }

        val linuxMain = create("linuxMain") {
            dependsOn(nativeFsMain)
            dependencies {
                implementation("dev.whyoleg.cryptography:cryptography-core:0.6.0")
                implementation("dev.whyoleg.cryptography:cryptography-provider-openssl3-prebuilt:0.6.0")
            }
        }
        linuxX64Main { dependsOn(linuxMain) }
        linuxArm64Main { dependsOn(linuxMain) }

        mingwX64Main { dependsOn(nativeFsMain) }

        val appleMain = create("appleMain") {
            dependsOn(nativeFsMain)
        }
        val macosMain = create("macosMain") { dependsOn(appleMain) }
        macosArm64Main { dependsOn(macosMain) }

        val iosMain = create("iosMain") { dependsOn(appleMain) }
        iosArm64Main { dependsOn(iosMain) }
        iosSimulatorArm64Main { dependsOn(iosMain) }

        val webMain = create("webMain") {
            dependsOn(commonMain.get())
        }
        jsMain { dependsOn(webMain) }
        wasmJsMain { dependsOn(webMain) }

        jvmTest { dependsOn(commonTest) }
        linuxX64Test { dependsOn(commonTest) }
        linuxArm64Test { dependsOn(commonTest) }
        mingwX64Test { dependsOn(commonTest) }
        macosArm64Test { dependsOn(commonTest) }
        iosArm64Test { dependsOn(commonTest) }
        iosSimulatorArm64Test { dependsOn(commonTest) }
        named("androidHostTest") { dependsOn(commonTest) }
        jsTest { dependsOn(commonTest) }
        wasmJsTest { dependsOn(commonTest) }
    }
}

@DisableCachingByDefault(because = "Compiles host-specific libsecret JNI bridge when built on Linux")
abstract class CompileJvmLibsecretTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Input
    abstract val linuxHost: Property<Boolean>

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
        val outFile = outputLibrary.get().asFile
        if (!linuxHost.get()) return
        outFile.parentFile.mkdirs()
        val jHome = javaHomePath.get()
        execOperations.exec {
            commandLine(
                compiler.get().trim().split(Regex("\\s+")) + listOf(
                    "-shared",
                    "-O2",
                    "-Wall",
                    "-Wextra",
                    "-fPIC",
                    "-I$jHome/include",
                    "-I$jHome/include/linux",
                    "-I${includeDir.get().asFile.absolutePath}",
                    sourceFile.get().asFile.absolutePath,
                    "-o",
                    outFile.absolutePath,
                    "-ldl",
                ),
            )
        }
    }
}

val isLinuxHost = providers.systemProperty("os.name").map { "linux" in it.lowercase() }
val jvmHostArch = providers.systemProperty("os.arch").map { arch ->
    if (arch.lowercase() in setOf("aarch64", "arm64")) "aarch64" else "x86_64"
}
val jvmCc = providers.environmentVariable("KMPSTORAGE_JVM_CC").orElse("cc")
val jvmHomeDir = providers.systemProperty("java.home")
val jvmLibsecretOutputDir = layout.buildDirectory.dir("generated/jvmNative")
val jvmLibsecretBridge = jvmHostArch.flatMap { arch ->
    jvmLibsecretOutputDir.map { it.file("native/linux-$arch/libkmpstorage_libsecret.so") }
}

val compileJvmLibsecretBridge = tasks.register<CompileJvmLibsecretTask>("compileJvmLibsecretBridge") {
    description = "Compiles the host Linux libsecret JNI bridge for JVM."
    linuxHost.set(isLinuxHost)
    compiler.set(jvmCc)
    javaHomePath.set(jvmHomeDir)
    sourceFile.set(layout.projectDirectory.file("src/nativeInterop/cinterop/kmpstorage_libsecret_jni.c"))
    includeDir.set(layout.projectDirectory.dir("src/nativeInterop/cinterop/include"))
    outputLibrary.set(jvmLibsecretBridge)
    onlyIf { linuxHost.get() }
}

val jvmExtraNativeDir = providers.environmentVariable("KMPSTORAGE_JVM_NATIVE_DIR")

tasks.named<org.gradle.language.jvm.tasks.ProcessResources>("jvmProcessResources") {
    dependsOn(compileJvmLibsecretBridge)
    from(jvmLibsecretOutputDir)
    jvmExtraNativeDir.orNull?.let { extraDir ->
        from(extraDir) {
            into("native")
            if (isLinuxHost.get()) {
                exclude("linux-${jvmHostArch.get()}/**")
            }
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
        name.set("KmpStorage")
        description.set("Kotlin Multiplatform directories, file storage, key-value store, and encrypted vault")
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

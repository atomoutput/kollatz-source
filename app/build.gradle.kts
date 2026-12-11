import java.security.MessageDigest
import java.time.Instant
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * Where the release signing material comes from, or null to build unsigned.
 *
 * Three cases, in order. The environment wins, so a build can be signed without a
 * secret sitting in the working tree. Otherwise `keystore.properties` is read, which is
 * the normal local route. With neither, the release build is unsigned rather than
 * broken — before this, `assembleRelease` on any machine without the key died inside
 * `packageRelease` complaining that `storeFile` was unset, which meant the release
 * variant could not be compile-checked anywhere but on the machine holding the keystore.
 *
 * A half-configured keystore now fails here, naming the keys it is missing, instead of
 * much later as an unexplained cast or a complaint from a task with no idea why the
 * value was absent.
 */
val releaseSigning: Map<String, String>? = run {
    val envKeys = listOf(
        "KOLLATZ_STORE_FILE", "KOLLATZ_STORE_PASSWORD", "KOLLATZ_KEY_ALIAS", "KOLLATZ_KEY_PASSWORD"
    )
    val names = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    val fromEnv = envKeys.map { System.getenv(it) }

    when {
        fromEnv.all { !it.isNullOrBlank() } -> names.zip(fromEnv.map { it!! }).toMap()

        fromEnv.any { !it.isNullOrBlank() } -> throw GradleException(
            "Incomplete signing environment: " +
                envKeys.filter { System.getenv(it).isNullOrBlank() }.joinToString() +
                " unset. Set all four to sign, or none to build unsigned."
        )

        else -> {
            val file = rootProject.file("keystore.properties")
            if (!file.exists()) null else {
                val props = Properties().apply { file.inputStream().use { load(it) } }
                val missing = names.filter { props.getProperty(it).isNullOrBlank() }
                if (missing.isNotEmpty()) throw GradleException(
                    "keystore.properties is missing ${missing.joinToString()}. " +
                        "Supply every value, or delete the file to build an unsigned release."
                )
                names.associateWith { props.getProperty(it) }
            }
        }
    }
}

/**
 * OPS-002. The catalog pins what this build asks for; the lockfile pins what it got.
 *
 * Every version in `libs.versions.toml` is exact, but almost nothing in the graph is
 * declared there — Compose alone brings in over a hundred transitive modules whose
 * versions are chosen by conflict resolution at resolution time. Change one direct
 * dependency and a dozen indirect ones can move with it, silently. `gradle.lockfile`
 * records the resolved answer so that movement is a diff to review rather than a
 * difference between two machines.
 *
 * Refresh it deliberately, never as a side effect:
 *
 *     ./gradlew :app:dependencies --write-locks
 */
dependencyLocking {
    lockAllConfigurations()
}

android {
    // The code's package (and R, BuildConfig, the JNI symbol names) follows the product
    // name. The application ID does not: Play keys the listing, the installed copies and
    // their data on it, so it keeps the name the app was first published under.
    namespace = "com.atomoutput.kollatz"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.atomoutput.volkann"
        minSdk = 26
        // Play accepts updates only at the current target: Android 16 (API 36) from
        // 2026-08-31. Each year this moves up one level; see docs/RELEASE.md.
        targetSdk = 36
        versionCode = 40
        versionName = "2.2.0"

        vectorDrawables {
            useSupportLibrary = true
        }

        externalNativeBuild {
            cmake {
                // Exceptions and RTTI off: nothing in the audio path throws, and the
                // callback must not be the place we find out otherwise.
                cppFlags += listOf("-std=c++17", "-fno-exceptions", "-fno-rtti")
            }
        }

        ndk {
            // Distribution is an AAB, so Play sends each device only its own slice and
            // this list costs an installed user nothing. It is still a list rather than
            // "all": 32-bit x86 has no hardware worth targeting, and every ABI here is one
            // more thing a release has to build.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    signingConfigs {
        // Created only when there is something to put in it. An empty signing config is
        // worse than none: the build gets all the way to packaging before failing.
        releaseSigning?.let { signing ->
            create("release") {
                // Resolved against this module, not the repo root: existing
                // keystore.properties files write `../volkann-release.jks`.
                val keystore = file(signing.getValue("storeFile"))
                if (!keystore.exists()) throw GradleException(
                    "Keystore not found at ${keystore.absolutePath} " +
                        "(storeFile is resolved relative to the app module)"
                )
                storeFile = keystore
                storePassword = signing.getValue("storePassword")
                keyAlias = signing.getValue("keyAlias")
                keyPassword = signing.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Its own application ID, so the debug and release builds are two apps and can
            // be installed at the same time.
            //
            // Sharing one made checking a release build destructive. They are signed with
            // different keys, so installing one over the other is refused and the only way
            // through is to uninstall — which takes the projects, drafts and device
            // settings with it. That is a bad enough trade that the R8 release build has
            // never been run on a device at all, which is the outstanding qualification
            // gap rather than a small inconvenience.
            //
            // The published ID is untouched: release stays com.atomoutput.volkann, which
            // is permanent once published and is recorded as such in strings.xml.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"

            // UX-017 asks for a pseudo-locale run, and the reason there had never been one
            // is that there was nothing to run: the pseudo-locales are generated by the
            // build, not shipped by the platform. With this on, the debug APK carries
            // en-XA (every string accented and about a third longer, which is what finds
            // clipping) and ar-XB (right-to-left, which finds hardcoded left and right).
            //
            // Selecting one needs no root and no framework restart on Android 13+. Note
            // the ID is the debug one, since that is the app being looked at:
            //   adb shell cmd locale set-app-locales com.atomoutput.volkann.debug --locales en-XA
            //   adb shell cmd locale set-app-locales com.atomoutput.volkann.debug --locales ""
            isPseudoLocalesEnabled = true
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Null when nothing is configured, which builds an unsigned release rather
            // than failing. Distribution artifacts come from a build that has the key.
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        // Bytecode level, which is not the same thing as the compiler that produces it —
        // see the toolchain below.
        jvmTarget = "17"
        freeCompilerArgs += "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api"
    }
    /**
     * The audio engine's native half.
     *
     * Deferred for a long time and deliberately: adding the NDK pins another toolchain,
     * adds ABIs to every release, and puts a second compiler in the build. It was opened
     * once the measurement justified it — a Pixel 6a grants EXCLUSIVE/LOW_LATENCY at a
     * 2 ms burst, and the toolchain itself costs tens of kilobytes, not megabytes. See
     * `docs/audio-spike-2026-08-12.md`.
     *
     * Pinned rather than floating. An NDK is a compiler; letting the build pick whichever
     * one is installed is the same mistake as letting it pick a Kotlin version, and the
     * failure mode is worse because it lands as a miscompiled callback rather than an
     * error.
     */
    ndkVersion = "27.0.12077973"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        compose = true
        // For the version setup › app shows beside the licence notice.
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = libs.versions.compose.compiler.get()
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
    testOptions {
        unitTests {
            // MidiController logs from its sender thread. Without this, android.util.Log
            // throws "not mocked" and the MIDI output tests fail on the logging call
            // rather than on anything they are asserting.
            isReturnDefaultValues = true
            // Robolectric needs the merged manifest and the compiled resource table to
            // stand a real Android context up. Only the debug variant carries the
            // ComponentActivity that the Compose test rule launches, which is why the
            // Compose tests live in src/testDebug.
            isIncludeAndroidResources = true
        }
        // WalkGoldenTest asserts by default and only records when asked. Recording rewrites
        // the file that pins the sound of every saved seed, so it takes an explicit
        // -Pwalk.record=1 rather than happening whenever the file looks stale.
        unitTests.all {
            it.systemProperty(
                "walk.record",
                providers.gradleProperty("walk.record").getOrElse("")
            )
            // Absolute, because the test JVM's working directory is not the module directory
            // and a relative path here would write the vectors somewhere nothing reads them.
            it.systemProperty("walk.record.dir", file("src/test/resources").absolutePath)
            // EngineParamMirrorTest reads src/main/cpp to check that the C++ parameter IDs still
            // agree with the Kotlin ones. A comment claiming they match is not a control.
            it.systemProperty("module.dir", projectDir.absolutePath)
            // VoicePanelTest writes PNGs of what it renders only when asked: -Pui.screenshots=1.
            it.systemProperty(
                "ui.screenshots",
                providers.gradleProperty("ui.screenshots").getOrElse("")
            )
            it.systemProperty(
                "ui.screenshots.dir",
                layout.buildDirectory.dir("ui-screenshots").get().asFile.absolutePath
            )
        }
    }
}

/**
 * OPS-005. Which JDK compiles this, rather than which bytecode it emits.
 *
 * `jvmTarget` and `compileOptions` above set the output level; they say nothing about the
 * compiler. Without this, the build uses whichever JDK happens to be running Gradle, so
 * two machines with the same source and the same lockfile can still produce different
 * bytecode — the thing a reproducible build is supposed to rule out.
 *
 * Deliberately no toolchain resolver plugin: a machine without JDK 17 fails with a
 * message naming what it needs, which is better than downloading a JDK from a third
 * party at build time in the same commit that pins everything else.
 */
kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // JSON Serialization
    implementation(libs.kotlinx.serialization.json)

    // Testing
    testImplementation(libs.junit)

    // Compose UI tests run on the JVM under Robolectric rather than on a device, so the
    // accessibility and layout assertions the UI/UX findings need are part of
    // `./gradlew test` instead of a device-only suite nobody runs.
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

/**
 * The DSP, compiled for this machine and held to what the Kotlin Walk produced.
 *
 * `walk.h` includes neither AAudio nor JNI, which is what makes this possible and is why it
 * was written that way: `src/test/cpp/walk_test.cpp` renders every configuration in
 * `src/test/resources/walk-golden.txt` and compares against the samples the JVM recorded, with
 * no device, no emulator and no instrumented test in the way. See D9 in docs/synth-voice.md.
 *
 * Deliberately not wired into `check`. It needs cmake and a host C++ compiler, and a machine
 * that only runs the JVM tests should not fail for want of them; `docs/RELEASE.md` names it
 * under the native half instead, which is the list someone touching this code already reads.
 *
 * Three `Exec` tasks rather than one `doLast` shelling out: the command is declared up front,
 * which keeps this working if the build ever turns the configuration cache on.
 */
val nativeDspDir = file("src/test/cpp")
val nativeDspBuildDir = layout.buildDirectory.dir("nativeDspTest")

val nativeDspConfigure = tasks.register<Exec>("nativeDspConfigure") {
    group = "verification"
    description = "Configures the host build of the Walk DSP test."
    commandLine(
        "cmake", "-S", nativeDspDir.absolutePath,
        "-B", nativeDspBuildDir.get().asFile.absolutePath,
        "-DCMAKE_BUILD_TYPE=Release"
    )
}

val nativeDspCompile = tasks.register<Exec>("nativeDspCompile") {
    group = "verification"
    description = "Compiles the Walk DSP test for this machine."
    dependsOn(nativeDspConfigure)
    commandLine("cmake", "--build", nativeDspBuildDir.get().asFile.absolutePath)
}

tasks.register<Exec>("nativeDspTest") {
    group = "verification"
    description = "Checks cpp/walk.h against the vectors recorded from the Kotlin Walk."
    dependsOn(nativeDspCompile)
    commandLine(
        nativeDspBuildDir.get().asFile.resolve("walk_test").absolutePath,
        file("src/test/resources/walk-golden.txt").absolutePath
    )
}

/**
 * Renders fixed scores through the engine's own parts.h to WAV, so the voice can be heard on this
 * machine. Not verification — nothing is asserted — and not part of `check`, for the same reason
 * `nativeDspTest` is not: it needs cmake and a host compiler.
 *
 *     ./gradlew renderVoice      # writes WAV files to app/build/voice-renders
 */
val voiceRenderDir = layout.buildDirectory.dir("voice-renders")

tasks.register<Exec>("renderVoice") {
    group = "verification"
    description = "Renders the internal voice to WAV files on this machine."
    dependsOn(nativeDspCompile)
    doFirst { voiceRenderDir.get().asFile.mkdirs() }
    commandLine(
        nativeDspBuildDir.get().asFile.resolve("voice_render").absolutePath,
        voiceRenderDir.get().asFile.absolutePath
    )
}

/**
 * OPS-005. Writes down what a release artifact actually is, next to the artifact.
 *
 * The review asks for the source revision, the version code, checksums, and the mapping
 * file archived with each release. All four existed somewhere before this — in git, in
 * this file, in nothing, and in a build directory that the next `clean` empties — and a
 * checklist asking a human to collect them is a checklist that gets skipped on the
 * release where it matters.
 *
 *     ./gradlew releaseProvenance
 *
 * builds the bundle and writes app/build/outputs/provenance-<versionCode>.txt. Committing
 * that file, or attaching it to the tag, is what makes a later "which commit is in the
 * store, built with what" answerable. `-dirty` in the revision means the artifact came
 * from a tree with uncommitted changes and is not reproducible from any commit.
 */
tasks.register("releaseProvenance") {
    group = "publishing"
    description = "Builds the release bundle and records its checksums and origin."
    dependsOn("bundleRelease")

    doLast {
        fun git(vararg args: String): String = try {
            val proc = ProcessBuilder("git", *args)
                .directory(rootProject.projectDir)
                .redirectErrorStream(true)
                .start()
            proc.inputStream.bufferedReader().readText().trim()
                .takeIf { proc.waitFor() == 0 } ?: "unknown"
        } catch (e: Exception) {
            "unavailable (${e.message})"
        }

        fun sha256(f: File): String = MessageDigest.getInstance("SHA-256")
            .digest(f.readBytes())
            .joinToString("") { byte -> "%02x".format(byte) }

        val revision = git("rev-parse", "HEAD") +
            if (git("status", "--porcelain").isNotEmpty()) "-dirty" else ""

        val artifacts = listOf(
            layout.buildDirectory.file("outputs/bundle/release/app-release.aab"),
            layout.buildDirectory.file("outputs/mapping/release/mapping.txt"),
        ).map { it.get().asFile }.filter { it.exists() }

        val versionCode = android.defaultConfig.versionCode
        val report = buildString {
            appendLine("# Release provenance")
            appendLine()
            appendLine("versionCode:     $versionCode")
            appendLine("versionName:     ${android.defaultConfig.versionName}")
            appendLine("applicationId:   ${android.defaultConfig.applicationId}")
            appendLine("revision:        $revision")
            appendLine("built:           ${Instant.now()}")
            appendLine()
            appendLine("gradle:          ${gradle.gradleVersion}")
            appendLine("jdk:             ${System.getProperty("java.version")} " +
                "(${System.getProperty("java.vendor")})")
            appendLine("agp:             ${libs.versions.agp.get()}")
            appendLine("kotlin:          ${libs.versions.kotlin.get()}")
            appendLine("compose-bom:     ${libs.versions.compose.bom.get()}")
            // The NDK is a second compiler, and until it was recorded here it was the only
            // one in the build that was not. It matters more than the others rather than
            // less: a bad Kotlin toolchain fails loudly at compile time, while a bad NDK
            // ships and lands as a click in an audio callback on somebody else's phone.
            appendLine("ndk:             ${android.ndkVersion}")
            appendLine("cmake:           ${android.externalNativeBuild.cmake.version}")
            appendLine("abis:            ${android.defaultConfig.ndk.abiFilters.sorted().joinToString(", ")}")
            appendLine("compileSdk:      ${android.compileSdk}")
            appendLine("targetSdk:       ${android.defaultConfig.targetSdk}")
            appendLine("minSdk:          ${android.defaultConfig.minSdk}")
            appendLine()
            appendLine("# Resolved dependency graph: app/gradle.lockfile,")
            appendLine("# buildscript-gradle.lockfile, gradle/verification-metadata.xml")
            appendLine("# at the revision above.")
            appendLine()
            appendLine("# sha256")
            artifacts.forEach { appendLine("${sha256(it)}  ${it.name}") }
        }

        val out = layout.buildDirectory.file("outputs/provenance-$versionCode.txt").get().asFile
        out.parentFile.mkdirs()
        out.writeText(report)
        logger.lifecycle("Wrote ${out.absolutePath}")
        logger.lifecycle(report.trim())
    }
}

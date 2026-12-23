import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // The @Serializable navigation keys (nav/Dest.kt).
    alias(libs.plugins.kotlin.serialization)
}

// AGP cannot shrink ABI APK resources and build an AAB in one configuration (Google issue 402800800).
// Bundle invocations use the same native inputs with ABI delivery controlled by the bundle itself.
val abiApks = !providers.gradleProperty("zirmetoBundle").map { it.toBooleanStrict() }.getOrElse(false)

fun localEncoder(name: String) =
    providers.gradleProperty(name).map { it.isEmpty() || it.toBooleanStrict() }.getOrElse(false)

val localAdreno = localEncoder("galaxyApp")
val xclipseApp = localEncoder("xclipseApp")
val localGalaxy = localAdreno || xclipseApp
val includeAdreno = localEncoder("zirmetoAdreno")
check(!localGalaxy || !includeAdreno) { "Keep local GPU tests separate from distribution builds" }
val openclApp = localAdreno || includeAdreno
check(!openclApp || !xclipseApp) { "Select one Galaxy driver" }
val galaxyApp = openclApp || xclipseApp

android {
    namespace = "io.codemyriad.zirmeto"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    // libzirmeto_opus is built in :engine; the app's NDK strips the packaged native libraries.
    ndkVersion = libs.versions.ndk.get()
    defaultConfig {
        applicationId = "io.codemyriad.zirmeto"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // D98 (D-980): encrypted cloud backup is offered and on by default; the agent enforces the choices.
        buildConfigField("boolean", "CLOUD_BACKUP_ENABLED", "true")
        buildConfigField("boolean", "SUMMARY_PREVIEW", "false")
        buildConfigField("boolean", "PIXEL_APP", "false")
        buildConfigField("boolean", "GALAXY_APP", galaxyApp.toString())
        buildConfigField("boolean", "XCLIPSE_APP", xclipseApp.toString())
        versionCode = 60
        versionName = "0.4.2"
        if (!abiApks) ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        // Builds the graph on a scratch root (docs/architecture.md section 9).
        testInstrumentationRunner = "io.codemyriad.zirmeto.ZirmetoTestRunner"
    }
    splits {
        abi {
            isEnable = abiApks
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }
    // debug, or releaseTest for tag builds. The minified release build cannot be instrumented.
    testBuildType = providers.gradleProperty("deviceTestBuildType").getOrElse("debug")
    // Release signing is configured only when CI or a maintainer supplies the keystore and its secrets. The same
    // key signs the GitHub APK and the Play bundle, and Play App Signing holds it too (docs/release.md).
    val releaseKeystore =
        if (localGalaxy) null else providers.environmentVariable("ZIRMETO_RELEASE_KEYSTORE_FILE").orNull
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                fun secret(name: String) = providers.environmentVariable(name).orNull
                    ?: throw GradleException("ZIRMETO_RELEASE_KEYSTORE_FILE is set but $name is not.")
                storeFile = file(releaseKeystore)
                storePassword = secret("ZIRMETO_RELEASE_STORE_PASSWORD")
                keyAlias = secret("ZIRMETO_RELEASE_KEY_ALIAS")
                keyPassword = secret("ZIRMETO_RELEASE_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("debug") {
            // Distinct from the Play package so device checks install beside a user's app without touching its data.
            val preview = providers.gradleProperty("summaryPreview").map { it.toBooleanStrict() }.getOrElse(false)
            buildConfigField("boolean", "SUMMARY_PREVIEW", preview.toString())
            val pixelApp = providers.gradleProperty("pixelApp").isPresent
            buildConfigField("boolean", "PIXEL_APP", pixelApp.toString())
            check(!galaxyApp || !pixelApp) { "Select one experimental speech encoder" }
            applicationIdSuffix = ".debug"
        }
        getByName("release") {
            if (localGalaxy) {
                // A local, minified hardware test must never replace a user's installed app.
                applicationIdSuffix = if (xclipseApp) ".xclipse" else ".galaxy"
                versionNameSuffix = if (xclipseApp) "-xclipse" else "-galaxy"
            }
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
        }
        // The release build without R8, for device tests: they call app and Kotlin library members that
        // R8 removes from the minified APK. Tag builds instrument this APK, then install the published
        // release APK over it and check that it launches (scripts/ci-emulator-smoke.sh).
        create("releaseTest") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            matchingFallbacks += listOf("release")
        }
    }
    // BuildConfig.DEBUG gates StrictMode and the files/debug-root.txt override (architecture 2.5).
    buildFeatures {
        buildConfig = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        warningsAsErrors = true
        abortOnError = true
        checkDependencies = true
        // No baseline: every finding is fixed or, in lint.xml, ignored with its reason.
        lintConfig = file("lint.xml")
    }
    packaging.jniLibs.excludes += setOf("lib/armeabi-v7a/**", "lib/x86/**")
    // The conformance vectors and the golden checkpoint are :core test data, not :app test inputs.
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // LicenseAssetsTest compares the APK's copies with these repository files. Declaring them as
                // inputs, relative to their directories, re-runs the tests when one changes instead of leaving
                // them up to date or taking them from the build cache.
                it.inputs.files(
                    rootDir.resolve("THIRD_PARTY_NOTICES.md"),
                    rootDir.resolve("PRIVACY.md"),
                    rootDir.resolve("scripts/native-dependencies.json"),
                    file("src/main/assets/licenses"),
                ).withPropertyName("licenseSources").withPathSensitivity(PathSensitivity.RELATIVE)
                // The AppGraph tests seal the committed FLEURS clip, as the :data tests do.
                it.inputs.dir(rootDir.resolve("fixtures/audio"))
                    .withPropertyName("fixtures")
                    .withPathSensitivity(PathSensitivity.RELATIVE)
                it.inputs.dir(rootDir.resolve("fixtures/legacy-recording-time"))
                    .withPropertyName("legacyRecordingTime").withPathSensitivity(PathSensitivity.RELATIVE)
                // A local copy: the lambda must not capture the script object (configuration cache).
                val fixturesPath = rootDir.resolve("fixtures").absolutePath
                it.jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dzirmeto.fixtures=$fixturesPath") })
                // D84: share the copied core vector as a relocatable input to plain JVM mapping tests.
                it.inputs.dir(rootDir.resolve("core/src/test/resources/interjections"))
                    .withPropertyName("readingVectors").withPathSensitivity(PathSensitivity.RELATIVE)
                val vectorsPath = rootDir.resolve("core/src/test/resources/interjections").absolutePath
                it.jvmArgumentProviders.add(
                    CommandLineArgumentProvider { listOf("-Dzirmeto.interjections=$vectorsPath") },
                )
                // C1 reduces warmup in this test worker; :ui keeps full JIT for PNG comparison.
                // C1 otherwise reduces the code-cache default to 48 MiB, which the full Robolectric suite
                // can exhaust. Retain the normal tiered-JIT capacity and report usage at worker exit.
                // Robolectric also needs the JDK 17 opens below.
                it.jvmArgs(
                    "-XX:TieredStopAtLevel=1",
                    "-XX:ReservedCodeCacheSize=240m",
                    "-XX:+PrintCodeCache",
                    "--add-opens=java.base/java.lang=ALL-UNNAMED",
                    "--add-opens=java.base/java.util=ALL-UNNAMED",
                    "--add-opens=java.base/java.io=ALL-UNNAMED",
                    "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
                )
            }
        }
    }
    bundle {
        abi { enableSplit = true }
        language { enableSplit = false }
    }
    if (galaxyApp) {
        val jni = when {
            includeAdreno -> rootDir.resolve(".tools/adreno/jni")
            xclipseApp -> rootDir.resolve(".tools/xclipse-app/jni")
            else -> rootDir.resolve(".tools/galaxy-app/jni")
        }
        val lib = if (xclipseApp) "libzirmeto_xclipse.so" else "libzirmeto_opencl.so"
        check(jni.resolve("arm64-v8a/$lib").isFile) {
            val script = if (includeAdreno) "prepare-adreno.sh" else "prepare-app.sh"
            "Run tools/galaxy/$script for the selected GPU first"
        }
        sourceSets.getByName("main").jniLibs.directories.add(jni.path)
        // The device supplies its own driver. The linker input must stay out of the APK.
        packaging.jniLibs.excludes += setOf("**/libOpenCL.so", "**/libvulkan.so")
    }
    if (providers.gradleProperty("pixelApp").isPresent) {
        sourceSets.getByName("debug").jniLibs.srcDir(rootDir.resolve(".tools/pixel-app/jni"))
    }
    if (providers.gradleProperty("pixelEncoderProbe").isPresent || providers.gradleProperty("pixelApp").isPresent) {
        packaging.jniLibs.useLegacyPackaging = true
    }
    sourceSets {
        // The JVM tests exercise the worker even in a debug build without the native library.
        getByName("debug").java.directories.add("src/galaxy/java")
        val encoder = if (galaxyApp) "src/galaxy/java" else "src/cpu/java"
        getByName("release").java.directories.add(encoder)
        getByName("releaseTest").java.directories.add(encoder)
        getByName("releaseTest").java.directories.add("src/release/java")
        // Device tests read the committed CC-BY-4.0 FLEURS clip from fixtures/audio. The local-only YouTube clips
        // (tools/fetch-youtube-audio.sh output in src/androidTest/assets) are packaged when present and never
        // committed. The private meeting clips (tools/private-fixtures) go into the :bench APK only.
        getByName("androidTest") {
            if (providers.gradleProperty("pixelEncoderProbe").isPresent) {
                java.srcDir(rootDir.resolve("tools/pixel-encoder"))
                jniLibs.srcDir(rootDir.resolve(".tools/pixel/jni"))
                assets.directories.add(rootDir.resolve(".tools/pixel/assets").path)
            }
            assets.directories.add(rootDir.resolve("fixtures/audio").path)
            assets.directories.add(rootDir.resolve("third_party/zirmeto-ux/vectors/transcription-parity").path)
            // Opt-in paired and comparable native benchmarks. The reference library and comparable WAVs
            // only enter the test APK.
            if (providers.gradleProperty("cohereBenchmark").isPresent) {
                java.srcDir(rootDir.resolve("tools/cohere-benchmark"))
                java.srcDir(rootDir.resolve(".tools/cohere-reference/src"))
                jniLibs.srcDir(rootDir.resolve(".tools/cohere-reference/jni"))
                assets.directories.add(rootDir.resolve(".tools/cohere-reference/assets").path)
            }
        }
        // The loopback network configuration and the test files provider of the instrumented build types
        // (src/instrumented).
        for (type in listOf("debug", "releaseTest")) {
            getByName(type) {
                res.directories.add("src/instrumented/res")
                java.directories.add("src/instrumented/java")
            }
        }
    }
}

if (galaxyApp) {
    androidComponents.onVariants {
        it.sources.manifests.addStaticManifestFile("src/galaxy/AndroidManifest.xml")
        if (openclApp) it.sources.manifests.addStaticManifestFile("src/opencl/AndroidManifest.xml")
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    // The design system and the stateless screens (docs/design/ui.md).
    implementation(project(":ui"))
    implementation(project(":core"))
    implementation(project(":app-logic"))
    // The native wrappers, libzirmeto_opus, sherpa-onnx and the zstd-jni AAR (engine/build.gradle.kts).
    implementation(project(":engine"))
    // The Room catalogue, DataStore settings and file repositories that AppGraph wires (architecture 2.3 and 2.5).
    implementation(project(":data"))
    // Catalogue exposes the Room database (it closes it in tests); :data keeps Room as an implementation detail.
    implementation(libs.room.runtime)
    implementation(libs.coroutines.android)
    // ProcessingService: LifecycleService, ServiceCompat, NotificationCompat, getContextForLanguage; ProcessLifecycleOwner
    // for ON_START (architecture 5.3 and 5.7).
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.service)
    implementation(libs.lifecycle.process)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    // MainActivity is an AppCompatActivity only for AppCompatDelegate.setApplicationLocales (architecture 6).
    implementation(libs.appcompat)
    // The Compose UI: one activity, Navigation 3 destinations, one ViewModel per destination.
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.bundles.compose)
    implementation(libs.bundles.navigation3)
    implementation(libs.serialization.json)
    // The JVM unit tests decompress with the zstd-jni jar, which carries the desktop natives.
    testImplementation(libs.zstd.jni)
    testImplementation(libs.org.json)
    testImplementation(testFixtures(project(":app-logic")))
    // FakeRecorder: the recorder's XREC side of a link, for the recorder sync tests.
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.bundles.testing.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    // Espresso.pressBack in AppShellTest: it reaches the focused window, so a sheet gets back first.
    testImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.coroutines.test)
    // ModelDownloadDeviceTest compresses its loopback model files; the APK already carries the AAR (:engine).
    androidTestImplementation("${libs.zstd.jni.get()}@aar")
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
    // enableAccessibilityChecks() runs only on a device: under Robolectric ATF skips Compose content (P2 outcome).
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.compose.ui.test.junit4.accessibility)
    // ScreenAccessibilityTest shows :ui screens in the empty ComponentActivity of this manifest. It is in both device
    // test build types (tag builds instrument releaseTest), and their manifests make it not exported. The release
    // build does not have it.
    debugImplementation(platform(libs.compose.bom))
    debugImplementation(libs.compose.ui.test.manifest)
    "releaseTestImplementation"(platform(libs.compose.bom))
    "releaseTestImplementation"(libs.compose.ui.test.manifest)
}

// Keep the documented install paths while publishing ABI-specific outputs in the generated metadata.
for (variant in listOf("debug", "release", "releaseTest")) {
    val capitalized = variant.replaceFirstChar { it.uppercase() }
    val signed = !localGalaxy && providers.environmentVariable("ZIRMETO_RELEASE_KEYSTORE_FILE").isPresent
    val suffix = if (variant == "debug" || signed) "" else "-unsigned"
    val universal = layout.buildDirectory.file("outputs/apk/$variant/app-universal-$variant$suffix.apk")
    val legacy = layout.buildDirectory.file("outputs/apk/$variant/app-$variant$suffix.apk")
    val alias = tasks.register("stage${capitalized}UniversalApk") {
        dependsOn("package$capitalized")
        inputs.file(universal)
        outputs.file(legacy)
        doLast { universal.get().asFile.copyTo(legacy.get().asFile, overwrite = true) }
    }
    tasks.matching { it.name == "assemble$capitalized" }.configureEach { finalizedBy(alias) }
}

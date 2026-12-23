plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.android.lint) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.detekt)
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("config/detekt/detekt.yml"))
    baseline = file("config/detekt/baseline.xml")
    source.setFrom(
        files(
            "app-logic/src/main/kotlin",
            "app-logic/src/test/kotlin",
            "app-logic/src/testFixtures/kotlin",
            "app-logic/build.gradle.kts",
            "app/src/main/java",
            "app/src/debug/java",
            "app/src/galaxy/java",
            "app/src/cpu/java",
            "app/src/test/java",
            "app/src/androidTest/java",
            "bench/src/main/java",
            "core/src/main/kotlin",
            "core/src/test/kotlin",
            "core/src/testFixtures/kotlin",
            "data/src/main/kotlin",
            "data/src/test/kotlin",
            "data/src/androidTest/kotlin",
            "engine/src/main/kotlin",
            "engine/src/test/kotlin",
            "ui/src/main/kotlin",
            "ui/src/test/kotlin",
            "ui/src/androidTest/kotlin",
            "tools/asr-eval",
            "build.gradle.kts",
            "settings.gradle.kts",
            "app/build.gradle.kts",
            "bench/build.gradle.kts",
            "core/build.gradle.kts",
            "data/build.gradle.kts",
            "engine/build.gradle.kts",
            "ui/build.gradle.kts",
        ),
    )
    parallel = true
}

dependencies {
    detektPlugins(libs.detekt.formatting)
}

// The JVM checks CI and every phase run: :core:test plus, for each Android module, verifyRoborazziDebug where the
// Roborazzi plugin is applied (it runs the unit tests and compares the screenshots with the committed goldens) and
// testDebugUnitTest otherwise. The task paths are resolved lazily, after every module has applied its plugins.
val ciTest = tasks.register("ciTest") {
    group = "verification"
    description = "Runs the JVM, Robolectric and screenshot tests of every module."
    dependsOn(":core:test", ":app-logic:test")
}
val perfGate = providers.environmentVariable("ZIRMETO_PERF_GATE").orElse("")

// Robolectric downloads its android-all runtime jars itself, at test-class init, from repo1.maven.org by default:
// the Gradle repositories in settings.gradle.kts do not apply to it. Shared GitHub-hosted runner IPs get HTTP 429
// there (nightly run 47022520402 after Robolectric 4.18, D-1258), so point it at the same Google Maven Central
// mirror the build resolves through (D-1243). CI also caches ~/.m2/repository/org/robolectric (android.yml).
val robolectricRepoUrl = "https://maven-central.storage-download.googleapis.com/maven2/"
subprojects {
    val module = this
    val perfGateValue = perfGate
    tasks.withType<Test>().configureEach {
        inputs.property("ZIRMETO_PERF_GATE", perfGateValue)
        environment("ZIRMETO_PERF_GATE", perfGateValue.get())
        systemProperty("robolectric.dependency.repo.url", robolectricRepoUrl)
    }
    listOf("com.android.application", "com.android.library").forEach { androidPlugin ->
        pluginManager.withPlugin(androidPlugin) {
            ciTest.configure {
                dependsOn(
                    provider {
                        val screenshots = module.pluginManager.hasPlugin("io.github.takahirom.roborazzi")
                        if (screenshots) "${module.path}:verifyRoborazziDebug" else "${module.path}:testDebugUnitTest"
                    },
                )
            }
        }
    }
}

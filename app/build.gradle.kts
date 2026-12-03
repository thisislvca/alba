import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import java.util.Properties

plugins {
    alias(libs.plugins.alba.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.sentry)
    alias(libs.plugins.roborazzi)
}

// Release builds stay unsigned. Only the isolated release job receives the upload key.
val sentryPropertiesFile = file(providers.environmentVariable("ALBA_SENTRY_PROPERTIES")
    .getOrElse("${System.getProperty("user.home")}/.config/alba/sentry/sentry.properties"))
val sentryProperties = Properties()
if (sentryPropertiesFile.isFile) {
    sentryProperties.load(providers.fileContents(layout.file(provider { sentryPropertiesFile })).asText.get().reader())
}
val sentryDsn = providers.environmentVariable("ALBA_SENTRY_DSN")
    .getOrElse(sentryProperties.getProperty("dsn", "")).trim()
val sentryDsnLiteral = "\"" + sentryDsn.replace("\\", "\\\\").replace("\"", "\\\"")
    .replace("\n", "\\n").replace("\r", "\\r") + "\""

val releaseVersionName = providers.gradleProperty("albaVersionName")
val releaseVersionCode = providers.gradleProperty("albaVersionCode")
require(releaseVersionName.isPresent == releaseVersionCode.isPresent) { "Supply both albaVersionName and albaVersionCode." }
val appVersionName = releaseVersionName.getOrElse("0.1.0")
val appVersionCode = releaseVersionCode.getOrElse("1").toInt()
require(appVersionName.matches(Regex("(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)"))) { "Invalid Alba version name." }
require(appVersionCode in 1..2100000000) { "Invalid Alba version code." }
// The remote protocol status document (see README, "Pausing writes remotely"). Forks and other distributors point it at
// their own copy, or pass an empty value to build without remote pauses.
val protocolStatusUrl = providers.gradleProperty("albaProtocolStatusUrl")
    .getOrElse("https://raw.githubusercontent.com/thisislvca/alba/main/status/protocol-status.json").trim()
require(protocolStatusUrl.isEmpty() || protocolStatusUrl.matches(Regex("https://[^\\s\"'\\\\$]+"))) {
    "albaProtocolStatusUrl must be an https URL without spaces, quotes, backslashes or dollar signs."
}

android {
    namespace = "me.lvca.alba.app"

    defaultConfig {
        applicationId = "me.lvca.alba"
        // Prepares the emulator before each test; see AlbaTestRunner.
        testInstrumentationRunner = "me.lvca.alba.app.testing.AlbaTestRunner"
        versionCode = appVersionCode
        versionName = appVersionName
        resourceConfigurations += listOf("en", "it")
        buildConfigField(
            "String",
            "SENTRY_DSN",
            sentryDsnLiteral,
        )
        buildConfigField("String", "PROTOCOL_STATUS_URL", "\"$protocolStatusUrl\"")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            buildConfigField("String", "SENTRY_ENVIRONMENT", "\"development\"")
        }
        release {
            buildConfigField("String", "SENTRY_ENVIRONMENT", "\"${providers.environmentVariable("ALBA_RELEASE_ENVIRONMENT").getOrElse("family-beta")}\"")
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildTypes {
        for (name in listOf("benchmark", "profile")) {
            create(name) {
                initWith(getByName("release"))
                applicationIdSuffix = ".benchmark"
                signingConfig = signingConfigs.getByName("debug")
                isDebuggable = false
                isMinifyEnabled = name == "benchmark"
                matchingFallbacks += "release"
                buildConfigField("String", "SENTRY_DSN", "\"\"")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    lint {
        checkReleaseBuilds = true
    }

    // Fakes that both the JVM tests and the device tests use.
    sourceSets {
        getByName("test").kotlin.directories += "src/sharedTest/java"
        getByName("androidTest").kotlin.directories += "src/sharedTest/java"
        // The fixture account that tests, store screenshots and the benchmark and profile builds run on.
        for (name in listOf("test", "androidTest", "benchmark", "profile")) {
            getByName(name).kotlin.directories += "src/fixtureAccount/java"
        }
    }
}

// The fixture library is for tests, store screenshots and benchmarks. A release that reached it would ship a fake account
// and its media, so `check` (and CI) fails if anything puts it on the release runtime classpath.
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val root = variant.runtimeConfiguration.incoming.resolutionResult.rootComponent
        val excludesFixtures = tasks.register("checkReleaseExcludesFixtures") {
            group = "verification"
            description = "Fails if :fixture-library is on the release runtime classpath."
            doLast {
                val seen = mutableSetOf<ResolvedComponentResult>()
                val pending = ArrayDeque(listOf(root.get()))
                while (pending.isNotEmpty()) {
                    val component = pending.removeFirst()
                    if (!seen.add(component)) continue
                    component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { pending += it.selected }
                }
                val fixtures = seen.mapNotNull { (it.id as? ProjectComponentIdentifier)?.projectPath }.filter { it == ":fixture-library" }
                check(fixtures.isEmpty()) { "The release runtime classpath includes $fixtures; the fixture library is test-only." }
            }
        }
        tasks.named("check") { dependsOn(excludesFixtures) }
    }
}

// Screenshot goldens live with the tests. CI records and verifies them on Linux; see README "Testing".
roborazzi {
    outputDir.set(file("src/test/screenshots"))
}

// The goldens decide whether a verify run passes, but Roborazzi does not declare them as test inputs. Declared here, a
// change to them re-runs the tests instead of reusing a result from the build cache.
tasks.withType<Test>().configureEach {
    inputs.files(fileTree("src/test/screenshots"))
        .withPropertyName("screenshotGoldens")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

sentry {
    ignoredBuildTypes.set(setOf("benchmark", "profile"))
    org.set(sentryProperties.getProperty("org", "mannaworks"))
    projectName.set(sentryProperties.getProperty("project", "alba-android"))
    sentryProperties.getProperty("authToken")?.takeIf(String::isNotBlank)?.let(authToken::set)
    includeProguardMapping.set(true)
    autoUploadProguardMapping.set(!sentryProperties.getProperty("authToken").isNullOrBlank())
    includeSourceContext.set(false)
    includeDependenciesReport.set(false)
    telemetry.set(false)
    tracingInstrumentation { enabled.set(false) }
    autoInstallation { enabled.set(false) }
}

dependencies {
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.exif)
    implementation(libs.androidx.print)
    implementation(libs.media3.player)
    implementation(libs.media3.ui)
    implementation(libs.androidx.room.runtime)
    implementation(project(":engine"))
    implementation(project(":protocol-icloud-web"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.sentry.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.adaptive)
    implementation(libs.compose.material3.adaptive.layout)
    implementation(libs.compose.ui.tooling.preview)

    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    // The fixture account: tests, store screenshots and the benchmark and profile builds only, never a release.
    testImplementation(project(":fixture-library"))
    androidTestImplementation(project(":fixture-library"))
    add("benchmarkImplementation", project(":fixture-library"))
    add("profileImplementation", project(":fixture-library"))

    testImplementation(libs.junit)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.androidx.espresso.core)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.services.storage)
    // Compose's test rules inject input through Espresso; pin a release that supports current Android versions.
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.compose.ui.test.junit4)
}

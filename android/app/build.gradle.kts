import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("io.github.takahirom.roborazzi")
}

// ── Release signing ───────────────────────────────────────────────────────────
// Credentials are read from keystore.properties (gitignored).
// To set up on a new machine: copy openrs-release.jks + keystore.properties
// into the android/ directory. See docs/signing-setup.md for details.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().also { props ->
    if (keystorePropsFile.exists()) props.load(keystorePropsFile.inputStream())
}

// ── Release identity — the ONE place a release's version is set (#214) ─────────────────────────────────
// versionName, the Settings label, the APK filename, the expected tag (android-v<name>), BuildConfig, export and crash
// metadata all derive from these. versionCode must be strictly higher for every distributed production build (RC and
// stable); CI rejects a reused code. Room / export schema versions are separate and unaffected.
val releaseBase = "2.2.7"
val releaseStage = "rc"          // "rc" for a release candidate, "" for stable
val releaseCandidate = 8         // ignored when releaseStage is ""
val releaseVersionCode = 39     // 39 = rc.8 (38 = rc.7 maintenance asset openrs-2.2.7-rc.7-build38.apk, 37 = rc.7 tag)
val literalReleaseName = if (releaseStage.isEmpty()) releaseBase else "$releaseBase-$releaseStage.$releaseCandidate"

// A nightly (#362): -PnightlyDate=YYYYMMDD (the run's UTC date, passed in — never this machine's clock) makes the build
// <base>-nightly.YYYYMMDD with the code (YYYYMMDD − 20000000) × 10, e.g. 20261201 → 2612010; slots 1–9 of a date are
// left for other builds (a stable cut takes slot 9). Without the property the build is the literal release above, so
// releaseStage is "rc" or "" only: the stage "nightly" in this file is refused, as is a date after the build's UTC date.
// android/scripts/verify-release.sh derives an earlier nightly tag's code by the same rule (test: test-verify-release.sh).
if (releaseStage == "nightly") throw GradleException(
    "releaseStage = \"nightly\" is not a stage of this file: a nightly is built with -PnightlyDate=YYYYMMDD (#362)")
if (releaseStage != "rc" && releaseStage.isNotEmpty()) throw GradleException(
    "releaseStage = \"$releaseStage\" is not \"rc\" or \"\" (#362)")
val nightlyDate: Int? = project.findProperty("nightlyDate")?.toString()?.let { raw ->
    if (raw.isBlank()) throw GradleException("-PnightlyDate is empty: a nightly build needs its UTC date as YYYYMMDD (#362)")
    if (!Regex("""\d{8}""").matches(raw)) throw GradleException("-PnightlyDate=$raw is not YYYYMMDD (eight digits, #362)")
    val date = try {
        LocalDate.parse(raw, DateTimeFormatter.BASIC_ISO_DATE)   // ISO formatters resolve STRICT: no 31 Nov, no 29 Feb 2027
    } catch (_: DateTimeParseException) {
        throw GradleException("-PnightlyDate=$raw is not a calendar date (#362)")
    }
    val today = LocalDate.now(ZoneOffset.UTC)
    if (date.isAfter(today)) throw GradleException("-PnightlyDate=$raw is after today ($today UTC): a nightly is named by its run's date (#362)")
    raw.toInt().also { if (it < 20_000_000) throw GradleException("-PnightlyDate=$raw is before 2000: the code rule needs 2000 or later (#362)") }
}
val nightlyVersionCode: Int? = nightlyDate?.let { (it - 20_000_000) * 10 }
nightlyVersionCode?.let {
    if (it <= releaseVersionCode) throw GradleException("nightly code $it is not above the file's $releaseVersionCode (#362)")
}
val releaseName = if (nightlyDate != null) "$releaseBase-nightly.$nightlyDate" else literalReleaseName
val versionCodeOfBuild = nightlyVersionCode ?: releaseVersionCode

// The old -PrcSuffix flag appended an RC label separately from versionName; refuse it so nothing builds a mismatch.
project.findProperty("rcSuffix")?.toString()?.takeIf { it.isNotBlank() }?.let {
    throw GradleException("-PrcSuffix is no longer used: the release ($releaseName) is set in app/build.gradle.kts (#214)")
}

// Source revision for BuildConfig / exports. Local builds append it to the debug versionName; "unknown" without git.
fun git(vararg args: String): String = try {
    providers.exec { commandLine("git", *args); isIgnoreExitValue = true }.standardOutput.asText.get().trim()
} catch (_: Exception) { "" }
val sourceCommit = git("rev-parse", "--short=12", "HEAD").ifEmpty { "unknown" }
// Dirty = anything in the android/ tree (all the APK is built from) differs from HEAD: modified tracked files AND
// untracked files git doesn't ignore — a new Kotlin source or resource enters the build without being committed.
// Ignored files (build/, local.properties, keystore) don't count.
val sourceDirty = git("status", "--porcelain", "--untracked-files=all", "--", rootProject.projectDir.absolutePath).isNotEmpty()

val localPropsFile = rootProject.file("local.properties")
val localProps = Properties().also { props ->
    if (localPropsFile.exists()) props.load(localPropsFile.inputStream())
}

// API keys (#235): local.properties (contributors), else the environment (CI's publish-release passes its secrets).
// Optional for every build — no Maps key gives a blank map, no weather key no weather request. A published release needs
// Maps: scripts/check-release-config.sh fails the job before the build, scripts/verify-release.sh checks the APK.
// Never log a resolved value.
fun apiKey(name: String): String =
    (localProps[name] as? String)?.takeIf { it.isNotBlank() } ?: providers.environmentVariable(name).orNull.orEmpty()

android {
    namespace = "com.openrs.dash"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.openrs.dash"
        minSdk = 28
        targetSdk = 35
        versionCode = versionCodeOfBuild
        versionName = releaseName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "OPENWEATHER_API_KEY", "\"${apiKey("OPENWEATHER_API_KEY")}\"")

        buildConfigField("String", "RELEASE_BASE", "\"$releaseBase\"")
        buildConfigField("String", "RELEASE_NAME", "\"$releaseName\"")
        buildConfigField("String", "SOURCE_COMMIT", "\"$sourceCommit\"")
        buildConfigField("boolean", "SOURCE_DIRTY", "$sourceDirty")

        // Google Maps API key — injected into AndroidManifest via manifestPlaceholders
        manifestPlaceholders["MAPS_API_KEY"] = apiKey("MAPS_API_KEY")
    }

    signingConfigs {
        create("release") {
            val sf = keystoreProps["storeFile"] as? String
            if (sf != null) {
                storeFile     = rootProject.file(sf)
                storePassword = keystoreProps["storePassword"] as String
                keyAlias      = keystoreProps["keyAlias"]      as String
                keyPassword   = keystoreProps["keyPassword"]   as String
            }
        }
    }

    // Rename output APKs from the release identity:
    //   debug:   openRS_v{releaseName}-staging-debug.apk
    //   release: openRS_v{releaseName}.apk   (e.g. openRS_v2.2.7-rc.7.apk — matches tag android-v2.2.7-rc.7)
    applicationVariants.all {
        val variant = this
        variant.outputs.all {
            val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            output.outputFileName = when (variant.buildType.name) {
                "debug"   -> "openRS_v$releaseName-staging-debug.apk"
                "release" -> "openRS_v$releaseName.apk"
                else      -> output.outputFileName
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
            // Local iterations: the target release + source revision (+ ".dirty" with uncommitted changes) — never a
            // new public RC number per build. e.g. 2.2.7-rc.7-dev+1c3e602a9b1d.dirty
            versionNameSuffix = "-dev+$sourceCommit" + if (sourceDirty) ".dirty" else ""
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // #283: Robolectric tests that compose production UI (HeaderRecMarkerTest) need the app's drawables and fonts
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false  // CI runs lint explicitly. Release assembly remains separate.
    }
}

dependencies {
    // ── Jetpack Compose (Phone UI) ──────────────────────────
    val composeBom = platform("androidx.compose:compose-bom:2025.11.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")

    // ── Kotlin Coroutines ───────────────────────────────────
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // ── AndroidX Core ───────────────────────────────────────
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // ── Room (Session History) ──────────────────────────────
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // ── Haze (Backdrop Blur / Glassmorphism) ──────────────────
    implementation("dev.chrisbanes.haze:haze:1.5.1")

    // ── Maps & Location ───────────────────────────────────────
    implementation("com.google.android.gms:play-services-maps:19.0.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("com.google.maps.android:maps-compose:6.4.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // ── Testing ─────────────────────────────────────────────
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20231013")
    // Real Room (production DriveDatabase + DriveDao) on the JVM for the recorder tests (#236); test-only, pinned.
    // Runs on SDK 35, the app's target (app/src/test/resources/robolectric.properties); Java 17 (CI) suffices for it.
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    // Screenshot tests of the main screens (src/testDebug/, goldens in src/testDebug/screenshots/); test-only, pinned
    testDebugImplementation("io.github.takahirom.roborazzi:roborazzi:1.60.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// ── Robolectric's Android jars, fetched by Gradle ───────────
// Robolectric downloads the Android framework jar of each SDK a test runs on (android-all-instrumented) from inside the
// test JVM, with no retry; on CI that download failed under load and turned whole classes red (MavenArtifactFetcher). Gradle
// resolves them here instead (its own retries and cache, which CI keeps), copies them to one folder, and the tests run
// Robolectric offline from it. One line per SDK a test runs on: robolectric.properties (35) and every @Config(sdk = …);
// a test on an SDK missing here fails with Robolectric's "Unable to locate dependency". Versions: Robolectric 4.14.1's
// DefaultSdkProvider, so they change with the Robolectric version above.
// One configuration per jar: in a single one Gradle would resolve the three versions of one module to the newest.
val robolectricAndroidAll = mapOf(
    32 to "12.1-robolectric-8229987-i7",
    33 to "13-robolectric-9030017-i7",
    35 to "15-robolectric-12650502-i7",
).map { (sdk, version) ->
    configurations.create("robolectricAndroidAll$sdk") { isTransitive = false }.also {
        dependencies.add(it.name, "org.robolectric:android-all-instrumented:$version")
    }
}
val robolectricJars = tasks.register<Sync>("robolectricJars") {
    from(robolectricAndroidAll)
    into(layout.buildDirectory.dir("robolectric-jars"))
}

/** Points Robolectric at the synced folder; the jars are an input by content, so the path never breaks the build cache. */
class RobolectricOffline(
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) val jars: Provider<Directory>,
) : CommandLineArgumentProvider {
    override fun asArguments() = listOf(
        "-Drobolectric.offline=true",
        "-Drobolectric.dependency.dir=${jars.get().asFile.absolutePath}",
    )
}
tasks.withType<Test>().configureEach {
    // CI diagnostics: name tests as they start and end without exposing their stdout/stderr. A class-level event
    // also locates hangs in setup/teardown; leave local runs and the full test/golden selection unchanged.
    if (providers.environmentVariable("OPENRS_CI_TEST_PROGRESS").orNull == "true") {
        testLogging {
            events("started", "passed", "failed", "skipped")
            minGranularity = 2
            displayGranularity = 2
            showStandardStreams = false
        }
    }
    dependsOn(robolectricJars)
    repairNotice(this)
    jvmArgumentProviders.add(RobolectricOffline(robolectricJars.flatMap { layout.buildDirectory.dir("robolectric-jars") }))
}

/**
 * Q240: the privacy scan passes a plain PNG in `src/testDebug/screenshots/` without a reviewer's OK, trusting that a
 * screenshot test renders it from demo data. A full `testDebugUnitTest` run fails when that folder holds a file no
 * screenshot test compared or recorded in the run (`GoldenLedger`, in `src/testDebug/`). A run with `--tests` draws only
 * some goldens, so it skips the check. The folder is an input, so a file added there reruns the tests rather than
 * taking a cached result that never checked it.
 */
val goldensFolder: File = file("src/testDebug/screenshots")
val goldensWritten: File = layout.buildDirectory.dir("tmp/goldens-written").get().asFile
val testsFiltered = gradle.startParameter.taskRequests.any { r -> r.args.any { it == "--tests" || it.startsWith("--tests=") } }
tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }.configureEach {
    inputs.dir(goldensFolder).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("goldens")
    doFirst { goldensWritten.deleteRecursively() }
    doLast {
        if (testsFiltered) {
            logger.lifecycle("Q240 orphan-golden check skipped: a --tests run does not draw every golden")
            return@doLast
        }
        val written = goldensWritten.list().orEmpty().toSet()
        val orphans = goldensFolder.list().orEmpty().filter { it !in written }.sorted()
        check(orphans.isEmpty()) {
            "Q240: src/testDebug/screenshots/ holds ${orphans.size} file(s) no screenshot test compared or recorded " +
                "in this run: ${orphans.joinToString()}. Delete a golden no test draws any more; a picture from " +
                "anywhere else does not belong in that folder."
        }
        logger.lifecycle("Q240 orphan-golden check: ${written.size} golden(s) drawn, none orphaned")
    }
}

/**
 * #618: when the test plugin `ComposeMainDispatcherRepair` finds Compose's main dispatcher stalled at a test's start, it
 * writes one line to that test's stderr. Gradle does not print test output, and CI keeps the reports only for a failed
 * run, so on a green run nobody saw a repair or which test left the work behind. This copies the line to the build log
 * with the test it ran in and the test that finished before it (the unit tests run in one JVM per task: Gradle's
 * default of one fork).
 */
fun repairNotice(task: Test) {
    var previous = "none (first test of the JVM)"
    task.addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) {}
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {}
        override fun beforeTest(test: TestDescriptor) {}
        override fun afterTest(test: TestDescriptor, result: TestResult) {
            previous = "${test.className} > ${test.name}"
        }
    })
    task.addTestOutputListener { test, event ->
        if (event.destination == TestOutputEvent.Destination.StdErr &&
            event.message.startsWith("ComposeMainDispatcherRepair:")
        ) {
            task.logger.lifecycle(
                "#618 Compose main dispatcher repaired at the start of ${test.className} > ${test.name}; " +
                    "the test before it in this JVM: $previous",
            )
        }
    }
}

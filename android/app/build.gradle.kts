import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0"
}

// -Pscreenshots draws the screens into build/screenshots and checks their accessibility (Robolectric and Roborazzi).
val screenshots = providers.gradleProperty("screenshots").isPresent

android {
    namespace = "dev.simbridge"
    compileSdk = 35
    ndkVersion = "28.2.13676358" // strips libsimbridge_opus.so of :link

    defaultConfig {
        applicationId = "dev.simbridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.0.1-phase0"
        resourceConfigurations += listOf("en", "fa") // also of the libraries
        ndk { abiFilters += "arm64-v8a" } // as :link, whatever the libraries bring
    }

    buildTypes {
        release {
            // Only the libraries are shrunk; our own code is kept whole and nothing is renamed (proguard-rules.pro).
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true // BuildConfig.DEBUG, also in the shell server
    }

    if (screenshots) sourceSets.getByName("test").kotlin.srcDir("src/screenshots/java")

    testOptions {
        unitTests.isIncludeAndroidResources = screenshots
        unitTests.all { test ->
            test.maxHeapSize = "1g"
            if (screenshots) {
                test.systemProperty("roborazzi.test.record", "true")
                test.systemProperty("simbridge.screenshots", layout.buildDirectory.dir("screenshots").get().asFile.path)
                providers.gradleProperty("only").orNull?.let { test.systemProperty("simbridge.only", it) }
                test.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
            }
            // The adb binary of this SDK is used as an independent reference (AdbKeyTest).
            test.systemProperty("simbridge.adb", sdkDirectory.resolve("platform-tools/adb").path)
            // -PadbInterop also runs AdbInteropTest, which starts a private adb server.
            test.systemProperty("simbridge.adbInterop", providers.gradleProperty("adbInterop").isPresent.toString())
            providers.gradleProperty("adbTranscript").orNull?.let { test.systemProperty("simbridge.adbTranscript", it) }
            test.testLogging { events("failed", "skipped") }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The licence texts of "About" are the files of this repository, not copies.
abstract class CopyLicences : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val texts: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val target: DirectoryProperty

    @TaskAction
    fun copy() {
        val directory = target.get().dir("licences").asFile.apply { deleteRecursively(); mkdirs() }
        texts.forEach { it.copyTo(directory.resolve(it.name.substringBefore('.') + ".txt")) }
    }
}

androidComponents.onVariants { variant ->
    val copy = tasks.register<CopyLicences>("copy${variant.name.replaceFirstChar(Char::uppercase)}Licences") {
        texts.from(rootProject.file("NOTICE"), rootProject.file("LICENSE-Apache-2.0.txt"), file("src/main/OFL-1.1.txt"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(copy, CopyLicences::target)
}

dependencies {
    implementation(project(":link"))
    implementation(project(":remote"))

    // Apache-2.0, part of the app (see NOTICE).
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")

    testImplementation("junit:junit:4.13.2") // EPL-1.0, tests only
    // Apache-2.0, tests only: the TLS stack Android itself uses, for a TLS exporter on the JVM.
    testImplementation("org.conscrypt:conscrypt-openjdk-uber:2.6.3")
    // Apache-2.0, tests only: an independent QR encoder and reader.
    testImplementation("com.google.zxing:core:3.5.3")

    if (screenshots) {
        // All Apache-2.0 or MIT, tests only.
        testImplementation(platform("androidx.compose:compose-bom:2025.02.00"))
        testImplementation("androidx.compose.ui:ui-test-junit4")
        testImplementation("org.robolectric:robolectric:4.14.1")
        testImplementation("io.github.takahirom.roborazzi:roborazzi:1.43.1")
        testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.43.1")
    }
}

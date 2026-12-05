import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.simbridge.remote"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        targetSdk = 35
        abortOnError = true
        warningsAsErrors = false
    }

    // The other phone in memory; also used by the tests of :link.
    sourceSets.getByName("test").kotlin.srcDir("src/testShared/java")

    testOptions {
        targetSdk = 35
        unitTests.all { test ->
            test.maxHeapSize = "1g"
            test.testLogging { events("failed", "skipped") }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Keys, small files, wake locks: what both roles need. Brings dev.simbridge:protocol.
    api(project(":link"))

    // Apache-2.0, part of the app (see NOTICE).
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.google.zxing:core:3.5.3") // reads QR codes, nothing else of it is used

    testImplementation("junit:junit:4.13.2") // EPL-1.0, tests only
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3") // Apache-2.0, tests only
    // Apache-2.0, tests only: a real SQLite on this computer.
    testImplementation("org.xerial:sqlite-jdbc:3.36.0.3")
}

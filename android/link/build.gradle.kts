import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val cmakeVersion = "3.31.6"

// The same C sources for the JVM of this computer, for the unit tests and the harness. Not part of the app.
val opusHostDirectory: Provider<Directory> = layout.buildDirectory.dir("opus-host")
val opusHost by tasks.registering {
    val cmake = android.sdkDirectory.resolve("cmake/$cmakeVersion/bin")
    val sources = layout.projectDirectory.dir("src/main/cpp").asFile
    val target = opusHostDirectory.get().asFile
    val javaHome = System.getProperty("java.home")
    inputs.dir(sources)
    outputs.dir(target)
    doLast {
        fun run(vararg command: String) {
            val process = ProcessBuilder(*command).redirectErrorStream(true).apply { environment()["JAVA_HOME"] = javaHome }.start()
            val text = process.inputStream.bufferedReader().readText()
            if (process.waitFor() != 0) throw GradleException("${command.first()} failed\n$text")
        }
        run("$cmake/cmake", "-S", sources.path, "-B", target.path, "-G", "Ninja", "-DCMAKE_MAKE_PROGRAM=$cmake/ninja", "-DCMAKE_BUILD_TYPE=Release")
        run("$cmake/cmake", "--build", target.path, "--parallel", "2")
    }
}

android {
    namespace = "dev.simbridge.link"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        ndk { abiFilters += "arm64-v8a" }
    }

    // libopus, see src/main/cpp/UPSTREAM.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = cmakeVersion
        }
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

    sourceSets.getByName("test").kotlin.srcDir("../remote/src/testShared/java")

    testOptions {
        targetSdk = 35
        unitTests.all { test ->
            test.testLogging { events("failed", "skipped") }
            test.dependsOn(opusHost)
            test.systemProperty("java.library.path", opusHostDirectory.get().asFile.path)
            providers.gradleProperty("opusFuzz").orNull?.let { test.systemProperty("simbridge.opusFuzz", it) }
            providers.gradleProperty("opusExchange").orNull?.let { test.systemProperty("simbridge.opusExchange", it) }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Built from ../../protocol/kotlin (includeBuild in settings.gradle.kts). Brings protobuf-kotlin-lite (BSD-3-Clause).
    api("dev.simbridge:protocol:0.1.0")

    testImplementation("junit:junit:4.13.2") // EPL-1.0, tests only

    // The second Android phone against this side (second/SecondPhoneTest). Not part of :link itself.
    testImplementation(project(":remote"))
    testImplementation("org.xerial:sqlite-jdbc:3.36.0.3") // Apache-2.0, tests only
}

// For harness.sh: the classpath of the unit tests, which contain the harness.
afterEvaluate {
    val testClasspath = tasks.named<Test>("testDebugUnitTest").get().classpath
    val file = layout.buildDirectory.file("harness.classpath")
    tasks.register("harnessClasspath") {
        dependsOn(testClasspath, opusHost)
        inputs.files(testClasspath)
        outputs.file(file)
        doLast { file.get().asFile.writeText(testClasspath.asPath) }
    }
}

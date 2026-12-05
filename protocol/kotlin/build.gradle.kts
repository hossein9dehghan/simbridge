import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm") version "2.1.0"
    id("com.google.protobuf") version "0.9.4"
}

group = "dev.simbridge"
version = "0.1.0"

val protobufVersion = "4.29.3"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The single source of truth is ../simbridge.proto; copy just that file so protoc never scans the
// rest of protocol/ (which contains this build's own output directories).
val syncProto by tasks.registering(Sync::class) {
    from(layout.projectDirectory.file("../simbridge.proto"))
    into(layout.buildDirectory.dir("proto-src"))
}

sourceSets {
    main {
        proto {
            srcDir(syncProto)
        }
    }
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:$protobufVersion"
    }
    generateProtoTasks {
        all().configureEach {
            dependsOn(syncProto)
            builtins {
                named("java") { option("lite") }
                create("kotlin") { option("lite") }
            }
        }
    }
}

tasks.matching { it.name.startsWith("extract") && it.name.endsWith("Proto") }.configureEach {
    dependsOn(syncProto)
}

dependencies {
    // Lite runtime only: the same artifact works on Android without the full protobuf-java.
    api("com.google.protobuf:protobuf-kotlin-lite:$protobufVersion")

    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Test-only: derives public keys from fixed private scalars and cross-checks the JCA code.
    testImplementation("org.bouncycastle:bcprov-jdk18on:1.80")
}

val vectorsFile = layout.projectDirectory.file("../test-vectors/handshake-v1.kotlin.json")
val transportVectorsFile = layout.projectDirectory.file("../test-vectors/transport-v1.kotlin.json")

tasks.test {
    useJUnitPlatform()
    systemProperty("simbridge.vectorsOut", vectorsFile.asFile.absolutePath)
    systemProperty("simbridge.transportVectorsOut", transportVectorsFile.asFile.absolutePath)
    outputs.file(vectorsFile)
    outputs.file(transportVectorsFile)
    testLogging {
        events("failed")
        showExceptions = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

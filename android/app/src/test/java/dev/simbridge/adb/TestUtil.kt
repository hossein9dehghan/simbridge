package dev.simbridge.adb

import java.io.File

/** Non-comment lines of a file in src/test/resources. */
internal fun resourceLines(name: String): List<String> =
    Ed25519Test::class.java.classLoader!!.getResourceAsStream(name)!!.bufferedReader().readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }

/** The adb binary of the SDK that builds this project, if it can be run. */
internal fun adbBinary(): File? = System.getProperty("simbridge.adb")?.let(::File)?.takeIf { it.canExecute() }

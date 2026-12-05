package dev.simbridge.adb

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Decodes UTF-8 that arrives in arbitrary chunks; a character may be split between two of them. */
internal class Utf8Stream {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = ByteArray(0)

    fun decode(chunk: ByteArray): String = run(chunk, endOfInput = false)

    /** Call once at the end: an incomplete character becomes U+FFFD. */
    fun finish(): String = run(ByteArray(0), endOfInput = true)

    private fun run(chunk: ByteArray, endOfInput: Boolean): String {
        val input = ByteBuffer.wrap(pending + chunk)
        val out = CharBuffer.allocate(input.remaining() + 4)
        decoder.decode(input, out, endOfInput)
        if (endOfInput) decoder.flush(out)
        pending = ByteArray(input.remaining()).also { input.get(it) }
        return out.flip().toString()
    }
}

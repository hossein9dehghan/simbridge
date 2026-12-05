package dev.simbridge.server

import java.io.File

/**
 * The token shared with the shell server, in the app's private, not backed-up storage. It is
 * useless without this app's UID, which the server checks first.
 */
internal object TokenStore {
    @Synchronized
    fun get(dir: File): ByteArray {
        val file = File(dir, "server_token")
        runCatching { file.readBytes() }.getOrNull()?.takeIf { it.size == Wire.TOKEN_BYTES }?.let { return it }
        dir.mkdirs()
        val token = Handshake.randomBytes(Wire.TOKEN_BYTES)
        val tmp = File(dir, "server_token.tmp")
        tmp.writeBytes(token)
        check(tmp.renameTo(file)) { "cannot store the token" }
        return token
    }
}

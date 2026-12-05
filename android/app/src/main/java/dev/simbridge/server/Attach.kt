package dev.simbridge.server

import java.io.IOException
import java.security.MessageDigest

/**
 * The app's answer when a process asks, over binder, to be its server. The kernel reports the
 * caller's UID; only the shell UID itself is accepted (not root, not another user's 2000).
 */
internal object Attach {
    const val SHELL_UID = 2000

    const val AUTHORITY = "dev.simbridge.server"
    const val METHOD = "attach"

    /** After an update, see [AppWake]. */
    const val WAKE = "wake"
    const val KEY_RESULT = "result"
    const val KEY_SOCKET = "socket"
    const val KEY_TOKEN = "token"
    const val KEY_TOKEN_ID = "token_id"

    const val TOKEN_ID_BYTES = 8

    enum class Result { OK, LATER, STOP }

    class Decision(val result: Result, val sendToken: Boolean)

    /**
     * [tokenId]: which token the caller says it has, or null. A caller without our token only gets
     * it while [enrolling], that is, shortly after the user's app started a server.
     */
    fun decide(
        callingUid: Int,
        wanted: Boolean,
        accepting: Boolean,
        busy: Boolean,
        enrolling: Boolean,
        tokenId: ByteArray?,
        ourTokenId: ByteArray,
    ): Decision {
        if (callingUid != SHELL_UID) throw SecurityException("not the shell UID")
        if (tokenId != null && tokenId.size != TOKEN_ID_BYTES) throw SecurityException("bad token id")
        if (!wanted) return Decision(Result.STOP, false)
        if (!accepting || busy) return Decision(Result.LATER, false)
        if (tokenId != null && MessageDigest.isEqual(tokenId, ourTokenId)) return Decision(Result.OK, false)
        return if (enrolling) Decision(Result.OK, true) else Decision(Result.LATER, false)
    }

    fun tokenId(token: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest("simbridge token id".toByteArray() + token).copyOf(TOKEN_ID_BYTES)
}

/** The server's check of the app: the kernel's word (SO_PEERCRED) on who made the socket. */
internal object AppPeer {
    fun require(peerUid: Int, appUid: Int) {
        // Only normal app UIDs: never system, shell or root, even if something resolved wrongly.
        if (appUid % 100_000 !in 10_000..19_999) throw IOException("the app UID is not an app UID")
        if (peerUid != appUid) throw IOException("peer UID $peerUid is not the app")
    }
}

package dev.simbridge.link.wifi

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.net.Socket

/**
 * `TCP_USER_TIMEOUT`: the kernel ends a connection whose sent data stays unacknowledged for 5 s, so that a call or a
 * message goes out over Bluetooth soon after the iPhone left the Wi-Fi.
 */
object UserTimeout {
    const val MILLIS = 5_000

    /** From Linux' `tcp.h`; [OsConstants] does not have it. */
    private const val TCP_USER_TIMEOUT = 18

    /** On failure the connection stays as it is: then only the 45 s without a record end it. */
    fun set(socket: Socket) {
        try {
            // A duplicate of the descriptor; the option belongs to the socket behind it.
            ParcelFileDescriptor.fromSocket(socket).use {
                Os.setsockoptInt(it.fileDescriptor, OsConstants.IPPROTO_TCP, TCP_USER_TIMEOUT, MILLIS)
            }
        } catch (_: ErrnoException) {
        } catch (_: IOException) {
        }
    }
}

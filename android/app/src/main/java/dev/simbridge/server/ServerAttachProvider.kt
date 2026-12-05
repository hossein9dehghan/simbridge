package dev.simbridge.server

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import dev.simbridge.boot.BootReceiver

/**
 * The only way in for the shell server: it calls [Attach.METHOD] and gets a connected socket.
 *
 * Exported because the caller is another UID, but the manifest requires a permission that normal
 * apps cannot hold, and [Attach.decide] accepts only the shell UID as reported by the kernel.
 * There is no data behind this provider.
 */
class ServerAttachProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        if (uid != Attach.SHELL_UID) throw SecurityException("not the shell UID")
        if (method == Attach.WAKE) {
            BootReceiver.updated(requireNotNull(context).applicationContext)
            return Bundle()
        }
        if (method != Attach.METHOD) throw IllegalArgumentException("unknown method")
        return ServerLink.get(requireNotNull(context)).attach(uid, extras?.getByteArray(Attach.KEY_TOKEN_ID))
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
}

package dev.simbridge.link.files

import dev.simbridge.protocol.v1.FileState.State
import java.io.InputStream

/** Both directions, as the screens and notifications use them. Every method on the files' thread. */
internal class FileCenter(val incoming: IncomingFiles, val outgoing: OutgoingFiles) {
    fun list(): List<FileTransfer> = incoming.list() + outgoing.list()

    fun answer(phone: String, id: String, yes: Boolean) = if (yes) incoming.accept(phone, id) else incoming.refuse(phone, id)

    fun answerAll(yes: Boolean) = incoming.list().filter { it.state == State.ASKING }.forEach { answer(it.phone, it.id, yes) }

    fun cancel(phone: String, id: String) {
        incoming.cancel(phone, id)
        outgoing.cancel(phone, id)
    }

    fun cancelRunning() = list().filter { it.state == State.RUNNING }.forEach { cancel(it.phone, it.id) }

    fun dismiss(phone: String, id: String) {
        incoming.dismiss(phone, id)
        outgoing.dismiss(phone, id)
    }

    fun send(phone: String, name: String, type: String, input: InputStream) = outgoing.add(phone, name, type, input)
}

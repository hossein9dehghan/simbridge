package dev.simbridge.ui.model

import dev.simbridge.R
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.link.files.FileTransfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ExtrasTest {
    private fun file(state: FileState.State, incoming: Boolean = true, size: Long = 200, moved: Long = 0, failure: FileState.Failure = FileState.Failure.FAILURE_UNSPECIFIED) =
        FileTransfer::class.java.declaredConstructors.single { it.parameterCount == 8 }.apply { isAccessible = true }.newInstance("p", "t", incoming, "secret.jpg", size, state, moved, failure) as FileTransfer

    @Test fun whereAFileStands() {
        val all = FileState.State.values().filter { it != FileState.State.UNRECOGNIZED && it != FileState.State.STATE_UNSPECIFIED }.flatMap { listOf(file(it), file(it, incoming = false)) }
        assertEquals(1, FilesUi.asking(all).size)
        assertEquals("waiting for the iPhone, Wi-Fi and running", 5, FilesUi.open(all).size)
        assertEquals(10, FilesUi.over(all).size)
        assertEquals("every file is in one list", all.size, FilesUi.asking(all).size + FilesUi.open(all).size + FilesUi.over(all).size)
    }

    @Test fun progressAndWords() {
        assertEquals(50, FilesUi.percent(file(FileState.State.RUNNING, moved = 100)))
        assertEquals(100, FilesUi.percent(file(FileState.State.RUNNING, moved = 900)))
        assertNull(FilesUi.percent(file(FileState.State.DONE, moved = 200)))
        assertNull(FilesUi.percent(file(FileState.State.RUNNING, size = 0)))
        assertEquals(R.string.files_no_space, FilesUi.word(file(FileState.State.FAILED, failure = FileState.Failure.NO_SPACE)))
        assertEquals(R.string.files_failed, FilesUi.word(file(FileState.State.FAILED)))
        assertEquals(R.string.files_waiting, FilesUi.word(file(FileState.State.ASKING, incoming = false)))
        assertFalse("secret" in file(FileState.State.DONE).toString())
    }

    @Test fun theRestOfAndroidsCount() {
        assertEquals(30L, Privacy(local = 70, all = 100).rest)
        assertEquals("counted a moment apart", 0L, Privacy(local = 120, all = 100).rest)
        assertNull(Privacy(local = 120).rest)
    }
}

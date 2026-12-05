package dev.simbridge.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HandoverTest {
    private val log = ArrayList<String>()

    private inner class Phone : Handover.World, Handover.Child {
        var idle = true
        var idleLater = true
        var now = 0L
        var spawns = true
        var says: MutableList<String?> = mutableListOf(Handover.READY, "server: started pid=7 uid=2000")
        var dies = false
        var pipeBroken = false
        var lockFree = true
        override fun idle() = if ("spawn" in log) idleLater else idle
        override fun spawn(path: String): Handover.Child {
            if (!spawns) throw IOException("no")
            log += "spawn"
            return this
        }

        override fun releaseLock() {
            log += "release"
        }

        override fun takeLock(): Boolean {
            log += "take"
            return lockFree
        }

        override fun nowMs() = now
        override fun log(text: String) = Unit
        override fun tell(line: String) {
            if (pipeBroken) throw IOException("broken pipe")
            log += "tell $line"
        }

        override fun hear(timeoutMs: Long) = says.removeFirstOrNull()
        override fun endsWithin(timeoutMs: Long) = dies
        override fun kill() {
            log += "kill"
        }
    }

    private val phone = Phone()
    private val handover = Handover(phone)

    @Test fun theNewVersionTakesOver() {
        assertEquals(Handover.Result.LEAVE, handover.tryTo("/new", "abcd"))
        assertEquals(listOf("spawn", "tell abcd", "release", "tell go"), log)
    }

    @Test fun notDuringACall() {
        phone.idle = false
        assertEquals(Handover.Result.STAY, handover.tryTo("/new", "-"))
        assertTrue(log.isEmpty())
        phone.idle = true
        assertEquals("and that was no try", Handover.Result.LEAVE, handover.tryTo("/new", "-"))
    }

    @Test fun aCallThatBeginsMeanwhileWins() {
        phone.idleLater = false
        assertEquals(Handover.Result.STAY, handover.tryTo("/new", "-"))
        assertFalse("the lock was never let go", "release" in log)
        assertEquals("kill", log.last())
    }

    @Test fun oneThatIsNotReadyChangesNothing() {
        for (said in listOf(null, "server: not started: bad")) {
            log.clear()
            phone.now += Handover.GAP_MS
            phone.says = mutableListOf(said)
            assertEquals(Handover.Result.STAY, handover.tryTo("/new", "-"))
            assertFalse("release" in log)
            assertEquals("kill", log.last())
        }
        log.clear()
        phone.now += Handover.GAP_MS
        phone.pipeBroken = true
        assertEquals(Handover.Result.STAY, handover.tryTo("/new", "-"))
        assertEquals("kill", log.last())
        phone.now += Handover.GAP_MS
        phone.spawns = false
        assertEquals(Handover.Result.STAY, handover.tryTo("/other", "-"))
    }

    @Test fun oneThatFailsLaterIsTakenBackFrom() {
        for (how in listOf("dies", "does not start", "another got the lock")) {
            log.clear()
            phone.now += Handover.GAP_MS
            phone.dies = how == "dies"
            phone.says = if (how == "dies") mutableListOf(Handover.READY, "server: started") else mutableListOf(Handover.READY, "server: already running")
            assertEquals(how, Handover.Result.STAY, handover.tryTo("/new", "-"))
            assertEquals(how, listOf("kill", "take"), log.takeLast(2))
        }
    }

    @Test fun ifSomebodyElseHasTheLockWeLeave() {
        phone.dies = true
        phone.lockFree = false
        assertEquals(Handover.Result.LEAVE, handover.tryTo("/new", "-"))
    }

    @Test fun threeTriesForAVersionAndAMinuteBetween() {
        phone.says = mutableListOf()
        handover.tryTo("/new", "-")
        handover.tryTo("/new", "-")
        assertEquals("too soon", 1, log.count { it == "spawn" })
        repeat(10) {
            phone.now += Handover.GAP_MS
            handover.tryTo("/new", "-")
        }
        assertEquals(Handover.TRIES, log.count { it == "spawn" })
        phone.now += Handover.GAP_MS
        phone.says = mutableListOf(Handover.READY, "server: started")
        assertEquals("the next version", Handover.Result.LEAVE, handover.tryTo("/newer", "-"))
    }

    // --- Whose code it is

    private val id = AppId(10_234, "/data/app/a/base.apk", setOf("cert"))
    private fun look(watch: AppWatch, now: AppId?) = when (val v = watch.look(now)) {
        AppWatch.Verdict.Same -> "same"
        is AppWatch.Verdict.Updated -> "updated ${v.path}"
        is AppWatch.Verdict.Stop -> "stop"
    }

    @Test fun anUpdateOfTheSameAppIsNoReasonToStop() {
        val w = AppWatch(id)
        assertEquals("same", look(w, id))
        assertEquals("updated /data/app/b/base.apk", look(w, id.copy(path = "/data/app/b/base.apk")))
        assertEquals("stop", look(w, id.copy(path = "/data/app/b/base.apk", uid = 10_235)))
        assertEquals("stop", look(w, id.copy(path = "/data/app/b/base.apk", signers = setOf("other"))))
        assertEquals("stop", look(w, id.copy(signers = setOf("cert", "other"))))
        assertEquals("stop", look(w, id.copy(signers = emptySet())))
        assertEquals("nobody can be compared with nobody", "stop", look(AppWatch(id.copy(signers = emptySet())), id.copy(signers = emptySet(), path = "/b")))
    }

    @Test fun removalStopsItButNotTheMomentOfAnUpdate() {
        val w = AppWatch(id)
        assertEquals("same", look(w, null))
        assertEquals("same", look(w, null))
        assertEquals("updated /b", look(w, id.copy(path = "/b")))
        assertEquals("same", look(w, null))
        assertEquals("same", look(w, null))
        assertEquals("stop", look(w, null))
    }

    @Test fun theNameOfCodeTellsNoPath() {
        val code = ServerCode.of("/data/app/x/base.apk")
        assertEquals(code, ServerCode.of("/data/app/x/base.apk"))
        assertTrue(code != ServerCode.of("/data/app/y/base.apk") && Regex("[0-9a-f]{16}").matches(code))
        Fields.encode(mapOf("code" to code))
    }
}

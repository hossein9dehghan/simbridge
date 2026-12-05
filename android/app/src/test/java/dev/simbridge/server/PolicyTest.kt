package dev.simbridge.server

import dev.simbridge.adb.ShellServerCommand
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class PolicyTest {
    @get:Rule val tmp = TemporaryFolder()

    private val ours = ByteArray(8) { 1 }

    private fun decide(
        uid: Int = 2000, wanted: Boolean = true, accepting: Boolean = true, busy: Boolean = false,
        enrolling: Boolean = false, id: ByteArray? = ours,
    ) = Attach.decide(uid, wanted, accepting, busy, enrolling, id, ours)

    // --- Who may attach to the app ---

    @Test fun onlyTheShellUidMayAttach() {
        for (uid in listOf(0, 1000, 1999, 2001, 10_000, 10_234, 102_000, 1_002_000, -1)) {
            assertThrows("$uid", SecurityException::class.java) { decide(uid = uid, enrolling = true) }
        }
        assertEquals(Attach.Result.OK, decide().result)
    }

    @Test fun theTokenIsOnlyGivenWhileEnrolling() {
        assertFalse(decide().sendToken)
        assertFalse("already has it", decide(enrolling = true).sendToken)
        for (id in listOf(null, ByteArray(8))) {
            decide(id = id).let { assertEquals(Attach.Result.LATER, it.result); assertFalse(it.sendToken) }
            decide(id = id, enrolling = true).let { assertEquals(Attach.Result.OK, it.result); assertTrue(it.sendToken) }
            for (d in listOf(
                decide(id = id, enrolling = true, wanted = false),
                decide(id = id, enrolling = true, busy = true),
                decide(id = id, enrolling = true, accepting = false),
            )) assertFalse(d.sendToken)
        }
        assertThrows(SecurityException::class.java) { decide(id = ByteArray(7), enrolling = true) }
    }

    @Test fun unwantedServersAreToldToStopBusyOnesToWait() {
        assertEquals(Attach.Result.STOP, decide(wanted = false, id = null).result)
        assertEquals(Attach.Result.LATER, decide(busy = true).result)
        assertEquals(Attach.Result.LATER, decide(accepting = false).result)
    }

    @Test fun tokenIdDoesNotRevealTheToken() {
        val token = Handshake.randomBytes(32)
        assertEquals(8, Attach.tokenId(token).size)
        assertArrayEquals(Attach.tokenId(token), Attach.tokenId(token.copyOf()))
        assertNotEquals(Attach.tokenId(token).toList(), token.take(8))
    }

    @Test fun tokenStoreKeepsOneToken() {
        val dir = File(tmp.root, "server")
        val t = TokenStore.get(dir)
        assertEquals(32, t.size)
        assertArrayEquals(t, TokenStore.get(dir))
        File(dir, "server_token").writeBytes(ByteArray(5)) // damaged
        assertEquals(32, TokenStore.get(dir).size)
    }

    // --- Who the server accepts as the app ---

    @Test fun serverAcceptsOnlyTheAppUid() {
        AppPeer.require(10_234, 10_234)
        for (peer in listOf(2000, 0, 1000, 10_235, 110_234, 99_234, -1)) {
            assertThrows("$peer", IOException::class.java) { AppPeer.require(peer, 10_234) }
        }
        // Even if resolving our package ever returned such a UID
        for (uid in listOf(2000, 0, 1000, 9_999, 20_000, 99_000)) {
            assertThrows("$uid", IOException::class.java) { AppPeer.require(uid, uid) }
        }
    }

    // --- Command line ---

    @Test fun theServerCommandOfAReplacementThatWaitsForTheEndOfACall() {
        assertTrue(ShellServerCommand.server("/a", replace = true, whenIdle = true).contains("ShellMain server --replace --when-idle </dev/null"))
        assertFalse("--when-idle" in ShellServerCommand.server("/a", replace = true))
    }

    /** A fake app_process in a real sh: it prints, closes its output and lives on, as the server does. */
    @Test fun serverCommandWaitsForOneLineAndLeavesTheServerRunning() {
        val bin = tmp.newFolder("bin")
        fun tool(name: String, body: String) = File(bin, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        tool("setsid", "exec \"$@\"")
        tool(
            "app_process",
            "sleep 1; echo \"server: started cp=\$CLASSPATH args=$*\"; exec >/dev/null 2>&1; " +
                "kill -HUP \$\$; sleep 1; echo alive > '${tmp.root}/alive'",
        )
        val apk = "/data/app/it's \$HOME/base.apk"
        val started = System.nanoTime()
        val p = ProcessBuilder("/bin/sh", "-c", ShellServerCommand.server(apk, replace = true)).apply {
            environment()["PATH"] = bin.path + ":/usr/bin:/bin"
        }.start()
        val out = p.inputStream.readBytes().decodeToString().trim()
        assertTrue(p.waitFor(10, TimeUnit.SECONDS))
        assertEquals(
            "server: started cp=$apk args=/ --nice-name=simbridge-server dev.simbridge.shell.ShellMain server --replace",
            out,
        )
        assertTrue("waited for the line", System.nanoTime() - started > 900_000_000)
        assertFalse("did not wait for the server", File(tmp.root, "alive").exists())
        Thread.sleep(2_000)
        assertTrue("a hang-up does not end it", File(tmp.root, "alive").exists())
    }

    @Test fun serverCommandIsExactlyThis() {
        assertEquals(
            "umask 077; trap '' HUP; echo \"$(CLASSPATH='/a' setsid app_process / --nice-name=simbridge-server " +
                "dev.simbridge.shell.ShellMain server </dev/null 2>&1 &)\"",
            ShellServerCommand.server("/a", replace = false),
        )
    }

    // --- Backoff ---

    @Test fun backoffGrowsIsCappedAndResets() {
        val b = Backoff(2_000, 300_000, Random(1))
        val delays = List(40) { b.next() }
        delays.forEachIndexed { i, d ->
            val base = minOf(300_000.0, 2_000.0 * Math.pow(2.0, i.toDouble()))
            assertTrue("$i: $d", d >= base * 0.8 - 1 && d <= base * 1.2 + 1)
        }
        b.reset()
        assertTrue(b.next() <= 2_400)
    }
}

package dev.simbridge.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class PureLogicTest {
    // --- Pairing code ---

    @Test fun acceptsExactlySixDigits() {
        assertEquals("012345", PairingCode.parse("012345"))
        assertEquals("123456", PairingCode.parse(" 123456\n"))
        assertEquals("123456", PairingCode.parse("۱۲۳۴۵۶"))
        assertEquals("123456", PairingCode.parse("١٢٣٤٥٦"))
    }

    @Test fun rejectsEverythingElse() {
        for (bad in listOf(null, "", "12345", "1234567", "12 3456", "12345a", "-12345", "+12345", "123.45", "１２３４５６", "१२३४५६", "\u0000123456")) {
            assertNull("$bad", PairingCode.parse(bad))
        }
        assertFalse(PairingCode.isValid("۱۲۳۴۵۶"))
    }

    // --- Shell command ---

    /** Independent: /bin/sh decides what the quoting means. */
    @Test fun quotingSurvivesSh() {
        for (path in listOf("/data/app/~~x==/dev.simbridge-1==/base.apk", "/a b/\$HOME/`id`/\"q\"", "/it's; echo hacked", "'")) {
            val p = ProcessBuilder("/bin/sh", "-c", "printf %s ${ShellServerCommand.quote(path)}").start()
            val out = p.inputStream.readBytes().decodeToString()
            assertTrue(p.waitFor(10, TimeUnit.SECONDS))
            assertEquals(path, out)
        }
    }

    @Test fun infoCommand() {
        assertEquals(
            "CLASSPATH='/data/app/base.apk' app_process / dev.simbridge.shell.ShellMain info --no-ask 2>&1",
            ShellServerCommand.info("/data/app/base.apk"),
        )
    }

    @Test fun recognisesTheShellUid() {
        assertTrue(ShellServerCommand.ranAsShell("x\ndevice: {\"model\":\"SM-S921B\",\"uid\":2000}\nWARNING: …"))
        assertTrue(ShellServerCommand.ranAsShell("device: {\"uid\":2000,\"sdk\":35}"))
        assertFalse(ShellServerCommand.ranAsShell("device: {\"uid\":20001}"))
        assertFalse(ShellServerCommand.ranAsShell("device: {\"uid\":10234}"))
        assertFalse(ShellServerCommand.ranAsShell("echo \"uid\":2000"))
        assertFalse(ShellServerCommand.ranAsShell(""))
    }

    // --- Which mDNS services are ours ---

    @Test fun keepsOnlyOwnAddresses() {
        fun ip(s: String) = InetAddress.getByName(s)
        val own = listOf(ip("127.0.0.1"), ip("192.168.1.20"), ip("fe80::1"))
        assertEquals(ip("192.168.1.20"), OwnAddress.firstOwn(listOf(ip("192.168.1.21"), ip("192.168.1.20")), own))
        assertNull(OwnAddress.firstOwn(listOf(ip("192.168.1.21"), ip("fe80::2")), own))
        assertNull(OwnAddress.firstOwn(emptyList(), own))
        assertNull(OwnAddress.firstOwn(listOf(ip("0.0.0.0")), own + ip("0.0.0.0")))
        val scoped = java.net.Inet6Address.getByAddress(null, ip("fe80::1").address, 7)
        assertEquals(scoped, OwnAddress.firstOwn(listOf(scoped), own))
        assertTrue(OwnAddress.all().any { it.isLoopbackAddress })
    }

    // --- UTF-8 in chunks ---

    @Test fun utf8SplitAtEveryByte() {
        val text = "a—é سلام 😀 end"
        val bytes = text.toByteArray()
        for (cut in 0..bytes.size) {
            val s = Utf8Stream()
            assertEquals(text, s.decode(bytes.copyOf(cut)) + s.decode(bytes.copyOfRange(cut, bytes.size)) + s.finish())
        }
        val single = Utf8Stream()
        assertEquals(text, bytes.joinToString("") { single.decode(byteArrayOf(it)) } + single.finish())
    }

    @Test fun utf8InvalidInputDoesNotThrow() {
        val s = Utf8Stream()
        assertEquals("a�b", s.decode(byteArrayOf('a'.code.toByte(), 0xff.toByte(), 'b'.code.toByte())))
        assertEquals("", s.decode(byteArrayOf(0xf0.toByte(), 0x9f.toByte())))
        assertEquals("�", s.finish())
    }
}

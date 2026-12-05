package dev.simbridge.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Rules of this module that are easy to break by accident. */
class PrivacyTest {
    private val main = File("src/main").also { check(it.isDirectory) { "run from the module directory" } }
    private val android = "http://schemas.android.com/apk/res/android"

    private fun parse(path: String) =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(File(main, path)).documentElement

    private fun Element.all(tag: String) = getElementsByTagName(tag).let { n -> (0 until n.length).map { n.item(it) as Element } }

    @Test
    fun `only the guarded components are exported`() {
        val components = listOf("activity", "service", "receiver", "provider").flatMap { parse("AndroidManifest.xml").all(it) }
        assertEquals(11, components.size)
        val exported = components.filter { it.getAttributeNS(android, "exported") != "false" }
        assertEquals(
            mapOf(
                ".call.CallService" to "android.permission.BIND_INCALL_SERVICE", ".sms.SmsReceiver" to "android.permission.BROADCAST_SMS",
                ".block.ScreeningService" to "android.permission.BIND_SCREENING_SERVICE",
                ".mirror.MirrorService" to "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
            ),
            exported.associate { it.getAttributeNS(android, "name") to it.getAttributeNS(android, "permission") },
        )
    }

    @Test
    fun `nothing is logged`() {
        val sources = File(main, "java").walk().filter { it.extension == "kt" }.toList()
        assertTrue(sources.size > 15)
        for (f in sources) {
            assertFalse(f.name, Regex("""\bLog\.|android\.util\.Log|println|printStackTrace|System\.(out|err)""").containsMatchIn(f.readText()))
        }
    }

    @Test
    fun `notification texts have no placeholders and both languages the same keys`() {
        val strings = listOf("res/values/strings.xml", "res/values-fa/strings.xml").map { file ->
            parse(file).all("string").associate { it.getAttribute("name") to it.textContent }
        }
        assertEquals(strings[0].keys, strings[1].keys)
        for (s in strings.flatMap { it.values }) assertTrue(s.isNotBlank() && '%' !in s)
        for (file in listOf("LinkService.kt", "ring/AndroidRinger.kt", "silence/AndroidSilenceNotice.kt")) {
            val source = File(main, "java/dev/simbridge/link/$file").readText()
            assertTrue(file, "setContentText(" in source)
            assertFalse("the notification is built from fixed resources only", Regex("setContent(Text|Title)\\((?!(context\\.)?getString\\(R\\.)").containsMatchIn(source))
        }
    }
}

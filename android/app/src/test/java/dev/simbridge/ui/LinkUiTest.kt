package dev.simbridge.ui

import dev.simbridge.R
import dev.simbridge.boot.BootStart
import dev.simbridge.checkup.Versions
import dev.simbridge.link.LinkState
import dev.simbridge.protocol.link.PairingSecrets.Ended
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.server.CallAudio
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.WifiCode
import dev.simbridge.ui.screens.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The decisions behind the screens. */
class LinkUiTest {
    @Test
    fun `a permission is asked for until the system stops asking`() {
        fun state(granted: Boolean = false, answered: Boolean = false, rationale: Boolean = false, askable: Boolean = true) =
            PermissionStep.state(granted, answered, rationale, askable)
        assertEquals("never asked", PermissionStep.State.ASK, state())
        assertEquals("refused once", PermissionStep.State.ASK, state(answered = true, rationale = true))
        assertEquals("refused for good", PermissionStep.State.SETTINGS, state(answered = true))
        assertEquals("refused before we kept count", PermissionStep.State.ASK, state(rationale = true))
        assertEquals("no such question", PermissionStep.State.SETTINGS, state(askable = false))
        for (answered in listOf(true, false)) for (rationale in listOf(true, false)) for (askable in listOf(true, false)) {
            assertEquals(PermissionStep.State.GRANTED, state(true, answered, rationale, askable))
        }
    }

    @Test
    fun `request codes lead back to their step`() {
        PermissionStep.entries.forEach { assertEquals(it, PermissionStep.ofRequest(it.requestCode)) }
        assertNull(PermissionStep.ofRequest(0))
        assertNull(PermissionStep.ofRequest(PermissionStep.FIRST_REQUEST - 1))
        assertNull(PermissionStep.ofRequest(PermissionStep.FIRST_REQUEST + PermissionStep.entries.size))
    }

    @Test
    fun `the steps ask for exactly the runtime permissions of the link`() {
        val declared = manifest("../link/src/main/AndroidManifest.xml").all("uses-permission").map { it.android("name") }
        val normal = setOf(
            "WAKE_LOCK", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "INTERNET", "ACCESS_NETWORK_STATE", "CHANGE_WIFI_MULTICAST_STATE",
            "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_CONNECTED_DEVICE", "MANAGE_ONGOING_CALLS", "SCHEDULE_EXACT_ALARM", "BLUETOOTH", "BLUETOOTH_ADMIN",
        )
        assertEquals(declared.filter { it.substringAfterLast('.') !in normal }.sorted(), PermissionStep.entries.flatMap { it.permissions }.sorted())
        assertEquals(listOf("BLUETOOTH", "SMS", "PHONE", "ANSWER_CALLS", "PLACE_CALLS", "CALL_LOG", "CONTACTS", "SAVE_CONTACTS", "NOTIFICATIONS"), PermissionStep.entries.map { it.name })
    }

    @Test
    fun `the code is shown only while it is valid`() {
        val t = 1_000_000L
        assertEquals(PairingProgress.Preparing, PairingProgress.of(null, t, Ended.CLOSED))
        assertEquals(PairingProgress.Showing(300), PairingProgress.of(t, t, null))
        assertEquals(PairingProgress.Showing(300), PairingProgress.of(t, t + 1, null))
        assertEquals(PairingProgress.Showing(299), PairingProgress.of(t, t + 1_000, null))
        assertEquals(PairingProgress.Showing(1), PairingProgress.of(t, t + 299_999, null))
        assertEquals(PairingProgress.Expired, PairingProgress.of(t, t + 300_000, null))
        assertEquals(PairingProgress.Paired, PairingProgress.of(t, t + 400_000, Ended.USED))
        assertEquals(PairingProgress.Expired, PairingProgress.of(t, t, Ended.EXPIRED))
        assertEquals(PairingProgress.TooManyFailures, PairingProgress.of(t, t, Ended.TOO_MANY_FAILURES))
        assertEquals(PairingProgress.Cancelled, PairingProgress.of(t, t, Ended.CLOSED))
        assertEquals(PairingProgress.Cancelled, PairingProgress.of(t, t, Ended.NEVER_OPENED))
    }

    @Test
    fun `a new code is offered whenever pairing ended without success`() {
        for (p in listOf(PairingProgress.Expired, PairingProgress.TooManyFailures, PairingProgress.Cancelled, PairingProgress.Failed)) {
            assertTrue(p.toString(), p.isOver && p.canTryAgain)
        }
        assertTrue(PairingProgress.Paired.isOver)
        assertFalse(PairingProgress.Paired.canTryAgain)
        for (p in listOf(PairingProgress.Preparing, PairingProgress.Showing(5))) assertFalse(p.isOver || p.canTryAgain)
    }

    @Test
    fun `call audio is ready only with a connected server`() {
        assertEquals(listOf(Supervisor.State.CONNECTED), Supervisor.State.entries.filter { CallAudio.unavailableReason(it) == null })
        assertEquals("helper_off", CallAudio.unavailableReason(Supervisor.State.OFF))
        assertEquals("helper_off", CallAudio.unavailableReason(Supervisor.State.STOPPING))
    }

    @Test
    fun `texts for the state`() {
        for (phase in LinkState.Phase.entries) assertEquals(R.string.link_off, LinkTexts.link(false, phase))
        assertEquals(R.string.link_starting, LinkTexts.link(true, LinkState.Phase.OFF))
        assertEquals(R.string.link_on, LinkTexts.link(true, LinkState.Phase.ON))
        assertEquals(R.string.link_failed, LinkTexts.link(true, LinkState.Phase.FAILED))
        assertEquals(LinkState.Bluetooth.entries.size, LinkState.Bluetooth.entries.map(LinkTexts::bluetooth).toSet().size)
        assertEquals(R.string.bluetooth_ready, LinkTexts.bluetooth(LinkState.Bluetooth.READY))
        assertEquals(R.string.wifi_ready, LinkTexts.wifi(true))
        for (s in Supervisor.State.entries) assertEquals(R.string.call_control_on, LinkTexts.callControl(true, s))
        assertEquals(listOf(Supervisor.State.CONNECTED), Supervisor.State.entries.filter { LinkTexts.callControl(false, it) == R.string.call_control_off })
        for (s in Supervisor.State.entries) assertEquals(R.string.call_control_not_there, LinkTexts.callControl(false, s, Versions(30)))
        assertEquals(R.string.call_control_off, LinkTexts.callControl(false, Supervisor.State.CONNECTED, Versions(31)))
        assertEquals(R.string.wifi_off, LinkTexts.wifi(false))
        assertEquals(R.string.not_connected, LinkTexts.connection(emptySet()))
        assertEquals(R.string.connected_wifi, LinkTexts.connection(setOf(TransportKind.TCP)))
        assertEquals(R.string.connected_bluetooth, LinkTexts.connection(setOf(TransportKind.GATT)))
        assertEquals(R.string.connected_both, LinkTexts.connection(setOf(TransportKind.GATT, TransportKind.TCP)))
    }

    // --- Rules that are easy to break by accident ---

    private val android = "http://schemas.android.com/apk/res/android"

    private fun manifest(path: String = "src/main/AndroidManifest.xml"): Element =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(File(path)).documentElement

    private fun Element.all(tag: String) = getElementsByTagName(tag).let { n -> (0 until n.length).map { n.item(it) as Element } }

    private fun Element.android(name: String): String = getAttributeNS(android, name)

    @Test
    fun `only the launcher, the share target and the guarded provider are exported`() {
        val exported = listOf("activity", "service", "receiver", "provider").flatMap { manifest().all(it) }
            .filter { it.android("exported") != "false" }.map { it.android("name") }
        assertEquals(listOf(".ui.LinkActivity", ".ui.remote.RemoteShareActivity", ".ui.SendActivity", ".server.ServerAttachProvider"), exported)
        // The second phone's share target is off as it comes; only its role turns it on.
        assertEquals("false", manifest().all("activity").single { it.android("name") == ".ui.remote.RemoteShareActivity" }.android("enabled"))
    }

    @Test
    fun `the boot receiver hears Android only`() {
        val receiver = manifest().all("receiver").single { it.android("name") == ".boot.BootReceiver" }
        assertEquals("false", receiver.android("exported"))
        assertEquals("nothing of ours can be read before the first unlock", "", receiver.android("directBootAware"))
        val actions = receiver.all("action").map { it.android("name") }
        assertEquals(listOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED"), actions)
        for (a in actions) assertTrue(a, BootStart.eventOf(a) != null)
        for (a in listOf(null, "", "android.intent.action.LOCKED_BOOT_COMPLETED", "dev.simbridge.server.START")) assertNull(BootStart.eventOf(a))
        val source = File("src/main/java/dev/simbridge/boot/BootReceiver.kt").readText()
        assertFalse("Extra" in source)
        assertEquals("only the action is read", listOf("intent.action"), Regex("""intent\.\w+""").findAll(source).map { it.value }.toList())
    }

    @Test
    fun `one place writes one system setting, and never plain adb over TCP`() {
        val sources = File("src/main/java/dev/simbridge").walk().filter { it.extension == "kt" }.associate { it.name to it.readText() }
        val writes = sources.flatMap { (name, text) -> Regex("""Settings\.(Global|Secure|System)\.put\w+\([^)]*""").findAll(text).map { name to it.value } }
        assertEquals(listOf("PhoneWorld.kt" to "Settings.Global.putInt(context.contentResolver, WIRELESS, if (on"), writes)
        assertTrue("const val WIRELESS = \"adb_wifi_enabled\"" in sources.getValue("PhoneWorld.kt"))
        for ((name, text) in sources) for (word in listOf("adb.tcp.port", "tcpip:", "persist.adb")) assertFalse("$name: $word", word in text)
        // Asked for after the confirmation only, and looked at before each write.
        assertTrue("if (!permitted || (on && !consent)) return false" in sources.getValue("PhoneWorld.kt"))
        assertEquals(setOf("ServerLink.kt"), sources.filterValues { "consent = true" in it }.keys)
    }

    @Test
    fun `every service has its foreground type`() {
        val services = manifest().all("service") + manifest("../link/src/main/AndroidManifest.xml").all("service")
        assertEquals(6, services.size)
        // Android binds these; they never run in the foreground by themselves.
        for (s in services.filter { it.android("name") !in setOf(".call.CallService", ".block.ScreeningService", ".mirror.MirrorService") }) assertEquals(s.android("name"), "connectedDevice", s.android("foregroundServiceType"))
    }

    @Test
    fun `the pairing screen is secure before it shows anything and passes nothing on`() {
        val source = File("src/main/java/dev/simbridge/ui/PairActivity.kt").readText()
        val secure = source.indexOf("window.addFlags(FLAG_SECURE")
        assertTrue(secure in 0 until source.indexOf("setContentView("))
        for (word in listOf("Log.", "println", "putExtra", "outState", "SharedPreferences", "clearFlags", "Clipboard", "File(")) {
            assertFalse(word, word in source)
        }
        // The only log of the screens is an error's class.
        val logs = File("src/main/java/dev/simbridge/ui").walk().filter { it.extension == "kt" }.flatMap { it.readLines() }.filter { "Log." in it }.toList()
        assertEquals(listOf("""Log.e("SimBridge.ui", "${'$'}step failed: ${'$'}{e.javaClass.simpleName}")"""), logs.map { it.trim() })
    }

    @Test
    fun `the sharing screen is secure while it is open and keeps nothing it shows`() {
        val source = File("src/main/java/dev/simbridge/ui/screens/SharingScreen.kt").readText()
        assertTrue(source.indexOf("    Secret()") in 0 until source.indexOf("    Page("))
        assertTrue("window.addFlags(FLAG_SECURE)" in source && "onDispose { window.clearFlags(FLAG_SECURE) }" in source)
        for (word in listOf("rememberSaveable", "Log.", "println", "Clipboard", "SelectionContainer", "putExtra")) assertFalse(word, word in source)
        assertTrue("if (shown) network.password else HIDDEN" in source)
        assertEquals(1, Regex("network\\.password[^.]").findAll(source).count()) // and whether there is one
        // Neither side of the app logs or stores it.
        for (path in listOf("server/SharingControl.kt", "server/AndroidSharing.kt", "server/ShareWire.kt", "server/ShareEngine.kt", "shell/ShellSharing.kt")) {
            val text = File("src/main/java/dev/simbridge/$path").readText()
            for (word in listOf("Log.", "AdbLog", "println", "File(", "putString")) assertFalse("$path: $word", word in text)
        }
        assertFalse("data class", listOf("ShareNetwork", "ShareReport", "Network").any { name ->
            File("src/main/java/dev/simbridge").walk().filter { it.extension == "kt" }.any { "data class $name(" in it.readText() }
        })
        val tool = File("src/debug/java/dev/simbridge/shell/ShareTool.kt").readText()
        for (word in listOf(".ssid}", ".passphrase}", "\$ssid")) assertFalse(word, word in tool)
    }

    @Test
    fun `the hotspot's settings are never written and the carrier is never avoided`() {
        for (f in File("src/main/java/dev/simbridge").walk().filter { it.extension == "kt" }) {
            for (word in listOf("setSoftApConfiguration", "setWifiApConfiguration", "setExemptFromEntitlementCheck", "start-softap", "startTetheredHotspot")) assertFalse("${f.name}: $word", word in f.readText())
        }
    }

    @Test
    fun `the code that joins the network`() {
        fun code(name: String, password: String, security: SharingState.Security) = WifiCode.text(Facts.Network(name, password, security))
        assertEquals("WIFI:T:WPA;S:Home;P:secret12;;", code("Home", "secret12", SharingState.Security.WPA2))
        assertEquals("WIFI:T:WPA;S:خانه;P:secret12;;", code("خانه", "secret12", SharingState.Security.WPA2_WPA3))
        assertEquals("WIFI:T:SAE;S:a\\;b\\:c;P:\\\\\\\"\\,x;;", code("a;b:c", "\\\",x", SharingState.Security.WPA3))
        assertEquals("WIFI:T:nopass;S:Open;;", code("Open", "", SharingState.Security.OPEN))
        assertNull(code("Home", "", SharingState.Security.WPA2))
        assertNull(code("", "secret12", SharingState.Security.WPA2))
        assertNull(code("Home", "secret12", SharingState.Security.SECURITY_UNSPECIFIED))
        assertEquals("network", Facts.Network("Home", "secret12", SharingState.Security.WPA2).toString())
        assertTrue(QrCode.encode(code("x".repeat(32), ";".repeat(63), SharingState.Security.WPA2)!!.toByteArray()).size > 0)
    }

    @Test
    fun `permissions are requested in one place, by a button`() {
        val sources = File("src/main/java/dev/simbridge").walk().filter { it.extension == "kt" }.associate { it.name to it.readText() }
        fun uses(what: String) = sources.filterValues { Regex(what).containsMatchIn(it) }.keys
        // One call to Android, in a function that only the controller uses, and that one only for a screen's button.
        assertEquals(setOf("LinkActivity.kt"), uses("""[^n]requestPermissions\("""))
        assertEquals(1, Regex("""requestPermissions\(""").findAll(sources.getValue("LinkActivity.kt")).count())
        assertEquals(setOf("LinkActivity.kt", "AppController.kt"), uses("""askAndroid\("""))
        val calls = sources.flatMap { (_, text) -> text.lines().filter { Regex("""actions(\.|::)ask\b""").containsMatchIn(it) }.map { it.trim() } }
        assertEquals(
            listOf(
                "DeviceCard(facts.device) { actions.ask(PermissionStep.PHONE) }",
                "LinkState.Bluetooth.NO_PERMISSION -> ({ actions.ask(PermissionStep.BLUETOOTH) })",
                "Task.ALLOW_NEARBY -> actions.ask(PermissionStep.BLUETOOTH)",
                ") { if (permission.state == PermissionStep.State.SETTINGS) actions.openPermissionSettings(step) else actions.ask(step) }",
            ).sorted(),
            calls.sorted(),
        )
    }

    @Test
    fun `battery is asked for in one place, below the reason, and the history is shared by a button only`() {
        val sources = File("src/main/java/dev/simbridge").walk().filter { it.extension == "kt" }.associate { it.name to it.readText() }
        fun places(what: String) = sources.flatMap { (name, text) -> List(text.split(what).size - 1) { name } }
        assertEquals(listOf("AppController.kt"), places("askBatteryExemption("))
        // The second phone asks on its own page, below its reason.
        assertEquals(listOf("RemoteController.kt"), places("REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"))
        assertEquals(listOf("RemoteSettings.kt", "SleepScreen.kt"), places("actions::exempt)").sorted())
        assertEquals(listOf("RemoteSettings.kt", "SleepScreen.kt"), places("actions::exempt").filter { it != "HomeScreen.kt" }.sorted())
        val second = sources.getValue("RemoteSettings.kt").substringAfter("SleepPage() =")
        assertTrue(second.indexOf("R.string.r_sleep_why") in 0 until second.indexOf("actions::exempt"))
        val screen = sources.getValue("SleepScreen.kt")
        assertTrue(screen.indexOf("R.string.sleep_why") in 0 until screen.indexOf("actions::exempt"))
        assertEquals(listOf("HistoryScreen.kt"), places("actions::shareHistory"))
        assertEquals(emptyList<String>(), places("actions.shareHistory"))
        assertEquals("the other one only takes what is shared", listOf("AppController.kt", "AppController.kt", "RemoteShareActivity.kt", "RemoteShareActivity.kt", "SendActivity.kt", "SendActivity.kt"), places("ACTION_SEND").sorted())
        assertEquals("a problem report too", listOf("ReportScreen.kt"), places("actions.shareReport("))
        assertTrue("allowed for the iPhone only after a question", "if (it) asking = true else actions.allowReport(false)" in sources.getValue("ReportScreen.kt"))
        assertEquals(listOf("AppController.kt"), places("historyText("))
    }

    @Test
    fun `the pairing renews itself only after a question, and the helper uses two methods for it`() {
        val screen = File("src/main/java/dev/simbridge/ui/screens/SoundScreen.kt").readText()
        assertEquals(1, screen.split("actions.renewKey(true)").size - 1)
        assertTrue(screen.indexOf("R.string.renew_question_text") in 0 until screen.indexOf("actions.renewKey(true)"))
        val sources = File("src/main/java/dev/simbridge").walk().filter { it.extension == "kt" }.associate { it.name to it.readText() }
        assertEquals(setOf("SoundScreen.kt"), sources.filterValues { "renewKey(true)" in it }.keys)
        // Off with the helper, with the last iPhone and with a refused key.
        assertTrue("server.renewKey(false) // with the helper" in sources.getValue("AppController.kt"))
        assertTrue("server.renewKey(false) // the last iPhone" in sources.getValue("AppController.kt"))
        assertTrue("renewWorld.on = false" in sources.getValue("ServerLink.kt"))
        val shell = sources.getValue("ShellRenew.kt")
        assertEquals(setOf("enablePairingByQrCode", "disablePairing"), Regex("method\\(\"(\\w+)\"").findAll(shell).map { it.groupValues[1] }.toSet())
        for ((name, text) in sources) for (word in listOf("allowDebugging", "unpairDevice", "clearDebuggingKeys", "allowWirelessDebugging", "adb_allowed_connection_time\", 0", "enablePairingByPairingCode")) assertFalse("$name: $word", "\"$word" in text)
        assertFalse("nothing of it is logged but one line", "Log." in shell || "Log." in sources.getValue("RenewEngine.kt") || "Log." in sources.getValue("KeyRenewal.kt"))
        assertEquals(1, sources.getValue("RenewWorld.kt").split("AdbLog.i(").size - 1)
    }

    @Test
    fun `notifications are switched on only after a question, and so are codes`() {
        val screen = File("src/main/java/dev/simbridge/ui/screens/MirrorScreen.kt").readText()
        assertEquals(1, screen.split("actions.mirror(true)").size - 1)
        assertTrue(screen.indexOf("R.string.mirror_question_text") in 0 until screen.indexOf("actions.mirror(true)"))
        assertTrue(screen.indexOf("R.string.mirror_codes_question_text") in 0 until screen.indexOf("actions.mirrorCodes(id, true)"))
        val others = File("src/main/java/dev/simbridge").walk().filter { it.extension == "kt" && it.name != "MirrorScreen.kt" }.joinToString { it.readText() }
        assertFalse("actions.mirror(" in others || "setMirror(activity, true" in others)
    }

    @Test
    fun `what is shared is copied only after a tap, and only content that others may give`() {
        val source = File("src/main/java/dev/simbridge/ui/SendActivity.kt").readText()
        assertEquals("one place, in send()", 1, source.split("SimBridgeLink.sendFile(").size - 1)
        assertTrue(source.indexOf("private fun send(") in 0 until source.indexOf("SimBridgeLink.sendFile("))
        assertFalse("send(" in source.substringAfter("private fun readPhones()").substringBefore("private fun send("))
        assertTrue("it.scheme == \"content\"" in source)
        for (authority in listOf("sms", "mms", "call_log", "com.android.contacts")) assertTrue(authority, "\"$authority\"" in source)
    }

    @Test
    fun `pages from outside only lead to a page`() {
        val source = File("src/main/java/dev/simbridge/ui/LinkActivity.kt").readText()
        assertTrue("takeIf { it == Route.FILES || it == Route.RENEW }" in source)
        assertTrue("const val EXTRA_PAGE = \"dev.simbridge.page\"" in source)
        assertTrue("const val EXTRA_PAGE = \"dev.simbridge.page\"" in File("../link/src/main/java/dev/simbridge/link/files/AndroidFiles.kt").readText())
        assertEquals("files", Route.FILES)
    }

    @Test
    fun `nothing that could be private is drawn or kept by the screens`() {
        val sources = File("src/main/java/dev/simbridge/ui").walk().filter { it.extension == "kt" }.map { it.path to it.readText() }.map { (path, text) -> File(path).name to text to path }.toList()
        for ((pair, path) in sources) {
            val (name, text) = pair
            // The second phone's notifications show its messages; what they may show is its own setting.
            val words = listOf("getPhoneNumber", "info.number", "ContactsContract", "Telephony.Sms", "CallLog", "putParcelable") + if ("/remote/notify/" in path) emptyList() else listOf("Notification.Builder")
            for (word in words) {
                assertFalse("$name: $word", word in text)
            }
        }
        // The pairing screen saves nothing, and its picture is read only while drawing.
        val pair = sources.map { it.first }.filter { it.first == "PairActivity.kt" || it.first == "PairScreen.kt" }
        assertEquals(2, pair.size)
        for ((name, text) in pair) assertFalse(name, "rememberSaveable" in text || "remember {" in text)
        assertTrue("""drawCode = { bitmap?.let { drawImage(it.asImageBitmap()) } }""" in pair.first { it.first == "PairActivity.kt" }.second)
    }

    @Test
    fun `what cannot be taken back is asked for twice`() {
        val screens = File("src/main/java/dev/simbridge/ui/screens").listFiles()!!.joinToString("\n") { it.readText() }
        for (action in listOf("actions::grantSecureSettings", "actions::grantCallControl", "actions.unpair(phone.id)", "actions::turnOff")) {
            val lines = screens.lines().filter { action in it }
            assertEquals(action, 1, lines.size)
            assertTrue(action, "onConfirm = " in lines.single())
        }
    }

    @Test
    fun `the licence texts keep every word`() {
        // The same three files that the build packs (build.gradle.kts).
        val texts = listOf("../NOTICE", "../LICENSE-Apache-2.0.txt", "src/main/OFL-1.1.txt").map { File(it).readText() }
        fun words(text: String) = text.split(Regex("\\s+")).filterNot { it.isEmpty() || Regex("[=-]{8,}").matches(it) }
        for (text in texts) assertEquals(words(text), words(flow(text)))
        for (name in listOf("BoringSSL", "Android Open Source Project, packages/modules/adb", "libopus 1.6.1", "protobuf", "Jetpack Compose", "Vazirmatn")) assertTrue(name, name in texts[0])
    }

    @Test
    fun `both languages have the same texts with the same placeholders`() {
        val (en, fa) = listOf("values", "values-fa").map { dir ->
            manifest("src/main/res/$dir/strings.xml").all("string").associate { it.getAttribute("name") to it.textContent }
        }
        assertEquals(en.keys, fa.keys)
        val placeholder = Regex("""%\d\$[sd]""")
        for ((name, text) in en) {
            assertTrue(name, text.isNotBlank() && fa.getValue(name).isNotBlank())
            assertEquals(name, placeholder.findAll(text).map { it.value }.sorted().toList(), placeholder.findAll(fa.getValue(name)).map { it.value }.sorted().toList())
        }
    }
}

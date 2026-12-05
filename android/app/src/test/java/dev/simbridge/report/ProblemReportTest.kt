package dev.simbridge.report

import dev.simbridge.link.LinkState
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.history.SessionEnd
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.server.Block
import dev.simbridge.server.SilenceReport
import dev.simbridge.server.SilenceReport.Known
import dev.simbridge.server.SilenceReport.TestOutcome
import dev.simbridge.server.SilenceReport.TestResult
import dev.simbridge.server.SilenceReport.TestState
import dev.simbridge.server.SilenceReport.TestStep
import dev.simbridge.server.Supervisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ProblemReportTest {
    /** What must never be in a report, in all the forms that came to mind. */
    private val secrets = listOf(
        "+491701234567", "0170 1234567", "0170-123-4567", "(0170)1234567", "09121234567", "۰۹۱۲۱۲۳۴۵۶۷", "٠٩١٢١٢٣٤٥٦٧", "+۹۸۹۱۲۱۲۳۴۵۶۷", "1234567",
        "Sara Ahmadi", "سارا احمدی", "Meet me at eight", "ساعت هشت بیا", "Your code is 482913", "کد ۴۸۲۹۱۳", "482913",
        "FRITZ!Box 7590", "HomeWiFi_Sara", "02:53:42:00:5B:01", "02-53-42-00-5b-01", "192.168.178.23", "fe80::1c2d:3eff", "[2001:db8::1]:5555", "sara@example.com",
        "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8A", "3f786850e387550fdab836ed7e6dc881de23001b", "ghp_16C7e42F292c6912E7710c838347Ae178B4a", "token=abcdef0123456789", "holiday.jpg", "/sdcard/DCIM/Camera/IMG_2041.jpg",
        "content://sms/inbox/17", "Berlin, Hauptstrasse 5", "52.5200,13.4050", "IMEI 356938035643809", "8949020000001234567",
    )

    private val item = CheckupItem.newBuilder().setCheck(CheckupItem.Check.HELPER).setSeverity(CheckupItem.Severity.PROBLEM).setReason(CheckupItem.Reason.NO_WIFI).build()

    private fun facts(
        version: String = "0.9.2-debug", manufacturer: String = "samsung", model: String = "SM-S921B", release: String = "17", build: String = "CP1A.260105.004.S921BXXU1AXA1",
        numbers: String = "call1 app seconds=40 up=240..250 down_db=-30..-12 knobs=0/0/2 echo_way=240ms/-26\n", helper: String = "call1 server seconds=40 source=downlink/float silent=-/ear\n",
        history: List<HistoryEntry> = listOf(HistoryEntry(0, LinkEvent.SESSION_CLOSED, TransportKind.GATT, SessionEnd.NO_ACK), HistoryEntry(1_000, LinkEvent.ADAPTER_ON)),
        errors: Map<RecentErrors.Kind, Int> = mapOf(RecentErrors.Kind(RecentErrors.Place.HELPER, "IOException") to 3),
    ) = ReportFacts(
        version, manufacturer, model, release, 37, build, mapOf(Switch.LINK to true, Switch.WIFI to null), Supervisor.State.WAITING, Block.NO_WIFI, LinkState.Phase.ON, LinkState.Bluetooth.READY,
        listOf(item), history, numbers, helper,
        SilenceReport(
            ways = mapOf(TestStep.HEADSET to Known.WORKS, TestStep.MUTE to Known.NOT_TRIED), test = TestState.DONE,
            results = mapOf(TestStep.PLAIN to TestResult(TestOutcome.WORKS, -12, -9, 40)),
        ),
        errors,
    )

    private fun text(f: ReportFacts) = ProblemReport.text(f, ZoneOffset.UTC)

    @Test fun everythingThatHelpsIsInIt() {
        val lines = text(facts()).lines()
        for (
        line in listOf(
            ReportGate.TITLE, "app=0.9.2-debug android=17 sdk=37", "manufacturer=samsung model=SM-S921B", "build=CP1A.260105.004.S921BXXU1AXA1",
            "link=ON bluetooth=READY helper=WAITING block=NO_WIFI", "setting=LINK is=ON", "setting=WIFI is=UNKNOWN", "check=HELPER severity=PROBLEM reason=NO_WIFI value=0",
            "confirmed=OFF microphone=UNKNOWN test=DONE", "way=HEADSET known=WORKS", "step=PLAIN outcome=WORKS heard_db=-12 said_db=-9 zeros_ms=40",
            "call1 app seconds=40 up=240..250 down_db=-30..-12 knobs=0/0/2 echo_way=240ms/-26", "call1 server seconds=40 source=downlink/float silent=-/ear",
            "at=HELPER type=IOException count=3", "1970-01-01 00:00:00 SESSION_CLOSED GATT NO_ACK", "1970-01-01 00:00:01 ADAPTER_ON", "[connection]",
        )
        ) assertTrue(line, line in lines)
    }

    @Test fun nothingOfThisComesThroughAnyDoor() {
        for (secret in secrets) {
            val broken = facts(
                version = secret, manufacturer = secret, model = secret, release = secret, build = secret,
                numbers = "$secret\ncall1 app name=$secret\ncall1 app up=$secret\ncall1 $secret up=1", helper = "call2 server source=$secret\n$secret",
                errors = mapOf(RecentErrors.Kind(RecentErrors.Place.SCREENS, secret) to 1),
            )
            val text = text(broken)
            // What a maker calls a phone or a build may be any word; those are the maker's, and nobody else can write into them.
            for (line in text.lines()) if (!line.startsWith("build=") && !line.startsWith("manufacturer=")) assertFalse("$secret in $line", secret in line || secret.replace(' ', '_') in line)
        }
        val numbers = secrets.filter { s -> s.count(Char::isDigit) >= 6 && s.all { it.isDigit() || it in " +-()" } } + secrets.filter { ':' in it || '@' in it || '/' in it || '=' in it }
        assertTrue(numbers.size > 12)
        for (secret in numbers) for (field in listOf("build", "model", "manufacturer", "app", "android")) assertFalse("$field=$secret", ReportGate.isFine("$field=${secret.replace(' ', '_')}"))
    }

    @Test fun theGateKnowsOnlyWhatItKnows() {
        for (secret in secrets) {
            for (line in listOf(secret, "state $secret", "value=$secret", "setting=$secret", "check=$secret", "step=$secret", "type=$secret", "reason=HELPER $secret", "call1 app up=$secret", "app=1.0 note=$secret", "[$secret]", "2026-11-25 10:00:00 $secret", "2026-11-25 10:00:00 SESSION_OPENED $secret", "sdk=$secret")) {
                assertFalse(line, ReportGate.isFine(line))
            }
        }
        for (line in listOf("value=1234567", "model=+491701234567", "model=09121234567", "model=a@b.c", "model=x=y", "model=", "=x", "app", "build=a b", "build=192.168.0.1/5", "type=IOException:", "type=Sara", "helper=connected")) {
            assertFalse(line, ReportGate.isFine(line))
        }
        for (line in listOf("", "[state]", "model=Pixel_8_Pro", "model=2201117TY", "manufacturer=HUAWEI", "app=0.1.0", "android=12", "block=-", "value=-3")) assertTrue(line, ReportGate.isFine(line))
    }

    @Test fun everyWordOfTheAppPassesTheGate() {
        for (check in CheckupItem.Check.entries) for (reason in CheckupItem.Reason.entries) assertTrue(ReportGate.isFine("check=${check.name} severity=OK reason=${reason.name} value=0"))
        for (event in LinkEvent.entries) for (over in TransportKind.entries) for (end in SessionEnd.entries) assertTrue(ReportGate.isFine("2026-11-25 10:00:00 $event $over $end"))
        for (switch in Switch.entries) assertTrue(ReportGate.isFine("setting=${switch.name} is=OFF"))
        for (state in Supervisor.State.entries) for (block in Block.entries) assertTrue(ReportGate.isFine("link=ON bluetooth=OFF helper=${state.name} block=${block.name}"))
        for (known in Known.entries) assertTrue(ReportGate.isFine("way=MUTE known=${known.name}"))
        for (place in RecentErrors.Place.entries) assertTrue(ReportGate.isFine("at=${place.name} type=IllegalStateException count=1"))
        for (type in listOf("IOException", "RemoteError", "SocketTimeoutException", "OutOfMemoryError")) assertTrue(type, ReportGate.isFine("at=CRASH type=$type count=1"))
    }

    @Test fun onlyTheLastEventsAndAShortText() {
        val many = List(300) { HistoryEntry(it * 1_000L, LinkEvent.SESSION_CLOSED, TransportKind.L2CAP, SessionEnd.HANDSHAKE) }
        val text = text(facts(history = many))
        assertEquals(ProblemReport.EVENTS, text.lines().count { "SESSION_CLOSED" in it })
        assertTrue("1970-01-01 00:04:59" in text)
        assertTrue("${text.length}", text.length < 12_000)
        assertTrue(text.all { it == '\n' || it in ' '..'~' })
    }

    @Test fun errorsAreCountedByKind() {
        repeat(3) { RecentErrors.note(RecentErrors.Place.SCREENS, IllegalStateException("Sara +491701234567")) }
        repeat(40) { RecentErrors.note(RecentErrors.Place.HELPER, "Type${'A' + it % 26}${'A' + it / 26}Exception") }
        RecentErrors.note(RecentErrors.Place.SCREENS, IllegalStateException("x"))
        val all = RecentErrors.all()
        assertTrue(all.size <= 20)
        assertEquals("IllegalStateException", all.keys.last().type)
        assertFalse(all.toString(), "Sara" in all.toString())
    }
}

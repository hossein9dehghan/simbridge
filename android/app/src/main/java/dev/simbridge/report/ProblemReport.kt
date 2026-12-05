package dev.simbridge.report

import dev.simbridge.link.audio.CallNumbers
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.history.SessionEnd
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.server.SilenceReport
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What a problem report is made of: kinds, states and numbers. There is no field into which a name, a number of a person, a message or a network would fit. */
internal class ReportFacts(
    val appVersion: String,
    val manufacturer: String,
    val model: String,
    val release: String,
    val sdk: Int,
    val build: String,
    /** Names of switches and whether they are on. */
    val settings: Map<Switch, Boolean?>,
    val helper: Enum<*>,
    val block: Enum<*>?,
    val link: Enum<*>,
    val bluetooth: Enum<*>,
    val checkup: List<CheckupItem>,
    val history: List<HistoryEntry>,
    /** As [dev.simbridge.link.audio.CallNumbers] writes them, of the app and of the helper. */
    val numbers: String,
    val helperNumbers: String,
    val silence: SilenceReport?,
    val errors: Map<RecentErrors.Kind, Int>,
)

/** The settings of SimBridge that a report names. */
internal enum class Switch {
    LINK, HELPER, SILENCE, DARK_SCREEN, RETURNS, RENEWS, CONTROLS, MIRROR, ALL_FILES, SCREENING, EXACT_ALARMS, SECURE_SETTINGS, CALL_CONTROL, WIFI, DEVELOPER_OPTIONS, WIRELESS_DEBUGGING, NOTIFICATIONS,
}

/**
 * The text of a problem report. English, for whoever reads it; the user sees it whole before it goes anywhere, and only the user sends it. It is written from [ReportFacts], and then every line must pass
 * [ReportGate], so that nothing else can be in it. No Android classes.
 */
internal object ProblemReport {
    /** As many as are of use. */
    const val EVENTS = 60
    private val TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")

    fun text(f: ReportFacts, zone: ZoneId): String = ReportGate.pass(lines(f, zone)).joinToString("") { "$it\n" }

    private fun lines(f: ReportFacts, zone: ZoneId): List<String> = buildList {
        add(ReportGate.TITLE)
        add("app=${word(f.appVersion)} android=${word(f.release)} sdk=${f.sdk}")
        add("manufacturer=${word(f.manufacturer)} model=${word(f.model)}")
        add("build=${word(f.build)}")
        section("state")
        add("link=${f.link.name} bluetooth=${f.bluetooth.name} helper=${f.helper.name} block=${f.block?.name ?: "-"}")
        for ((switch, on) in f.settings) add("setting=${switch.name} is=${if (on == null) "UNKNOWN" else if (on) "ON" else "OFF"}")
        section("checkup")
        for (item in f.checkup) add("check=${item.check.name} severity=${item.severity.name} reason=${item.reason.name} value=${item.value}")
        section("silence")
        f.silence?.let { addAll(silence(it)) }
        section("sound of the last calls")
        addAll(f.numbers.trimEnd().lines())
        addAll(f.helperNumbers.trimEnd().lines())
        section("errors")
        for ((kind, count) in f.errors) add("at=${kind.place.name} type=${kind.type} count=${minOf(count, 9_999)}")
        section("connection")
        for (e in f.history.takeLast(EVENTS)) add(listOfNotNull(TIME.format(Instant.ofEpochMilli(e.timeMs).atZone(zone)), e.event, e.over, e.end).joinToString(" "))
    }

    private fun MutableList<String>.section(name: String) {
        add("")
        add("[$name]")
    }

    private fun silence(r: SilenceReport) = buildList {
        add("confirmed=${if (r.confirmed) "ON" else "OFF"} microphone=${r.mic.name} test=${r.test.name}")
        for ((way, known) in r.ways) add("way=${way.name} known=${known.name}")
        for ((step, result) in r.results) add("step=${step.name} outcome=${result.outcome.name} heard_db=${result.heardDb} said_db=${result.saidDb} zeros_ms=${minOf(result.zerosMs, 99_999)}")
    }

    private fun word(text: String) = text.trim().replace(' ', '_')
}

/**
 * The second wall: a line of a report is one of the few forms below, with keys that are known and values that fit them, or it is left out. Not a list of what must not be in it, which nobody could make complete.
 * No Android classes.
 */
internal object ReportGate {
    const val TITLE = "SimBridge problem report, Android"

    fun pass(lines: List<String>): List<String> = lines.filter(::isFine)

    fun isFine(line: String): Boolean = line.isEmpty() || line == TITLE || line in SECTIONS || line.all { it in ' '..'~' } && (isEvent(line) || isSound(line) || isFields(line))

    private val SECTIONS = listOf("state", "checkup", "silence", "sound of the last calls", "errors", "connection").map { "[$it]" }.toSet()

    private val DATE = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")
    private val KINDS = TransportKind.entries.map { it.name }.toSet()
    private val ENDS = SessionEnd.entries.map { it.name }.toSet()

    private fun isEvent(line: String): Boolean {
        if (line.length < 21 || !DATE.matches(line.take(19)) || line[19] != ' ') return false
        val words = line.drop(20).split(' ')
        if (LinkEvent.entries.none { it.name == words[0] } || words.size > 3) return false
        return words.drop(1).all { it in KINDS || it in ENDS }
    }

    private val SOUND = Regex("""call[123] (app|link|server|silence)( [a-z_]{2,20}=[^ ]{1,24})+""")
    private val SOUND_VALUE = Regex("""-?\d{1,5}(\.\.-?\d{1,5})?|-?\d{1,5}/-?\d{1,5}/\d{1,5}|(mic|-)/(ear|-)(/taken)?|(downlink|call|uplink|extraction)/(float|16)|\d{1,4}ms/-\d{1,3}|TCP|L2CAP|GATT|-""")

    private fun isSound(line: String) = SOUND.matches(line) && line.split(' ').drop(2).all { it.substringBefore('=') in CallNumbers.NAMES && SOUND_VALUE.matches(it.substringAfter('=')) }

    private val WORD = Regex("[A-Z][A-Z0-9_]{1,39}|-")
    private val NUMBER = Regex("""-?\d{1,5}""")
    private val VERSION = Regex("""\d{1,4}(\.\d{1,4}){0,2}([-.][a-z]{1,8}\d{0,3})?|[A-Za-z]{1,12}""")

    /** Names that a maker gives. Some have seven digits, but then letters follow. */
    private val MADE = Regex("""(?=.*[A-Za-z])(?!.*\d{9})(?!.*\d{6,}([^A-Za-z0-9]|$))[A-Za-z0-9][A-Za-z0-9_+().-]{0,39}""")
    private val BUILD = Regex("""(?!.*\d{9})(?=.*[A-Za-z])[A-Za-z0-9][A-Za-z0-9_.-]{0,59}""")
    private val TYPE = Regex("[A-Z][A-Za-z]{1,39}(Exception|Error|Throwable|Death)")

    private val FIELDS: Map<String, Regex> = mapOf(
        "app" to VERSION, "android" to VERSION, "sdk" to NUMBER, "manufacturer" to MADE, "model" to MADE, "build" to BUILD,
        "link" to WORD, "bluetooth" to WORD, "helper" to WORD, "block" to WORD, "setting" to WORD, "is" to WORD,
        "check" to WORD, "severity" to WORD, "reason" to WORD, "value" to NUMBER,
        "confirmed" to WORD, "microphone" to WORD, "test" to WORD, "way" to WORD, "known" to WORD, "step" to WORD, "outcome" to WORD, "heard_db" to NUMBER, "said_db" to NUMBER, "zeros_ms" to NUMBER,
        "at" to WORD, "type" to TYPE, "count" to NUMBER,
    )

    private fun isFields(line: String) = line.split(' ').all { part ->
        val at = part.indexOf('=')
        at > 0 && FIELDS[part.take(at)]?.matches(part.drop(at + 1)) == true
    }
}

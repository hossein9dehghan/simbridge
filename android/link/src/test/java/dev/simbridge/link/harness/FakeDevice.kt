package dev.simbridge.link.harness

import dev.simbridge.link.checkup.CheckupPort
import dev.simbridge.link.ring.Ringer
import dev.simbridge.link.ussd.UssdPort
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.CheckupItem.Check
import dev.simbridge.protocol.v1.CheckupItem.Reason
import dev.simbridge.protocol.v1.CheckupItem.Severity
import dev.simbridge.protocol.v1.CheckupReport

/** A phone that rings without a sound. */
internal class FakeRinger(private val out: (String) -> Unit = {}) : Ringer {
    var rings = false
        private set
    var fails = false
    var dead = false
    var key = false
    var silent = false
    var starts = 0
        private set

    override fun start(): Boolean {
        starts++
        rings = !fails
        out("FIND rings=$rings")
        return rings
    }

    override fun works() = !dead
    override fun touched() = key
    override fun maybeSilent() = silent

    override fun stop() {
        rings = false
        key = false
        out("FIND rings=false")
    }

    fun command(words: List<String>) {
        val on = words.getOrNull(1) != "off"
        when (words.getOrNull(0)) {
            "key" -> key = rings
            "silent" -> silent = on
            "fails" -> fails = on
        }
        out("FIND rings=$rings silent=$silent fails=$fails")
    }
}

/** A carrier that answers after a moment, as the last `next` says. */
internal class FakeUssd(private val after: (Long, () -> Unit) -> Unit, private val out: (String) -> Unit = {}) : UssdPort {
    override var available = true
    var denied = false
    var next = "answer"
    var text = "Harness balance: 12 345"
    var emergency = setOf<String>()
    val ran = ArrayList<Pair<Int, String>>()
    private val waiting = ArrayList<(UssdPort.Outcome) -> Unit>()

    override fun resolveSubscription(subscriptionId: Int) = (if (subscriptionId == 0) 1 else subscriptionId).takeIf { it in 1..2 }
    override fun isEmergency(digits: String) = digits in emergency

    override fun run(subscriptionId: Int, code: String, done: (UssdPort.Outcome) -> Unit) {
        if (denied) throw SecurityException("CALL_PHONE")
        ran += subscriptionId to code
        out("USSD subscription=$subscriptionId characters=${code.length} next=$next")
        val outcome = outcome(next)
        next = "answer"
        if (outcome == null) waiting += done else after(ANSWER_MS) { done(outcome) }
    }

    private fun outcome(name: String): UssdPort.Outcome? = when (name) {
        "never" -> null
        "refused" -> UssdPort.Outcome.Refused
        "no-service" -> UssdPort.Outcome.NoService
        else -> UssdPort.Outcome.Answer(text)
    }

    /** What never answered does now. */
    fun late() {
        waiting.toList().forEach { it(UssdPort.Outcome.Answer(text)) }
        waiting.clear()
    }

    fun command(words: List<String>) {
        when (words.getOrNull(0)) {
            "next" -> next = words.getOrNull(1) ?: "answer"
            "text" -> text = words.drop(1).joinToString(" ")
            "late" -> late()
            "denied", "allowed" -> denied = words[0] == "denied"
            "unsupported" -> available = words.getOrNull(1) == "off"
        }
        out("USSD ran=${ran.size} next=$next permission=${if (denied) "denied" else "allowed"} available=$available")
    }

    private companion object {
        const val ANSWER_MS = 1_500L
    }
}

/** Everything is fine, until it is told otherwise. Thread-safe. */
internal class FakeCheckup(private val changed: () -> Unit = {}, private val out: (String) -> Unit = {}) : CheckupPort {
    private val items = LinkedHashMap<Check, CheckupItem>()
    var asked = 0
        private set

    init {
        for (check in Check.values()) if (check != Check.UNRECOGNIZED && check != Check.CHECK_UNSPECIFIED) set(check, Severity.OK, Reason.REASON_UNSPECIFIED, 0)
    }

    @Synchronized
    override fun report(): CheckupReport {
        asked++
        return CheckupReport.newBuilder().addAllItems(items.values).setManufacturer("Harness").setModel("Mac").setAndroidRelease("17").setAndroidSdk(37)
            .setAppVersion("harness").build()
    }

    @Synchronized
    fun set(check: Check, severity: Severity, reason: Reason, value: Int) {
        items[check] = CheckupItem.newBuilder().setCheck(check).setSeverity(severity).setReason(reason).setValue(value).build()
    }

    fun command(words: List<String>) {
        val check = Check.values().firstOrNull { it.name.equals(words.getOrNull(0), ignoreCase = true) && it in items }
        val severity = Severity.values().firstOrNull { it.name.equals(words.getOrNull(1), ignoreCase = true) && it != Severity.UNRECOGNIZED }
        val reason = words.getOrNull(2)?.let { name -> Reason.values().firstOrNull { it.name.equals(name, ignoreCase = true) && it != Reason.UNRECOGNIZED } } ?: Reason.REASON_UNSPECIFIED
        if (check != null && severity != null) {
            set(check, severity, reason, words.getOrNull(3)?.toIntOrNull() ?: 0)
            changed()
        }
        out("CHECKUP ${if (check != null && severity != null) "$check $severity $reason" else "unknown"}")
    }
}

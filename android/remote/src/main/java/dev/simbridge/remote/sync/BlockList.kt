package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.BlockRequest
import dev.simbridge.protocol.v1.BlockRule
import dev.simbridge.protocol.v1.BlockState
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.pack
import dev.simbridge.remote.store.readMany
import dev.simbridge.remote.store.readText
import dev.simbridge.remote.store.unpack
import dev.simbridge.remote.store.writeText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Whom the user does not want to hear on this phone (blocking.md). */
data class Rule(val kind: Kind, val value: String, val calls: Boolean, val messages: Boolean) {
    enum class Kind { NUMBER, PREFIX, SENDER, WITHHELD }

    val id get() = "$kind:$value"

    /** What both phones accept. */
    val isValid: Boolean
        get() {
            if (value.length > 40) return false
            val digits = Addresses.digits(value)
            return when (kind) {
                Kind.NUMBER -> digits.length >= 3 && !isEmergency(value)
                Kind.PREFIX -> digits.length >= 3 && (value[0] == '+' || value[0] in '0'..'9') && plain(value) == value && EVERYWHERE.none { it.startsWith(value) } && !isEmergency(value)
                Kind.SENDER -> value.length in 1..11 && !value.all(Char::isDigit)
                Kind.WITHHELD -> value.isEmpty()
            }
        }

    fun matches(address: String): Boolean {
        val named = address.any(Char::isLetter)
        return when (kind) {
            Kind.WITHHELD -> address.isEmpty()
            Kind.SENDER -> named && address.trim().equals(value, ignoreCase = true)
            Kind.NUMBER -> {
                if (named || address.isEmpty()) return false
                val a = plain(address)
                val b = plain(value)
                if (a == b) return a.isNotEmpty()
                val first = Addresses.digits(a)
                val second = Addresses.digits(b)
                first.length >= 9 && second.length >= 9 && first.takeLast(9) == second.takeLast(9)
            }
            Kind.PREFIX -> !named && address.isNotEmpty() && plain(address).let { it.startsWith(value) || international(it).startsWith(international(value)) }
        }
    }

    fun message(): BlockRule = BlockRule.newBuilder().setKind(BlockRule.Kind.forNumber(kind.ordinal + 1)).setValue(value).setCalls(calls).setMessages(messages).build()

    companion object {
        /** Those that are one everywhere; a country's own can be somebody's number elsewhere, and the SIM phone looks again. */
        private val EVERYWHERE = setOf("112", "911", "999", "000")

        fun isEmergency(address: String): Boolean = Addresses.digits(address) in EVERYWHERE && address.none(Char::isLetter)

        /** Only the digits and a leading plus count. */
        fun plain(number: String): String {
            val ascii = ContactMatch.asciiDigits(number).trim()
            return (if (ascii.startsWith("+")) "+" else "") + ascii.filter { it in '0'..'9' }
        }

        private fun international(plain: String) = if (plain.startsWith("00")) "+" + plain.drop(2) else plain

        /** For a number or a sender's name as it stands in a conversation or a call. */
        fun of(address: String, calls: Boolean, messages: Boolean): Rule = when {
            address.isEmpty() -> Rule(Kind.WITHHELD, "", true, false)
            address.any(Char::isLetter) -> Rule(Kind.SENDER, address.trim().take(11), false, messages)
            else -> Rule(Kind.NUMBER, plain(Addresses.cleaned(address)), calls, messages)
        }

        /** Null for a kind that this version does not know. */
        fun of(rule: BlockRule): Rule? = Kind.entries.getOrNull(rule.kind.ordinal - 1)?.takeIf { rule.kind != BlockRule.Kind.UNRECOGNIZED }?.let { Rule(it, rule.value.take(40), rule.calls, rule.messages) }

        fun call(number: String, rules: List<Rule>): Rule? = if (isEmergency(number)) null else rules.firstOrNull { it.calls && it.matches(number) }

        /** A rule for exactly this one counts more than one for many. */
        fun text(address: String, rules: List<Rule>): Rule? =
            if (address.isEmpty() || isEmergency(address)) null else rules.filter { it.messages && it.matches(address) }.minByOrNull { if (it.kind == Kind.PREFIX) 1 else 0 }
    }
}

/** The list lies on the SIM phone, so that it works before this one is woken, and here, because the phone may hear of a call before its number. */
class BlockList(private val scope: CoroutineScope, private val link: PhoneLink, private val db: PhoneDb, private val now: () -> Long = System::currentTimeMillis) {
    enum class Screening { UNKNOWN, ACTIVE, NOT_ALLOWED, NOT_AVAILABLE }
    enum class Problem { INVALID, TOO_MANY }

    /** The phone's list is another one than the one that was changed here: the user decides ([settle]). */
    data class Conflict(val rules: List<Rule>, val rejectsOnPhone: Boolean, internal val revision: Long)

    data class State(
        val rules: List<Rule> = emptyList(),
        val rejectsOnPhone: Boolean = false,
        internal val revision: Long = 0,
        /** The phone has it like this. */
        val onPhone: Boolean = true,
        /** After an emergency call nothing is blocked for a while; 0: not paused. */
        val pausedUntilMs: Long = 0,
        val screening: Screening = Screening.UNKNOWN,
        val conflict: Conflict? = null,
        /** The SIM phone's app does not know it: only this phone filters. */
        val needsUpdate: Boolean = false,
        /** The phone did not take the list. */
        val refused: Boolean = false,
    )

    private val states = MutableStateFlow(load())
    val state: StateFlow<State> get() = states
    private var session = 0L
    private var sending = false

    private fun load(): State = db.value(KEY)?.let {
        unpack(it) { State(readMany { Rule(Rule.Kind.valueOf(readText()), readText(), readBoolean(), readBoolean()) }, readBoolean(), readLong(), readBoolean(), readLong()) }
    } ?: State()

    private fun keep(s: State) {
        states.value = s
        db.setValue(KEY, pack {
            writeInt(s.rules.size)
            s.rules.forEach {
                writeText(it.kind.name)
                writeText(it.value)
                writeBoolean(it.calls)
                writeBoolean(it.messages)
            }
            writeBoolean(s.rejectsOnPhone)
            writeLong(s.revision)
            writeBoolean(s.onPhone)
            writeLong(s.pausedUntilMs)
        })
    }

    // ------------------------------------------------------------ asking, any thread

    fun blocksCall(number: String): Boolean = states.value.let { it.pausedUntilMs <= now() && Rule.call(number, it.rules) != null }

    /** The rule that puts its messages aside. */
    fun messageRule(address: String): Rule? = Rule.text(address, states.value.rules)

    fun rule(address: String): Rule? = Rule.of(address, calls = true, messages = true).let { wanted -> states.value.rules.firstOrNull { it.kind == wanted.kind && it.matches(address) } }

    // ------------------------------------------------------------ the user

    /** Counts here at once, and on the phone with the next connection. */
    suspend fun add(new: List<Rule>): Problem? = scope.here {
        if (!new.all { it.isValid }) return@here Problem.INVALID
        var rules = states.value.rules
        for (rule in new) rules = listOf(rule) + rules.filterNot { it.kind == rule.kind && (it.value == rule.value || (rule.kind == Rule.Kind.NUMBER && it.matches(rule.value))) }
        if (rules.size > MAXIMUM) return@here Problem.TOO_MANY
        change { it.copy(rules = rules) }
        null
    }

    suspend fun remove(rule: Rule) = scope.here { change { s -> s.copy(rules = s.rules.filter { it.id != rule.id }) } }
    suspend fun replace(rule: Rule) = scope.here { change { s -> s.copy(rules = s.rules.map { if (it.id == rule.id) rule else it }) } }
    suspend fun setRejectsOnPhone(on: Boolean) = scope.here { change { it.copy(rejectsOnPhone = on) } }

    private fun change(edit: (State) -> State) {
        keep(edit(states.value).copy(onPhone = false, refused = false))
        scope.launch { push() }
    }

    suspend fun settle(keepMine: Boolean) = scope.here {
        val conflict = states.value.conflict ?: return@here
        val s = states.value.copy(conflict = null, revision = conflict.revision)
        keep(if (keepMine) s else s.copy(rules = conflict.rules, rejectsOnPhone = conflict.rejectsOnPhone, onPhone = true))
        if (keepMine) scope.launch { push() }
    }

    // ------------------------------------------------------------ the phone

    fun connected() {
        scope.launch {
            try {
                val reply = link.request(Envelope.newBuilder().setBlockRequest(BlockRequest.newBuilder().setAction(BlockRequest.Action.GET)))
                if (!reply.hasBlockState()) return@launch
                states.value = states.value.copy(needsUpdate = false)
                apply(reply.blockState)
                push()
            } catch (e: LinkFailure) {
                if (e.isRemote(ProtoError.Code.UNSUPPORTED)) states.value = states.value.copy(needsUpdate = true)
            }
        }
    }

    private suspend fun push() {
        if (sending) return
        sending = true
        try {
            while (true) {
                val sent = states.value
                if (sent.onPhone || sent.conflict != null || sent.needsUpdate) return
                val set = BlockRequest.newBuilder().setAction(BlockRequest.Action.SET).setRevision(sent.revision).addAllRules(sent.rules.map { it.message() }).setRejectOnPhone(sent.rejectsOnPhone)
                val reply = link.request(Envelope.newBuilder().setBlockRequest(set))
                if (!reply.hasBlockState()) return
                val theirs = reply.blockState
                if (theirs.rulesList.mapNotNull(Rule::of) == sent.rules && theirs.rejectOnPhone == sent.rejectsOnPhone) {
                    // What was changed meanwhile goes after it.
                    val now = states.value
                    keep(noted(now, theirs).copy(revision = theirs.revision, onPhone = now.rules == sent.rules && now.rejectsOnPhone == sent.rejectsOnPhone))
                } else {
                    apply(theirs)
                    if (states.value == sent) return // nothing that another round would change
                }
            }
        } catch (e: LinkFailure) {
            if (e.isRemote(ProtoError.Code.UNSUPPORTED)) states.value = states.value.copy(needsUpdate = true)
            else if (e.kind == LinkFailure.Kind.REMOTE) states.value = states.value.copy(refused = true)
        } finally {
            sending = false
        }
    }

    /** A push: the screening or the pause changed. */
    fun receive(state: BlockState, session: Long) {
        if (session < this.session) return
        this.session = session
        apply(state)
    }

    private fun noted(s: State, theirs: BlockState): State = s.copy(
        screening = when (theirs.screening) {
            BlockState.Screening.ACTIVE -> Screening.ACTIVE
            BlockState.Screening.NOT_ALLOWED -> Screening.NOT_ALLOWED
            BlockState.Screening.NOT_AVAILABLE -> Screening.NOT_AVAILABLE
            else -> Screening.UNKNOWN
        },
        pausedUntilMs = theirs.pausedUntilMs,
    )

    private fun apply(theirs: BlockState) {
        val s = noted(states.value, theirs)
        val rules = theirs.rulesList.take(MAXIMUM).mapNotNull(Rule::of)
        keep(
            when {
                s.onPhone -> s.copy(rules = rules, rejectsOnPhone = theirs.rejectOnPhone, revision = theirs.revision)
                theirs.revision == s.revision -> s
                // The answer to this very change got lost.
                rules == s.rules && theirs.rejectOnPhone == s.rejectsOnPhone -> s.copy(revision = theirs.revision, onPhone = true)
                // A phone that has none yet.
                rules.isEmpty() && theirs.revision == 0L -> s.copy(revision = 0)
                else -> s.copy(conflict = Conflict(rules, theirs.rejectOnPhone, theirs.revision))
            },
        )
    }

    fun reset() {
        states.value = State()
    }

    companion object {
        const val MAXIMUM = 500
        private const val KEY = "blocks"
    }
}

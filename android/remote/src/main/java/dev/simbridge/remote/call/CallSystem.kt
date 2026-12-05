package dev.simbridge.remote.call

import dev.simbridge.remote.store.Addresses
import java.util.Locale

/** Why the system is told that a call is over. */
enum class CallEnd {
    /** The user here hung up or rejected. */
    LOCAL, FAILED, REMOTE, UNANSWERED, ANSWERED_ELSEWHERE, DECLINED_ELSEWHERE
}

/** What a call is for Android: what is being answered still rings. */
enum class ShownState { RINGING, DIALING, ACTIVE, HOLDING }

/** Where a call can be heard. [name]: the accessory's own one, empty where Android does not tell. */
data class SoundOutput(val id: String, val kind: Kind, val name: String = "") {
    enum class Kind { EARPIECE, SPEAKER, BLUETOOTH, WIRED, OTHER }

    val isAccessory: Boolean get() = kind != Kind.EARPIECE && kind != Kind.SPEAKER
}

/** What a call can be heard with now, in the order of the menu, and what it is heard with. */
data class SoundOutputs(val all: List<SoundOutput> = emptyList(), val current: SoundOutput? = null) {
    /** Something besides this phone itself: a menu instead of the speaker button. */
    val hasAccessory: Boolean get() = all.any { it.isAccessory }
    val isSpeaker: Boolean get() = current?.kind == SoundOutput.Kind.SPEAKER
    val speaker: SoundOutput? get() = all.firstOrNull { it.kind == SoundOutput.Kind.SPEAKER }

    /** What is heard without the speaker. */
    val quiet: SoundOutput? get() = all.firstOrNull { it.kind == SoundOutput.Kind.WIRED } ?: all.firstOrNull { it.kind == SoundOutput.Kind.EARPIECE } ?: all.firstOrNull { it.kind != SoundOutput.Kind.SPEAKER }
}

/** The system's calls. [TelecomSystem] is the real one. Everything on the loop. Ids are this phone's own. */
interface CallSystem {
    interface Events {
        /** An outgoing call exists for the system. */
        fun onStarted(id: String)

        /** The system does not show this call. */
        fun onRefused(id: String)

        // What the user did outside the app: a headset, a car, a watch, another app's call.
        fun onAnswer(id: String)
        fun onEnd(id: String)

        /** [bySystem]: for a call of another app. Then this phone has no sound for it, whatever the SIM phone says. */
        fun onHold(id: String, held: Boolean)
        fun onMute(muted: Boolean)
        fun onTones(id: String, digits: String)

        /** A key was pressed that ends the ringing. */
        fun onSilence(id: String)

        /** Our calls have the sound of this phone, or not any more. */
        fun onSound(active: Boolean)
        fun onOutputs(outputs: SoundOutputs)

        /** There is a call that is not of this app, or none any more. */
        fun onOtherCall(there: Boolean)
    }

    var events: Events

    /** Empty [number]: withheld. */
    fun ring(id: String, number: String, name: String?)
    fun start(id: String, number: String, name: String?)
    fun update(id: String, number: String, name: String?)
    fun show(id: String, state: ShownState)
    fun end(id: String, why: CallEnd)
    fun select(output: SoundOutput)
}

/** Something went wrong that the user should read. */
enum class CallProblem {
    EMERGENCY, SERVICE_CODE, INVALID_NUMBER, NOT_CONNECTED, NOT_ALLOWED, BUSY, REFUSED, NOT_CONFIRMED,

    /** Android did not take the call. */
    SYSTEM, ANSWER_FAILED, CONTROL_FAILED,

    /** It could not be given to the SIM phone, or taken from it. */
    MOVE_FAILED,

    /** Holding needs full call control on the SIM phone. */
    HOLD_NOT_AVAILABLE, HOLD_FAILED,

    /** Another paired device answered first, or took the call (several.md). */
    OTHER_DEVICE,
}

/** Numbers that must be dialled on a phone itself (`calls.md`). The SIM phone knows its network's numbers and refuses them too; this is the part this phone can know. */
object EmergencyNumbers {
    /** Emergency on GSM phones everywhere or without a SIM, except 118: a directory service in places. */
    private val everywhere = setOf("112", "911", "999", "000", "08", "110", "119")
    private val regional = mapOf(
        "IR" to setOf("110", "115", "125"), "GB" to setOf("111"), "NZ" to setOf("111"), "AU" to setOf("106"), "IN" to setOf("100", "101", "102", "108"),
        "FR" to setOf("15", "17", "18", "114"), "IT" to setOf("113", "115", "118"), "ES" to setOf("061", "091", "062"), "CH" to setOf("117", "118", "144"),
        "AT" to setOf("122", "133", "144"), "TR" to setOf("155", "156"), "RU" to setOf("101", "102", "103"), "BR" to setOf("190", "192", "193"),
        "CN" to setOf("120", "122"), "JP" to setOf("118"), "KR" to setOf("113"), "AE" to setOf("998", "997"), "SA" to setOf("997", "998"), "IQ" to setOf("104", "115", "122"),
        "AF" to setOf("102", "119"), "PK" to setOf("15", "115", "1122"), "ZA" to setOf("10111", "10177"), "MX" to setOf("066"), "AR" to setOf("100", "101", "107"),
    )

    /** Why a number cannot be called, or null. The SIM phone checks again. */
    fun problem(number: String, region: String = Locale.getDefault().country): CallProblem? = when {
        // Codes run in the network (call forwarding, balance); they are not calls. Commas would send tones.
        number.any { it in "*#" } -> CallProblem.SERVICE_CODE
        number.any { it in ",;" || it.isLetter() } || digits(number).length !in 1..20 -> CallProblem.INVALID_NUMBER
        contains(number, region) -> CallProblem.EMERGENCY
        else -> null
    }

    fun contains(number: String, region: String = Locale.getDefault().country): Boolean {
        val text = Addresses.cleaned(number)
        if (text.any { it in "*#" }) return false
        val digits = digits(text)
        return digits in everywhere || regional[region]?.contains(digits) == true
    }

    private fun digits(number: String) = Addresses.cleaned(number).filter { it in '0'..'9' }
}

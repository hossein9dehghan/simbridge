package dev.simbridge.server

import java.util.Base64

/** The user's own hotspot. Not a data class: `toString` must not print it. [security] is SoftApConfiguration's number. */
internal class ShareNetwork(val ssid: String, val passphrase: String, val security: Int)

/** What the shell server says about internet sharing (SHARE_STATE_OK). Not a data class either. */
internal class ShareReport(
    val state: State,
    val failure: Failure = Failure.NONE,
    /** TetheringManager's number, 0 = none. */
    val code: Int = 0,
    /** Null: Android does not let us read it. */
    val network: ShareNetwork? = null,
    /** Null: unknown. */
    val clients: Int? = null,
    /** 0: unknown. */
    val frequencyMhz: Int = 0,
    /** Seconds until it is taken back, unless an iPhone is there; 0 = it is not. */
    val undoS: Int = 0,
) {
    /** UNKNOWN: ask again soon. */
    enum class State { UNKNOWN, OFF, STARTING, ON, STOPPING, FAILED, UNSUPPORTED }
    enum class Failure { NONE, NOT_ALLOWED, CARRIER, WIFI, TIMEOUT, OTHER, BLUETOOTH, UNDONE }

    fun encode(): ByteArray = Fields.encode(
        buildMap {
            put("state", state.name)
            if (failure != Failure.NONE) put("failure", failure.name)
            if (code != 0) put("code", code.toString())
            network?.let {
                put("ssid", base64(it.ssid))
                put("pass", base64(it.passphrase))
                put("security", it.security.toString())
            }
            clients?.let { put("clients", it.toString()) }
            if (frequencyMhz != 0) put("mhz", frequencyMhz.toString())
            if (undoS != 0) put("undo", undoS.toString())
        },
    )

    companion object {
        /** A state or failure that a newer server may know and we do not is UNKNOWN or OTHER. */
        fun decode(payload: ByteArray): ShareReport {
            val fields = Fields.decode(payload)
            val ssid = fields["ssid"]?.let(::text)
            return ShareReport(
                State.entries.firstOrNull { it.name == fields["state"] } ?: State.UNKNOWN,
                fields["failure"]?.let { name -> Failure.entries.firstOrNull { it.name == name } ?: Failure.OTHER } ?: Failure.NONE,
                fields["code"]?.let(::number) ?: 0,
                if (ssid == null) null else ShareNetwork(ssid, fields["pass"]?.let(::text).orEmpty(), fields["security"]?.let(::number) ?: -1),
                fields["clients"]?.let(::number)?.takeIf { it >= 0 },
                fields["mhz"]?.let(::number) ?: 0,
                fields["undo"]?.let(::number) ?: 0,
            )
        }

        private fun base64(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())

        private fun text(value: String): String = try {
            String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            throw WireException(ErrorCode.BAD_FRAME, "bad text")
        }

        private fun number(value: String): Int = value.toIntOrNull() ?: throw WireException(ErrorCode.BAD_FRAME, "bad number")
    }
}

/** The first byte of BLUETOOTH_SHARE: 0, 1, 2 and 3. */
internal enum class BluetoothShare { STATE, ON, OFF, SEEN }

/** The app's side of the messages. */
internal interface ShareRequests {
    fun shareState(): ShareReport

    /** [ui]: Android may show the carrier's own question on this phone. */
    fun shareOn(ui: Boolean): ShareReport
    fun shareOff(): ShareReport

    /** An iPhone has just asked: the link works. Only Bluetooth has a use for it. */
    fun shareSeen(): ShareReport = shareState()
}

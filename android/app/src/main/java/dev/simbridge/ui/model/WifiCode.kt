package dev.simbridge.ui.model

import dev.simbridge.protocol.v1.SharingState.Security

/** The content of a QR code that joins a Wi-Fi network, as the cameras of phones read it. Holds the password. */
internal object WifiCode {
    /** Null: there is no such code for this kind of network. */
    fun text(network: Facts.Network): String? {
        val type = when (network.security) {
            Security.OPEN -> "nopass"
            Security.WPA2, Security.WPA2_WPA3 -> "WPA"
            Security.WPA3 -> "SAE"
            else -> return null
        }
        if (network.name.isEmpty() || (type != "nopass" && network.password.isEmpty())) return null
        return "WIFI:T:$type;S:${escape(network.name)};" + (if (type == "nopass") "" else "P:${escape(network.password)};") + ";"
    }

    private fun escape(text: String) = buildString {
        for (c in text) {
            if (c in "\\;,:\"") append('\\')
            append(c)
        }
    }
}

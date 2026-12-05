package dev.simbridge.link.ble

import java.util.UUID

/** The GATT profile of `transport.md`. */
object BleUuids {
    val SERVICE: UUID = UUID.fromString("DB199043-95B1-4520-A3F4-E9A7EAFC90E2")
    val INFO: UUID = UUID.fromString("65B3ABD4-74AA-4AB0-9AFF-1A6279BF132A")
    val RX: UUID = UUID.fromString("12E4B6BC-7F9D-450E-A2CE-FC325BCC2409")
    val TX: UUID = UUID.fromString("193FCBEA-68DA-472A-BAF9-CB0051DAFA27")

    /** Client Characteristic Configuration. */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val VERSION: Byte = 1

    /** INFO: version, then the audio PSM big-endian (0 = none). */
    fun info(psm: Int): ByteArray {
        require(psm in 0..0xffff)
        return byteArrayOf(VERSION, (psm ushr 8).toByte(), psm.toByte())
    }
}

package dev.simbridge.protocol.crypto

import org.bouncycastle.asn1.nist.NISTNamedCurves
import org.bouncycastle.math.ec.ECPoint
import java.math.BigInteger
import java.security.MessageDigest

private val bcCurve = NISTNamedCurves.getByName("P-256")

fun String.hex(): ByteArray {
    require(length % 2 == 0)
    return ByteArray(length / 2) { substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

/** BouncyCastle point arithmetic: independent of the JCA code under test. */
object Bc {
    fun publicKey(scalar: ByteArray): ByteArray = bcCurve.g.multiply(BigInteger(1, scalar)).normalize().getEncoded(false)

    fun ecdh(scalar: ByteArray, peerPublic: ByteArray): ByteArray {
        val peer: ECPoint = bcCurve.curve.decodePoint(peerPublic)
        return peer.multiply(BigInteger(1, scalar)).normalize().affineXCoord.encoded
    }
}

/** A software key with a fixed private scalar. */
fun fixedKey(scalar: ByteArray): SoftwareKeyAgreement = SoftwareKeyAgreement.fromPrivateScalar(scalar, Bc.publicKey(scalar))

class FakePairing(paired: List<ByteArray> = emptyList(), var secret: ByteArray? = null) : PairingState {
    private val pairedHex = paired.map { it.hex() }.toMutableSet()

    override fun isPaired(initiatorStatic: ByteArray) = initiatorStatic.hex() in pairedHex

    override fun pairingSecret(): ByteArray? = secret
}

/** Flips the low bit of byte [index]. */
fun ByteArray.flip(index: Int): ByteArray = copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }

package app.orangedrop.core

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** An ephemeral EC key pair: the public half is sent to the other side, the private half never leaves memory. */
class EphemeralKeys(val publicEncoded: ByteArray, internal val private: PrivateKey)

/**
 * Crypto behind "remember this device". Nothing secret ever crosses the network:
 *  - when the host chooses "remember", both sides derive the same key from an ECDH exchange
 *    (a passive listener on the Wi-Fi cannot compute it),
 *  - later the device proves it owns the key with an HMAC over a one-time challenge,
 *    so there is nothing to sniff and replay.
 */
object TrustCrypto {
    private const val CURVE = "secp256r1"
    private const val KDF_LABEL = "orangedrop-trust-v1"
    const val MAX_PUBLIC_KEY_BYTES = 200

    fun newKeyPair(): EphemeralKeys {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE))
        val pair = generator.generateKeyPair()
        return EphemeralKeys(pair.public.encoded, pair.private)
    }

    /** Same result on both sides: SHA-256(label || ECDH shared secret). Throws on a malformed peer key. */
    fun deriveKey(own: EphemeralKeys, peerPublicEncoded: ByteArray): ByteArray {
        require(peerPublicEncoded.size in 1..MAX_PUBLIC_KEY_BYTES) { "bad public key size" }
        val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPublicEncoded))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(own.private)
        agreement.doPhase(peer, true)
        return MessageDigest.getInstance("SHA-256").digest(KDF_LABEL.toByteArray(Charsets.UTF_8) + agreement.generateSecret())
    }

    /** What a returning device sends instead of any secret. */
    fun proof(key: ByteArray, nonce: String): String = hmacHex(key, "orangedrop-proof-v1|$nonce")

    /** What the host answers with, so the device knows it is talking to the host it remembered. */
    fun hostProof(key: ByteArray, nonce: String): String = hmacHex(key, "orangedrop-host-v1|$nonce")

    fun toB64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    /** Throws IllegalArgumentException on malformed input. */
    fun fromB64(text: String): ByteArray = Base64.getDecoder().decode(text)

    private fun hmacHex(key: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }
}

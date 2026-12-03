package com.mfhoom.app

import android.util.Base64
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Zero-Knowledge End-to-End Voice Encryption Engine:
 * - Ephemeral ECDH (secp256r1 / P-256) key exchange per call
 * - HKDF-SHA256 key derivation combining ECDH shared secret + roomSecret
 * - Per-frame AES-256-GCM (128-bit auth tag) with deterministic 12-byte IV & roomId AAD
 * - Safety Verification Badge (4 digits + 3 security emojis) matching on both devices
 */
class VoiceCryptoEngine {

    private var localKeyPair: KeyPair? = null
    private var localPublicKeyBytes: ByteArray? = null
    @Volatile
    private var sessionAesKey: SecretKeySpec? = null
    private var roomIdBytes: ByteArray = "general".toByteArray(Charsets.UTF_8)

    @Volatile
    var safetyVerificationCode: String = ""
        private set

    fun isReady(): Boolean = sessionAesKey != null

    /**
     * Step 1: Generate a fresh ephemeral ECDH P-256 keypair for this call.
     * Returns Base64-encoded X.509 public key to embed in CALL_OFFER / CALL_ANSWER.
     */
    @Synchronized
    fun generateEphemeralKeyPair(roomId: String): String {
        roomIdBytes = roomId.toByteArray(Charsets.UTF_8)
        sessionAesKey = null
        safetyVerificationCode = ""

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        localKeyPair = kp
        val pubBytes = kp.public.encoded
        localPublicKeyBytes = pubBytes
        return Base64.encodeToString(pubBytes, Base64.NO_WRAP)
    }

    /**
     * Step 2: Derive sessionAesKey & safetyVerificationCode using peer's ECDH public key + roomSecret.
     */
    @Synchronized
    fun deriveSessionKeys(peerPubKeyBase64: String, roomSecret: String): Boolean {
        return try {
            val kp = localKeyPair ?: return false
            val myPub = localPublicKeyBytes ?: return false
            val peerPubBytes = Base64.decode(peerPubKeyBase64, Base64.NO_WRAP)

            val kf = KeyFactory.getInstance("EC")
            val peerPub = kf.generatePublic(X509EncodedKeySpec(peerPubBytes))

            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(kp.private)
            ka.doPhase(peerPub, true)
            val sharedSecret = ka.generateSecret()

            // HKDF-SHA256: salt = SHA-256(roomSecret), ikm = sharedSecret
            val salt = MessageDigest.getInstance("SHA-256").digest(roomSecret.toByteArray(Charsets.UTF_8))
            val prk = hkdfExtract(salt, sharedSecret)
            val aesKeyBytes = hkdfExpand(prk, "mfhoom-v5-voice-aes256".toByteArray(Charsets.UTF_8), 32)
            sessionAesKey = SecretKeySpec(aesKeyBytes, "AES")

            // Deterministic Safety Verification Code (identical on caller & callee)
            safetyVerificationCode = computeSafetyCode(myPub, peerPubBytes, roomSecret)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Initializes deterministic self-test session key for Loopback diagnostics using local ECDH keypair.
     */
    @Synchronized
    fun initLoopbackSelfKey(roomId: String, roomSecret: String): String {
        val pubB64 = generateEphemeralKeyPair(roomId)
        deriveSessionKeys(pubB64, roomSecret)
        return safetyVerificationCode
    }

    /**
     * Deterministic 12-byte IV: [4-byte senderHash (BigEndian)][8-byte sequenceNumber (BigEndian)]
     */
    private fun buildIv(senderHash: Int, sequenceNumber: Int): ByteArray {
        val bb = ByteBuffer.allocate(12)
        bb.putInt(senderHash)
        bb.putLong(sequenceNumber.toLong() and 0xFFFFFFFFL)
        return bb.array()
    }

    fun encryptFrame(plainAdpcm: ByteArray, senderHash: Int, sequenceNumber: Int): ByteArray? {
        val key = sessionAesKey ?: return null
        return try {
            val iv = buildIv(senderHash, sequenceNumber)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(roomIdBytes)
            cipher.doFinal(plainAdpcm)
        } catch (_: Exception) {
            null
        }
    }

    fun decryptFrame(cipherBytes: ByteArray, senderHash: Int, sequenceNumber: Int): ByteArray? {
        val key = sessionAesKey ?: return null
        return try {
            val iv = buildIv(senderHash, sequenceNumber)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(roomIdBytes)
            cipher.doFinal(cipherBytes)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun reset() {
        localKeyPair = null
        localPublicKeyBytes = null
        sessionAesKey = null
        safetyVerificationCode = ""
    }

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter: Byte = 1
        while (offset < length) {
            mac.reset()
            mac.update(t)
            mac.update(info)
            mac.update(counter)
            t = mac.doFinal()
            val toCopy = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, toCopy)
            offset += toCopy
            counter++
        }
        return out
    }

    private fun computeSafetyCode(pubA: ByteArray, pubB: ByteArray, roomSecret: String): String {
        val aB64 = Base64.encodeToString(pubA, Base64.NO_WRAP)
        val bB64 = Base64.encodeToString(pubB, Base64.NO_WRAP)
        val first = if (aB64 <= bB64) pubA else pubB
        val second = if (aB64 <= bB64) pubB else pubA

        val md = MessageDigest.getInstance("SHA-256")
        md.update(first)
        md.update(second)
        md.update(roomSecret.toByteArray(Charsets.UTF_8))
        val hash = md.digest()

        val num = (((hash[0].toInt() and 0xFF) shl 8) or (hash[1].toInt() and 0xFF)) % 10000
        val codeStr = num.toString().padStart(4, '0')
        val emojis = listOf("🔐", "⚡", "🛰️", "🛡️", "🎧", "🔥", "💎", "🌊", "🚀", "🧬", "🔑", "🌟")
        val e1 = emojis[abs(hash[2].toInt()) % emojis.size]
        val e2 = emojis[abs(hash[3].toInt()) % emojis.size]
        val e3 = emojis[abs(hash[4].toInt()) % emojis.size]
        return "🛡️ $codeStr • $e1$e2$e3"
    }
}

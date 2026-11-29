package com.meeragram.app

import android.util.Base64
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CryptoHelper {
    private val rng = SecureRandom()
    private const val ALPHABET = "23456789abcdefghjkmnpqrstuvwxyz"

    data class Identity(
        val userId: String,
        val pubKeyB64: String,
        val privPkcs8B64: String,
        val privateKey: PrivateKey
    )

    private fun toFixed32(bi: BigInteger): ByteArray {
        val raw = bi.toByteArray()
        val out = ByteArray(32)
        if (raw.size <= 32) {
            System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
        } else {
            System.arraycopy(raw, raw.size - 32, out, 0, 32)
        }
        return out
    }

    fun generateIdentityKeyPair(): Identity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()
        val ecPub = kp.public as ECPublicKey
        val rawPub = ByteArray(65)
        rawPub[0] = 0x04
        System.arraycopy(toFixed32(ecPub.w.affineX), 0, rawPub, 1, 32)
        System.arraycopy(toFixed32(ecPub.w.affineY), 0, rawPub, 33, 32)

        val hash = MessageDigest.getInstance("SHA-256").digest(rawPub)
        val sb = StringBuilder(6)
        for (i in 0 until 6) {
            sb.append(ALPHABET[(hash[i].toInt() and 0xFF) % ALPHABET.length])
        }
        return Identity(
            userId = sb.toString(),
            pubKeyB64 = Base64.encodeToString(rawPub, Base64.NO_WRAP),
            privPkcs8B64 = Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP),
            privateKey = kp.private
        )
    }

    fun importPublicKeyB64(b64: String): PublicKey {
        val raw = Base64.decode(b64, Base64.DEFAULT)
        require(raw.size == 65 && raw[0] == 0x04.toByte()) { "Invalid P-256 public key" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val params: ECParameterSpec = (kpg.generateKeyPair().public as ECPublicKey).params
        val spec = ECPublicKeySpec(ECPoint(x, y), params)
        return KeyFactory.getInstance("EC").generatePublic(spec)
    }

    fun importPrivateKeyB64(pkcs8B64: String): PrivateKey {
        val bytes = Base64.decode(pkcs8B64, Base64.DEFAULT)
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(bytes))
    }

    // Matches Web Crypto ECDH + HKDF-SHA256(salt="meeragram-ecdh:$roomId", info="aes-256-gcm")
    fun deriveEcdhSharedKey(myPriv: PrivateKey, peerPub: PublicKey, roomId: String): SecretKey {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(myPriv)
        ka.doPhase(peerPub, true)
        val shared = ka.generateSecret()

        // HKDF-Extract
        val salt = "meeragram-ecdh:$roomId".toByteArray(Charsets.UTF_8)
        val macExtract = Mac.getInstance("HmacSHA256")
        macExtract.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = macExtract.doFinal(shared)

        // HKDF-Expand (1 block = 32 bytes for AES-256)
        val macExpand = Mac.getInstance("HmacSHA256")
        macExpand.init(SecretKeySpec(prk, "HmacSHA256"))
        macExpand.update("aes-256-gcm".toByteArray(Charsets.UTF_8))
        macExpand.update(0x01.toByte())
        val okm = macExpand.doFinal()
        return SecretKeySpec(okm, "AES")
    }

    fun deriveWrapKey(passphrase: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 100_000, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { rng.nextBytes(it) }

    private fun buildAad(roomId: String, sender: String): ByteArray {
        val s = if (sender.length > 24) sender.substring(0, 24) else sender
        return "$roomId:$s".toByteArray(Charsets.UTF_8)
    }

    fun encryptPayload(key: SecretKey, plainBytes: ByteArray, roomId: String, sender: String): ByteArray {
        val iv = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(buildAad(roomId, sender))
        return iv + cipher.doFinal(plainBytes)
    }

    fun decryptPayload(key: SecretKey, encryptedBytes: ByteArray, roomId: String, sender: String): ByteArray {
        require(encryptedBytes.size >= 28) { "Encrypted payload too short" }
        val iv = encryptedBytes.copyOfRange(0, 12)
        val cipherBytes = encryptedBytes.copyOfRange(12, encryptedBytes.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(buildAad(roomId, sender))
        return cipher.doFinal(cipherBytes)
    }
}

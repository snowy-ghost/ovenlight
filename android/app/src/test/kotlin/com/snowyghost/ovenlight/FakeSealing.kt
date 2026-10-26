package com.snowyghost.ovenlight

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The Go core's sealing, stood in for on the JVM, where its library doesn't load: a manifest is
 * sealed as its recipient's public key followed by its JSON, and opens only with that key's
 * private half. A body opens as the core opens one, AES-256-GCM after its 12-byte nonce, and a
 * starter as the core does too (HKDF-SHA256 names and keys, an Ed25519 signature before its
 * JSON), so the connector's sealed body and starter open here. android/core's tests hold the real
 * code to the vectors.
 */
internal class FakeSealing : Sealing {
    override fun newPushKey(): ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)

    override fun publicKey(privateKey: ByteArray): ByteArray = sha256("public".toByteArray() + privateKey)

    override fun slotName(publicKey: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(sha256("ovenlight slot v1".toByteArray() + publicKey).copyOf(16))

    /** As a manifest is sealed here, in standard base64, as the relay carries a notification. */
    override fun openPush(privateKey: ByteArray, sealed: String): ByteArray {
        val raw = Base64.getDecoder().decode(sealed)
        val key = publicKey(privateKey)
        if (raw.size <= key.size || !raw.copyOf(key.size).contentEquals(key)) throw GeneralSecurityException("sealed to another key")
        return raw.copyOfRange(key.size, raw.size)
    }

    /** [plain] sealed as a notification for [privateKey]'s public half. */
    fun sealPush(plain: String, privateKey: ByteArray): String = sealPush(publicKey(privateKey), plain.toByteArray())

    override fun sealPush(publicKey: ByteArray, plain: ByteArray): String = Base64.getEncoder().encodeToString(publicKey + plain)

    override fun openManifest(privateKey: ByteArray, sealed: ByteArray): ByteArray {
        if (sealed.size <= 32 || !sealed.copyOf(32).contentEquals(publicKey(privateKey))) throw GeneralSecurityException("sealed to another key")
        return sealed.copyOfRange(32, sealed.size)
    }

    override fun openBody(key: ByteArray, sealed: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding")
        .apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 0, 12)) }.doFinal(sealed, 12, sealed.size - 12)

    override fun starterName(keyHash: ByteArray, host: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(hkdf(keyHash, "ovenlight starter id v1" + host.lowercase(), 16))

    override fun starterKey(keyHash: ByteArray, host: String): ByteArray = hkdf(keyHash, "ovenlight starter key v1" + host.lowercase(), 32)

    override fun openStarter(key: ByteArray, signingKey: ByteArray, sealed: ByteArray): ByteArray {
        val plain = openBody(key, sealed)
        if (plain.size <= 64) throw GeneralSecurityException("no signature")
        // An Ed25519 public key as X.509 wraps it.
        val spki = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) + signingKey
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki)))
        verifier.update(plain, 64, plain.size - 64)
        if (!verifier.verify(plain.copyOf(64))) throw GeneralSecurityException("not signed by that key")
        return plain.copyOfRange(64, plain.size)
    }

    /** HKDF-SHA256 with no salt, for outputs up to one block. */
    private fun hkdf(secret: ByteArray, info: String, size: Int): ByteArray {
        fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
        val pseudorandom = hmac(ByteArray(32), secret)
        return hmac(pseudorandom, info.toByteArray() + 1.toByte()).copyOf(size)
    }

    /** [plain] sealed to [privateKey]'s public half. */
    fun seal(plain: ByteArray, privateKey: ByteArray): ByteArray = publicKey(privateKey) + plain

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
}

package com.snowyghost.ovenlight

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The Go core's sealing, stood in for on the JVM, where its library doesn't load: a manifest is
 * sealed as its recipient's public key followed by its JSON, and opens only with that key's
 * private half. A body opens as the core opens one, AES-256-GCM after its 12-byte nonce, so the
 * connector's sealed body opens here too. android/core's tests hold the real code to the vectors.
 */
internal class FakeSealing : Sealing {
    override fun newPushKey(): ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)

    override fun publicKey(privateKey: ByteArray): ByteArray = sha256("public".toByteArray() + privateKey)

    override fun slotName(publicKey: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(sha256("ovenlight slot v1".toByteArray() + publicKey).copyOf(16))

    override fun openManifest(privateKey: ByteArray, sealed: ByteArray): ByteArray {
        if (sealed.size <= 32 || !sealed.copyOf(32).contentEquals(publicKey(privateKey))) throw GeneralSecurityException("sealed to another key")
        return sealed.copyOfRange(32, sealed.size)
    }

    override fun openBody(key: ByteArray, sealed: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding")
        .apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 0, 12)) }.doFinal(sealed, 12, sealed.size - 12)

    /** [plain] sealed to [privateKey]'s public half. */
    fun seal(plain: ByteArray, privateKey: ByteArray): ByteArray = publicKey(privateKey) + plain

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
}

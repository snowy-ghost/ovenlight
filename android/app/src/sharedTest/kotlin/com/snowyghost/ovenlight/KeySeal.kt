package com.snowyghost.ovenlight

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A seal under a key in memory, for the JVM tests, where there's no Android Keystore. */
open class KeySeal(@Volatile private var key: SecretKey) : CopySeal {
    override fun seal(plain: ByteArray, name: String): ByteArray {
        val nonce = ByteArray(CopySeal.NONCE).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance(CopySeal.TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(CopySeal.TAG_BITS, nonce)) }
        return CopySeal.sealed(cipher, plain, name)
    }

    override fun open(sealed: ByteArray, name: String): ByteArray =
        CopySeal.opened({ Cipher.getInstance(CopySeal.TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, it) } }, sealed, name)

    override val isLocked: Boolean get() = false

    override fun newKey() {
        key = generated()
    }

    companion object {
        private fun generated(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        fun random(): KeySeal = KeySeal(generated())
    }
}

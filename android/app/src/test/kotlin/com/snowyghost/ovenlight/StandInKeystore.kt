package com.snowyghost.ovenlight

import android.security.keystore.KeyGenParameterSpec
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * A stand-in for Android Keystore, which Robolectric lacks, while it's open: its AES keys by
 * alias, and the spec each was made with.
 */
@Suppress("DEPRECATION") // Android's API has only the constructor with a Double version.
internal class StandInKeystore : Provider("AndroidKeyStore", 1.0, "keeps keys by alias, and the spec each is made with"), AutoCloseable {
    val byAlias = mutableMapOf<String, SecretKey>()
    val specs = mutableListOf<KeyGenParameterSpec>()

    /** How many times a key was looked for by its alias. */
    var aliasLooks = 0

    init {
        putService(object : Service(this, "KeyGenerator", "AES", "", null, null) {
            override fun newInstance(constructorParameter: Any?) = object : KeyGeneratorSpi() {
                override fun engineInit(random: SecureRandom?) {}

                override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
                    specs += params as KeyGenParameterSpec
                }

                override fun engineInit(keysize: Int, random: SecureRandom?) {}

                override fun engineGenerateKey(): SecretKey =
                    SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES").also { byAlias[specs.last().keystoreAlias] = it }
            }
        })
        putService(object : Service(this, "KeyStore", "AndroidKeyStore", "", null, null) {
            override fun newInstance(constructorParameter: Any?) = object : KeyStoreSpi() {
                override fun engineLoad(stream: InputStream?, password: CharArray?) {}

                override fun engineGetKey(alias: String, password: CharArray?): Key? = byAlias[alias]

                override fun engineDeleteEntry(alias: String) {
                    byAlias.remove(alias)
                }

                override fun engineContainsAlias(alias: String) = (alias in byAlias).also { aliasLooks++ }

                override fun engineIsKeyEntry(alias: String) = alias in byAlias

                override fun engineAliases(): Enumeration<String> = Collections.enumeration(byAlias.keys)

                override fun engineSize() = byAlias.size

                // Certificates, and saving: the seal uses neither.
                override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null

                override fun engineGetCertificate(alias: String): Certificate? = null

                override fun engineGetCreationDate(alias: String): Date? = null

                override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) = throw UnsupportedOperationException()

                override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<out Certificate>?) = throw UnsupportedOperationException()

                override fun engineSetCertificateEntry(alias: String, cert: Certificate) = throw UnsupportedOperationException()

                override fun engineIsCertificateEntry(alias: String) = false

                override fun engineGetCertificateAlias(cert: Certificate): String? = null

                override fun engineStore(stream: OutputStream?, password: CharArray?) = throw UnsupportedOperationException()
            }
        })
        Security.addProvider(this)
    }

    override fun close() {
        Security.removeProvider(name)
    }
}

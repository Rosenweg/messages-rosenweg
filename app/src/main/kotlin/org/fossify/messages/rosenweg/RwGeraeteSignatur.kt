package org.fossify.messages.rosenweg

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * Signaturschluessel (ECDSA P-256, AndroidKeyStore, nicht exportierbar) je Geraet. Beweist dem Server beim
 * Bestaetigen einer Verlaufsanfrage, dass dieses Geraet wirklich das Geraet ist (Server-Nonce wird signiert).
 * Der oeffentliche Teil wird bei der Geraeteregistrierung hinterlegt (set-once). Beim Abmelden geloescht
 * (RosenwegAbmeldung: Alias-Praefix rw_sig_).
 */
object RwGeraeteSignatur {
    private const val KEYSTORE = "AndroidKeyStore"
    const val PRAEFIX = "rw_sig_"

    private fun ks() = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    private fun alias(geraeteId: String) = PRAEFIX + geraeteId

    @Synchronized
    private fun paar(geraeteId: String): Pair<PrivateKey, ECPublicKey> {
        val k = ks()
        if (!k.containsAlias(alias(geraeteId))) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
            kpg.initialize(
                KeyGenParameterSpec.Builder(alias(geraeteId), KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
            )
            kpg.generateKeyPair()
        }
        val priv = k.getKey(alias(geraeteId), null) as PrivateKey
        val pub = k.getCertificate(alias(geraeteId)).publicKey as ECPublicKey
        return priv to pub
    }

    /** Oeffentlicher Schluessel roh (65 Byte, 0x04…) in Base64 */
    fun oeffentlichRoh(geraeteId: String): String = RwKrypto.b64(RwKrypto.roh(paar(geraeteId).second))

    /** ECDSA/SHA-256-Signatur (DER) in Base64 */
    fun signiere(geraeteId: String, text: String): String {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(paar(geraeteId).first)
        sig.update(text.toByteArray(Charsets.UTF_8))
        return RwKrypto.b64(sig.sign())
    }
}

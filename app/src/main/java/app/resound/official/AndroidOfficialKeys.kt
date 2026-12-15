package app.resound.official

import android.content.Context
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.*
import java.security.spec.ECGenParameterSpec

internal const val LEGACY_ALIAS = "resound-official-sign-v1"
internal const val OFFICIAL_PREFIX = "resound-official-sign-v2-"
internal fun isOfficialAlias(alias: String) = alias == LEGACY_ALIAS || alias.startsWith(OFFICIAL_PREFIX)

internal interface OfficialKeys {
    fun aliases(): List<String>
    fun read(alias: String): KeyPair?
    val strongBox: Boolean
    fun contains(alias: String): Boolean
    fun generate(alias: String, challenge: ByteArray?, strongBox: Boolean): KeyPair
    fun chain(alias: String): List<ByteArray>
    fun delete(alias: String)
}

internal class AndroidOfficialKeys(private val context: Context) : OfficialKeys {
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun aliases() = store.aliases().toList().filter(::isOfficialAlias)

    override fun read(alias: String): KeyPair? {
        val keys = store
        if (!keys.containsAlias(alias)) return null
        val public = checkNotNull(keys.getCertificate(alias)).publicKey
        val private = keys.getKey(alias, null) as PrivateKey? ?: return null
        return KeyPair(public, private)
    }

    override fun chain(alias: String) = store.getCertificateChain(alias).orEmpty().map { it.encoded }

    override fun delete(alias: String) = store.deleteEntry(alias)

    override val strongBox get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
    override fun contains(alias: String) = store.containsAlias(alias)

    override fun generate(alias: String, challenge: ByteArray?, strongBox: Boolean): KeyPair {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setIsStrongBoxBacked(strongBox)
        if (challenge != null) spec.setAttestationChallenge(challenge)
        val generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore")
        generator.initialize(spec.build())
        return generator.generateKeyPair()
    }
}

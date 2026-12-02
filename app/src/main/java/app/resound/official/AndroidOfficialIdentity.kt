package app.resound.official

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.json.*
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.util.Base64

internal class AndroidOfficialIdentity(private val context: Context) : OfficialIdentity {
    private val prefs = context.getSharedPreferences("official-device", Context.MODE_PRIVATE)
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val random = SecureRandom()
    private val alias = "resound-official-sign-v1"
    private fun keyFingerprint() = store.getCertificate(alias)?.publicKey?.encoded?.let { sha256(it).toHexString() }
    override fun registeredId() = prefs.getString("id", null)?.takeIf {
        val fingerprint = keyFingerprint()
        fingerprint != null && fingerprint == prefs.getString("fingerprint", null)
    }
    override fun remember(deviceId: String) {
        check(prefs.edit().putString("id", deviceId).putString("fingerprint", requireNotNull(keyFingerprint())).commit())
    }
    override fun nonce(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))
    override fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    override fun sign(bytes: ByteArray): String = Signature.getInstance("SHA256withECDSA").run {
        initSign(store.getKey(alias, null) as PrivateKey)
        update(bytes)
        Base64.getEncoder().encodeToString(sign())
    }

    private fun generate(challenge: ByteArray?, strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setIsStrongBoxBacked(strongBox)
        if (challenge != null) spec.setAttestationChallenge(challenge)
        KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply { initialize(spec.build()) }.generateKeyPair()
    }

    fun anonymousInstallId(): String {
        val androidId = requireNotNull(Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID))
        return sha256(("app.resound:official:v1:" + androidId).encodeToByteArray()).toHexString()
    }

    override fun registration(challenge: String): JsonObject {
        val bytes = Base64.getDecoder().decode(challenge)
        require(bytes.size == 32)
        // 还没注册成功时，每次都用本次挑战码重新生成密钥：否则上次注册中途断网，证书里留的是旧挑战码，
        // 服务端会判成“无证明”，这台手机就永远领不到体验点数。已注册成功的密钥不动。
        if (registeredId() == null && store.containsAlias(alias)) store.deleteEntry(alias)
        if (!store.containsAlias(alias)) {
            val strongBox = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
            val attested = strongBox && runCatching { generate(bytes, true) }.isSuccess
            if (!attested && runCatching { generate(bytes, false) }.isFailure) generate(null, false)
        }
        val keys = store
        val encoder = Base64.getEncoder()
        val certificates = try { keys.getCertificateChain(alias).orEmpty() }
        catch (_: KeyStoreException) { emptyArray() }
        return buildJsonObject {
            put("challenge", challenge)
            put("publicKey", encoder.encodeToString(keys.getCertificate(alias).publicKey.encoded))
            put("androidIdHash", anonymousInstallId())
            putJsonArray("attestationChain") {
                certificates.forEach { add(encoder.encodeToString(it.encoded)) }
            }
        }
    }
}

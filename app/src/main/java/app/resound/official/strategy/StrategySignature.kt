package app.resound.official.strategy

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.util.PublicKeyFactory
import java.util.Base64

internal class StrategySignature(spki: String) {
    private val key = if (spki.isEmpty()) null else runCatching {
        PublicKeyFactory.createKey(Base64.getDecoder().decode(spki)) as Ed25519PublicKeyParameters
    }.getOrNull()

    val configured get() = key != null

    fun verify(raw: ByteArray, signature: String): Boolean = runCatching {
        val bytes = Base64.getDecoder().decode(signature)
        require(bytes.size == 64)
        Ed25519Signer().run {
            init(false, requireNotNull(key))
            update(raw, 0, raw.size)
            verifySignature(bytes)
        }
    }.getOrDefault(false)
}

package app.resound.official

import android.content.SharedPreferences
import app.resound.diagnostics.IdentityStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import java.security.*
import java.util.Base64
import java.util.UUID

internal class AndroidOfficialIdentity(
    private val prefs: SharedPreferences,
    private val keys: OfficialKeys,
    private val androidId: () -> String?,
    private val report: (IdentityStatus) -> Unit,
) : OfficialIdentity {
    private val random = SecureRandom()
    private val encoder = Base64.getEncoder()
    override fun nonce(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))
    override fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    override val registered get() = prefs.contains("id")

    fun anonymousInstallId(): String? {
        val id = runCatching { androidId()?.trim() }.getOrNull() ?: return null
        if (id.all { it == '0' } || id.equals("9774d56d682e549c", ignoreCase = true)) return null
        return sha256(("app.resound:official:v1:" + id).encodeToByteArray()).toHexString()
    }

    private suspend fun <T> access(block: () -> T): T {
        repeat(3) { attempt ->
            try { return block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (attempt < 2) delay(50L shl attempt)
            }
        }
        report(IdentityStatus.ReadFailed)
        throw OfficialException(OfficialError.IdentityUnavailable)
    }

    private inner class Key(val alias: String, val pair: KeyPair) {
        val fingerprint = sha256(pair.public.encoded).toHexString()
        val publicKey = encoder.encodeToString(pair.public.encoded)
        suspend fun sign(bytes: ByteArray): String = access {
            Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private)
                update(bytes)
                encoder.encodeToString(sign())
            }
        }
    }

    // SharedPreferences 即使 commit 返回 false 也已经改了内存。恢复原快照，不能把未落盘的 id 当作正式记录。
    private fun commit(edit: SharedPreferences.Editor.() -> Unit) {
        val before = prefs.all
        if (prefs.edit().apply(edit).commit()) return
        val restore = prefs.edit().clear()
        before.forEach { (name, value) -> restore.putString(name, value as String) }
        restore.commit()
        throw OfficialException(OfficialError.IdentityUnavailable)
    }

    private fun confirm(key: Key, id: String, recovered: Boolean): OfficialDevice {
        commit {
            putString("id", id)
            putString("alias", key.alias)
            putString("fingerprint", key.fingerprint)
            remove("pendingChallenge")
        }
        report(if (recovered) IdentityStatus.Recovered else IdentityStatus.Normal)
        return OfficialDevice(id, key::sign)
    }

    private fun archive(alias: String, id: String?, fingerprint: String?, pending: String?) {
        val record = buildJsonObject {
            put("id", id)
            put("fingerprint", fingerprint)
            put("pendingChallenge", pending)
        }
        commit {
            putString("archive:$alias", record.toString())
            remove("alias")
            remove("id")
            remove("fingerprint")
            remove("pendingChallenge")
        }
    }

    override suspend fun resolve(registrar: OfficialRegistrar, startNew: Boolean): OfficialDevice {
        val id = prefs.getString("id", null)
        val pending = prefs.getString("pendingChallenge", null)
        val fingerprint = prefs.getString("fingerprint", null)
        val alias = prefs.getString("alias", null) ?: LEGACY_ALIAS
        var obsolete: Key? = null
        if (id != null || pending != null) {
            val key = access { keys.read(alias) }?.let { Key(alias, it) }
            if (key == null || key.fingerprint != fingerprint) {
                report(IdentityStatus.Missing)
                if (!startNew) throw OfficialException(OfficialError.IdentityLost)
                archive(alias, id, fingerprint, pending)
                registrar.onArchived()
            } else if (id != null) {
                report(IdentityStatus.Normal)
                return OfficialDevice(id, key::sign)
            } else {
                report(IdentityStatus.Pending)
                registrar.resume(key.publicKey, pending, key::sign)?.let { return confirm(key, it, true) }
                obsolete = key
            }
        } else {
            // 包括旧版固定别名、生成后尚未来得及写盘的密钥，以及偏好文件丢失的情形。
            for (candidate in access { keys.aliases() }) {
                if (prefs.contains("archive:$candidate")) continue
                val pair = access { checkNotNull(keys.read(candidate)) }
                val key = Key(candidate, pair)
                report(IdentityStatus.Pending)
                registrar.resume(key.publicKey, null, key::sign)?.let { return confirm(key, it, true) }
                obsolete = key
            }
        }
        return register(registrar, obsolete)
    }

    // 保留原有硬件能力降级顺序。生成失败即使留下条目，下一档也使用独立别名。
    private suspend fun generate(challenge: ByteArray): Key {
        suspend fun attempt(bytes: ByteArray?, strongBox: Boolean): Key? {
            val alias = OFFICIAL_PREFIX + UUID.randomUUID()
            if (access { keys.contains(alias) }) throw OfficialException(OfficialError.IdentityUnavailable)
            val pair = try { keys.generate(alias, bytes, strongBox) }
            catch (_: GeneralSecurityException) { return null }
            catch (_: ProviderException) { return null }
            return Key(alias, pair)
        }
        if (keys.strongBox) attempt(challenge, true)?.let { return it }
        return attempt(challenge, false) ?: attempt(null, false)
            ?: throw OfficialException(OfficialError.IdentityUnavailable)
    }

    private suspend fun register(registrar: OfficialRegistrar, obsolete: Key?): OfficialDevice {
        val challenge = registrar.challenge()
        val bytes = Base64.getDecoder().decode(challenge)
        require(bytes.size == 32)
        val key = generate(bytes)
        val alias = key.alias
        val certificates = access { keys.chain(alias) }
        val body = buildJsonObject {
            put("challenge", challenge)
            put("publicKey", key.publicKey)
            anonymousInstallId()?.let { put("androidIdHash", it) }
            putJsonArray("attestationChain") { certificates.forEach { add(encoder.encodeToString(it)) } }
        }
        commit {
            putString("alias", alias)
            putString("fingerprint", key.fingerprint)
            putString("pendingChallenge", challenge)
        }
        report(IdentityStatus.Pending)
        val device = confirm(key, registrar.register(body), false)
        // 清理仅限本轮明确作废且仍匹配的旧密钥。清理失败不影响已写盘的新身份。
        if (obsolete != null && obsolete.alias != alias && isOfficialAlias(obsolete.alias)) {
            runCatching {
                val old = keys.read(obsolete.alias)
                if (old != null && old.public.encoded.contentEquals(obsolete.pair.public.encoded)) keys.delete(obsolete.alias)
            }
        }
        return device
    }
}

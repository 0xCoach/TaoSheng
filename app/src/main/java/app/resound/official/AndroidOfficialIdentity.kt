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
    override val recovery: AndroidRecoveryStore,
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

    /**
     * 密钥不存在返回 null，密钥库抛错则上报可重试。
     * 用户主动重开时，一直读不出或签不了名的密钥也算不可用，否则永远走不出“稍后重试”。这里只判断，不删除。
     */
    private suspend fun load(alias: String, startNew: Boolean): Key? {
        if (!startNew) return access { keys.read(alias) }?.let { Key(alias, it) }
        return try {
            access { keys.read(alias) }?.let { Key(alias, it) }?.also { it.sign(CHECK_BYTES) }
        } catch (e: OfficialException) {
            if (e.error != OfficialError.IdentityUnavailable) throw e
            null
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
        recovery.refresh()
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
            val key = if (id != null && id == registrar.replacedDeviceId) null else load(alias, startNew)
            if (key == null || key.fingerprint != fingerprint) {
                report(IdentityStatus.Missing)
                // 只有待确认记录时，这个身份从没用过，不会有余额，缺钥可以直接重新注册。
                if (!startNew && id != null) throw OfficialException(OfficialError.IdentityLost)
                archive(alias, id, fingerprint, pending)
                recovery.refresh()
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
                val key = load(candidate, startNew)
                if (key == null) {
                    if (startNew) continue
                    report(IdentityStatus.ReadFailed)
                    throw OfficialException(OfficialError.IdentityUnavailable)
                }
                report(IdentityStatus.Pending)
                registrar.resume(key.publicKey, null, key::sign)?.let { return confirm(key, it, true) }
                obsolete = key
            }
        }
        return register(registrar, obsolete)
    }

    private companion object {
        /** 仅用于本机检查密钥能否签名，不会发出，也与请求、找回的签名文本不同 */
        val CHECK_BYTES = "app.resound:official:check:v1".encodeToByteArray()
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

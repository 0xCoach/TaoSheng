package app.resound.official

import android.content.Context
import android.content.SharedPreferences
import app.resound.backup.PreferenceBackupPolicy
import app.resound.diagnostics.FailureNotes
import app.resound.digest.SecretStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal interface RecoveryOwner {
    val recovery: AndroidRecoveryStore
}

internal fun Context.recoveryStore() =
    (applicationContext as? RecoveryOwner)?.recovery ?: AndroidRecoveryStore(this)

/** 两个密文与归属一次提交。身份文件只读，禁止将其中的设备信息带入备份。 */
class AndroidRecoveryStore internal constructor(
    context: Context,
    private val secrets: SecretStore = SecretStore(context, PreferenceBackupPolicy.RECOVERY, "resound-recovery-aes-v1"),
) : RecoveryStore {
    private val prefs = context.getSharedPreferences(PreferenceBackupPolicy.RECOVERY, 0)
    private val identity = context.getSharedPreferences("official-device", 0)
    private val device get() = identity.getString("id", null)
    private val owner get() = prefs.getString(OWNER, null)
    private val state = MutableStateFlow(SavedRecovery())
    override val saved = state.asStateFlow()

    init { refresh() }

    private fun commit(edit: SharedPreferences.Editor.() -> Unit) {
        check(prefs.edit().apply(edit).commit()) { "恢复码保存失败" }
    }

    private fun read(slot: String): String? = try {
        secrets.read(slot).ifEmpty { null }
    } catch (_: Exception) {
        FailureNotes.note("official/recovery-read")
        null
    }

    // 主动重开时可能在归档完成和新注册之间退出。以持久归档和所属编号判断，重启后也能接续。
    @Synchronized
    internal fun refresh() {
        val id = owner
        val active = device
        if (id != null && id != active) {
            val archived = identity.all.any { (name, value) ->
                name.startsWith("archive:") && value is String &&
                    runCatching { JSONObject(value).optString("id") == id }.getOrDefault(false)
            }
            if (archived || active != null) {
                val previous = prefs.getString(CURRENT, null)
                try {
                    commit {
                        if (archived && previous != null) putString(FOUND, previous)
                        remove(OWNER)
                        remove(CURRENT)
                    }
                } catch (_: Exception) { FailureNotes.note("official/recovery-detach") }
            }
        }
        val current = if (active != null && active == owner) read(CURRENT) else null
        state.value = SavedRecovery(current, read(FOUND)?.takeUnless { same(it, current) })
    }

    @Synchronized
    internal fun forBackup(): String? {
        refresh()
        return state.value.run { current ?: found }
    }

    @Synchronized
    internal fun found(code: String) {
        refresh()
        if (same(state.value.current, code) || same(state.value.found, code)) return
        commit { putString(FOUND, secrets.encrypt(code)) }
        refresh()
    }

    @Synchronized
    override fun dismiss() {
        commit { remove(FOUND) }
        refresh()
    }

    @Synchronized
    override fun moved(device: String) {
        if (owner != device) return
        try { commit { remove(OWNER); remove(CURRENT) } }
        catch (_: Exception) { FailureNotes.note("official/recovery-moved") }
        refresh()
    }

    @Synchronized
    override fun begin(device: String, input: String?): RecoveryStore.Attempt {
        check(device == this.device)
        val old = prefs.getString(CURRENT, null).takeIf { owner == device }
        val found = prefs.getString(FOUND, null)
        val retry = input != null && same(read(FOUND), input)
        // 记住输入码只为断网后省得重输，密钥库加密不了时不该挡住转入。
        val typed = if (input == null || retry) null else try { secrets.encrypt(input) } catch (_: Exception) {
            FailureNotes.note("official/recovery-encrypt")
            null
        }
        // 明确被拒才可放回旧密文。断网、取消、杀进程均不执行放回。
        try {
            commit {
                putString(OWNER, device)
                remove(CURRENT)
                if (typed != null) putString(FOUND, typed)
            }
        } catch (_: Exception) {
            // commit 失败也可能已改内存。请求尚未发出，恢复原值。
            prefs.edit().putString(CURRENT, old).putString(FOUND, found).commit()
            throw OfficialException(OfficialError.Unknown)
        }
        refresh()
        return object : RecoveryStore.Attempt {
            override fun rejected(error: OfficialError) {
                val invalid = error == OfficialError.RecoveryInvalid
                val keepOld = error != OfficialError.WalletMoved
                finish(if (keepOld) old else null, if (retry && invalid) null else found)
            }

            override fun succeeded(code: String) {
                // 加密失败也要消费已经用过的输入码，且不能把已成功的操作报成失败。
                val encrypted = try { secrets.encrypt(code) } catch (_: Exception) {
                    FailureNotes.note("official/recovery-encrypt")
                    null
                }
                finish(encrypted, if (retry) null else found)
            }

            private fun finish(current: String?, previousFound: String?) = synchronized(this@AndroidRecoveryStore) {
                if (device != owner || device != this@AndroidRecoveryStore.device) return@synchronized
                try {
                    commit {
                        putString(CURRENT, current)
                        if (input != null) putString(FOUND, previousFound)
                    }
                } catch (_: Exception) {
                    FailureNotes.note("official/recovery-save")
                    // 不把未落盘的新码显示成已保存。发送前的磁盘状态已不含旧码。
                    prefs.edit().remove(CURRENT).commit()
                }
                refresh()
            }
        }
    }

    private fun same(a: String?, b: String?) = a != null && b != null &&
        (a == b || RecoveryCodeFile.parse(a)?.let { it == RecoveryCodeFile.parse(b) } == true)

    private companion object {
        const val OWNER = "owner"
        const val CURRENT = "current"
        const val FOUND = "found"
    }
}

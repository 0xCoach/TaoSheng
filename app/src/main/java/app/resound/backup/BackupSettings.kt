package app.resound.backup

import android.content.Context
import app.resound.digest.SecretStore
import app.resound.official.RecoveryCodeFile
import app.resound.official.recoveryStore
import app.resound.backup.PreferenceBackupPolicy.RECOVERY_GROUP
import app.resound.backup.PreferenceBackupPolicy.RECOVERY_KEY
import app.resound.diagnostics.FailureNotes
import app.resound.transcribe.migratePlayback
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 密钥容器必须解密后导出，绝不能复制绑定旧手机 Keystore 的密文 XML。 */
internal object BackupSettings {
    val prefs = PreferenceBackupPolicy.settings.keys
    val stores = mapOf("digest-secrets" to "resound-llm-aes-v1", "push-secrets" to "resound-push-aes-v1",
        "backup-secrets" to "resound-backup-aes-v1", "transcribe" to "resound-asr-aes-v1",
        "transcribe-header-secrets" to "resound-asr-headers-aes-v1", "location-secrets" to "resound-location-aes-v1",
        "backup-encryption-secrets" to "resound-backup-passphrase-v1")
    private val asrKeys = PreferenceBackupPolicy.asrKeys
    // 默认本机密钥容器有明确键空间；显式注入的读写端口仍保留既有通用键空间约定。
    private class LocalSecretReader(private val context: Context) : (String, String) -> String {
        override fun invoke(store: String, key: String) = SecretStore(context, store, stores.getValue(store)).read(key)
    }
    private class LocalSecretWriter(private val context: Context) : (String, String, String) -> Unit {
        override fun invoke(store: String, key: String, value: String) = SecretStore(context, store, stores.getValue(store)).write(key, value)
    }
    internal fun setting(store: String, key: String): Boolean = PreferenceBackupPolicy.setting(store, key)
    private fun value(store: String, key: String, value: Any?): Any? {
        if (value !is String) return value
        return try { PreferenceBackupPolicy.stringValue(store, key, value) }
        catch (failure: Exception) {
            FailureNotes.record("backup/structured-preference", failure)
            // JSON 解析器异常可能夹带字段内容，不能把它带进既有备份诊断。
            throw BackupFailure("备份设置结构损坏，请修复设备或监听目录设置后重试")
        }
    }

    internal fun values(context: Context, name: String): Map<String, Any?> =
        context.getSharedPreferences(name, 0).all.filterKeys { setting(name, it) }.mapValues { (key, v) -> value(name, key, v) }

    private fun isPlaybackChoice(store: String, key: String) =
        store == "transcribe" && (key == "playbackMode" || key.startsWith("playbackApp."))

    internal fun writeLegacyPreferences(context: Context, name: String, target: File) {
        target.parentFile!!.mkdirs()
        target.outputStream().use { output ->
            val xml = android.util.Xml.newSerializer()
            xml.setOutput(output, "UTF-8"); xml.startDocument("UTF-8", true); xml.startTag(null, "map")
            values(context, name).toSortedMap().forEach { (key, value) ->
                val tag = when (value) {
                    is Boolean -> "boolean"; is Int -> "int"; is Long -> "long"; is Float -> "float"
                    is Set<*> -> "set"; else -> "string"
                }
                xml.startTag(null, tag).attribute(null, "name", key)
                when (value) {
                    is String -> xml.text(value)
                    is Set<*> -> value.map { it as String }.sorted().forEach {
                        xml.startTag(null, "string").text(it).endTag(null, "string")
                    }
                    else -> xml.attribute(null, "value", value.toString())
                }
                xml.endTag(null, tag)
            }
            xml.endTag(null, "map"); xml.endDocument(); xml.flush()
        }
    }

    fun capture(context: Context, target: File, read: (String, String) -> String = LocalSecretReader(context)) {
        val settings = JSONObject()
        prefs.sorted().forEach { name ->
            val entries = JSONObject()
            values(context, name).toSortedMap().forEach { (key, value) ->
                val type = when (value) { is Boolean -> "boolean"; is Int -> "int"; is Long -> "long"; is Float -> "float"; is Set<*> -> "set"; else -> "string" }
                val item = JSONObject().put("type", type).put("value", if (value is Set<*>) JSONArray(value.sortedBy { it.toString() }) else value)
                if (isPlaybackChoice(name, key)) {
                    // 旧版读取 value 时直接 valueOf；它能识别的默认档和新版选择一起备份。
                    val known = if (key == "playbackMode") setOf("Digest", "Transcribe", "Skip")
                        else setOf("Default", "Digest", "Transcribe", "Skip", "NotPlayback")
                    if (value !in known) {
                        item.put("type", "string").put("value", if (key == "playbackMode") "Digest" else "Default")
                        if (value == "NoRecord") item.put("playbackChoice", value)
                    }
                }
                entries.put(key, item)
            }
            settings.put(name, entries)
        }
        File(target, "settings.json").writeText(DayVolumeRows.canonical(settings))
        val secrets = JSONObject()
        stores.forEach { (name, _) ->
            val entries = JSONObject()
            context.getSharedPreferences(name, 0).all.keys.filter {
                (name != "transcribe" || it in asrKeys) && (read !is LocalSecretReader || PreferenceBackupPolicy.secret(name, it))
            }.sorted().forEach { key ->
                // 读取失败中止本次备份，不把不完整的密钥集合冒充完整备份。
                val plain = try { read(name, key) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (caught: Exception) {
                    FailureNotes.record("backup/credential-read", caught)
                    throw BackupFailure("密钥读取失败，备份未完成；请检查密钥或重新保存后重试")
                }
                entries.put(key, plain)
            }
            secrets.put(name, entries)
        }
        recoveryForBackup(context)?.let { secrets.getJSONObject(RECOVERY_GROUP).put(RECOVERY_KEY, it) }
        File(target, "secrets.json").writeText(DayVolumeRows.canonical(secrets))
    }
    fun recoveryForBackup(context: Context): String? = try {
        context.recoveryStore().forBackup()
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) {
        FailureNotes.note("backup/recovery-read")
        null
    }

    // JSON 解析错误可能包含密钥文件原文，不能把原异常交给备份日志。
    fun secrets(text: String): JSONObject = try { JSONObject(text) }
    catch (_: Exception) { throw BackupFailure("备份密钥文件损坏") }

    fun recoveryCode(secrets: JSONObject): String? =
        (secrets.optJSONObject(RECOVERY_GROUP)?.opt(RECOVERY_KEY) as? String)?.let(RecoveryCodeFile::parse)

    fun validate(settings: JSONObject, secrets: JSONObject) {
        settings.keys().forEach { name ->
            require(name in prefs || name in PreferenceBackupPolicy.excluded)
            settings.getJSONObject(name).keys().forEach { key ->
                val item = settings.getJSONObject(name).getJSONObject(key)
                require(item.getString("type") in setOf("boolean", "int", "long", "float", "set", "string"))
                item.get("value")
            }
        }
        secrets.keys().forEach { name ->
            require(name in stores)
            secrets.getJSONObject(name).keys().forEach { key ->
                require(name != "transcribe" || key in asrKeys)
                secrets.getJSONObject(name).getString(key)
            }
        }
    }
    fun apply(context: Context, source: File, write: (String, String, String) -> Unit = LocalSecretWriter(context)) {
        val settings = JSONObject(File(source, "settings.json").readText())
        val secrets = secrets(File(source, "secrets.json").readText())
        validate(settings, secrets)
        settings.keys().forEach { name ->
            if (name !in prefs) return@forEach
            val edit = context.getSharedPreferences(name, 0).edit()
            val entries = settings.getJSONObject(name)
            if (name == "transcribe" && !entries.has("playbackMode")) {
                val skip = entries.optJSONObject("skipPlayback")?.opt("value") as? Boolean
                val digest = entries.optJSONObject("includePlaybackDigest")?.opt("value") as? Boolean
                if (skip != null || digest != null) edit.putString("playbackMode", migratePlayback(skip, digest).name)
            }
            if (name == "backup" && !entries.has("cloud")) edit.putString("cloud", CloudKind.Nutstore.name)
            // 老备份只记录树 URI，不能误沿用当前手机的下载目录选择。
            if (name == "backup" && entries.has("localTree") && !entries.has("localDownloads")) edit.putBoolean("localDownloads", false)
            entries.keys().forEach keyLoop@ { key ->
                if (!setting(name, key)) return@keyLoop
                val item = entries.getJSONObject(key)
                when (item.getString("type")) {
                    "boolean" -> edit.putBoolean(key, item.getBoolean("value"))
                    "int" -> edit.putInt(key, item.getInt("value"))
                    "long" -> edit.putLong(key, item.getLong("value"))
                    "float" -> edit.putFloat(key, item.getDouble("value").toFloat())
                    "set" -> { val a = item.getJSONArray("value"); edit.putStringSet(key, (0 until a.length()).map { a.getString(it) }.toSet()) }
                    "string" -> {
                        val text = if (isPlaybackChoice(name, key)) item.optString("playbackChoice", item.getString("value"))
                            else item.getString("value")
                        edit.putString(key, value(name, key, text) as String)
                    }
                }
            }
            check(edit.commit())
        }
        secrets.keys().forEach { name ->
            val entries = secrets.getJSONObject(name)
            entries.keys().forEach secret@ { key ->
                if (name == RECOVERY_GROUP && key == RECOVERY_KEY) return@secret
                if (write !is LocalSecretWriter || PreferenceBackupPolicy.secret(name, key)) write(name, key, entries.getString(key))
            }
        }
        recoveryCode(secrets)?.let { context.recoveryStore().found(it) }
    }
}

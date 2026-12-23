package app.resound.link

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class LocalLinks(
    val keys: Map<String, LinkKeys> = emptyMap(),
    val links: List<AgentLink> = emptyList(),
    val removed: Set<String> = emptySet(),
    val off: Set<LinkShare> = LinkShare.offByDefault,
    val dismissed: Map<String, Long> = emptyMap(),
    val completed: Map<String, Set<String>> = emptyMap(),
    val opening: LinkOpening? = null,
    val range: LinkRange = LinkRange(),
)

internal fun LinkRange.json(): JSONObject = JSONObject().put("span", span.name).put("since", since?.toString())
internal fun linkRange(json: JSONObject?): LinkRange = runCatching {
    val span = LinkSpan.valueOf(json!!.getString("span"))
    LinkRange(span, if (span == LinkSpan.Since) java.time.LocalDate.parse(json.getString("since")) else null)
}.getOrDefault(LinkRange())

internal fun LinkOpening.json(): JSONObject = JSONObject().put("until", until).put("latest", latest).put("link", linkId)
/** 有效期内应用重启不用再问一次；过期、指向已断开的连接都不恢复 */
internal fun restorable(json: JSONObject?, links: List<AgentLink>, now: Long): LinkOpening? {
    val until = json?.optLong("until") ?: return null
    val id = json.optString("link").ifEmpty { null }
    if (until !in now + 1..now + 120 * MINUTE || links.none { id == null || it.id == id }) return null
    return LinkOpening(until, json.optLong("latest").coerceIn(until, now + 120 * MINUTE), id)
}

/** 全部状态（包括两把钥匙）由设备密钥封装，放在 noBackupFilesDir。提示词和配对码不落盘。 */
internal class LinkVault(path: File) {
    private val file = AtomicFile(path)
    private val key by lazy {
        val alias = "resound-link-wrap-v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    fun read(): LocalLinks {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return LocalLinks()
        val bytes = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        val json = JSONObject(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
        val keys = mutableMapOf<String, LinkKeys>()
        val links = mutableListOf<AgentLink>()
        val completed = mutableMapOf<String, Set<String>>()
        val dismissed = mutableMapOf<String, Long>()
        val rows = json.getJSONArray("keys")
        repeat(rows.length()) {
            val row = rows.getJSONObject(it)
            val id = row.getString("id")
            keys[id] = LinkKeys(row.getString("enc").hexToByteArray(), row.getString("mac").hexToByteArray())
            if (row.has("name")) links.add(AgentLink(id, row.getString("name"), row.getLong("at"),
                row.optLong("until").takeIf { it > 0 }, row.optLong("read").takeIf { it > 0 }))
            dismissed[id] = row.optLong("dismissed")
            completed[id] = row.getJSONArray("done").strings()
        }
        return LocalLinks(keys, links, json.getJSONArray("removed").strings(),
            json.getJSONArray("off").strings().mapTo(mutableSetOf(), LinkShare::valueOf), dismissed, completed,
            restorable(json.optJSONObject("opening"), links, System.currentTimeMillis()), linkRange(json.optJSONObject("range")))
    }

    private fun JSONArray.strings() = (0 until length()).mapTo(mutableSetOf(), ::getString)

    fun write(local: LocalLinks) {
        val rows = JSONArray()
        for ((id, keys) in local.keys) {
            val row = JSONObject().put("id", id).put("enc", keys.encryption.toHexString()).put("mac", keys.authentication.toHexString())
                .put("dismissed", local.dismissed[id]).put("done", JSONArray(local.completed[id].orEmpty()))
            local.links.find { it.id == id }?.let {
                row.put("name", it.name).put("at", it.connectedAt).put("read", it.lastReadAt).put("until", it.syncedUntil)
            }
            rows.put(row)
        }
        val payload = JSONObject().put("keys", rows).put("removed", JSONArray(local.removed))
            .put("off", JSONArray(local.off.map { it.name })).put("opening", local.opening?.json()).put("range", local.range.json()).toString().toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val output = file.startWrite()
        try {
            output.write(cipher.iv)
            output.write(cipher.doFinal(payload))
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }
}

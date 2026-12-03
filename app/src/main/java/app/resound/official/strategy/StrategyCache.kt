package app.resound.official.strategy

import app.resound.official.StrategyValues
import app.resound.official.StrategyVersion
import app.resound.official.StrategyResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.time.Instant

/** 正文连同签发其指纹的清单一起留存，重启、换公钥时历史版本也须重新验证。 */
internal class StrategyCache(
    private val verify: (ByteArray, String) -> Boolean,
    private val installation: () -> String,
    private val compatible: (Metadata) -> Boolean,
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val get: suspend (path: String, etag: String?) -> StrategyResponse,
) {
    private data class Manifest(val envelope: JsonObject, val number: Long, val kill: Boolean, val modules: JsonObject) {
        val etag get() = envelope["etag"]?.jsonPrimitive?.contentOrNull
    }
    private data class Body(val disk: JsonObject, val meta: Metadata, val values: StrategyValues)
    private data class Cache(val manifest: Manifest? = null, val bodies: Map<String, List<Body>> = emptyMap())

    private val lock = Mutex()
    @Volatile private var cache = restore()
    val manifestVersion get() = cache.manifest?.number ?: 0

    private fun manifest(bytes: ByteArray, signature: String, etag: String?): Manifest {
        require(verify(bytes, signature))
        val raw = bytes.decodeToString(throwOnInvalidSequence = true)
        val envelope = buildJsonObject {
            put("raw", raw)
            put("signature", signature)
            etag?.let { put("etag", it) }
        }
        val json = Json.parseToJsonElement(raw).jsonObject
        val number = json.getValue("manifestVersion").jsonPrimitive
        val kill = json.getValue("killSwitch").jsonPrimitive
        require(!number.isString && number.long > 0 && !kill.isString)
        Instant.parse(json.string("issuedAt"))
        return Manifest(envelope, number.long, kill.boolean, json.getValue("modules").jsonObject)
    }

    private fun restoreManifest(envelope: JsonObject) = manifest(envelope.string("raw").encodeToByteArray(),
        envelope.string("signature"), envelope["etag"]?.jsonPrimitive?.contentOrNull)

    private fun restore(): Cache = runCatching {
        val disk = Json.parseToJsonElement(load() ?: return Cache()).jsonObject
        val current = restoreManifest(disk.getValue("manifest").jsonObject)
        val proofs = mutableMapOf(current.envelope to current)
        val bodies = disk.getValue("bodies").jsonObject.filterKeys { it in strategyModules }.mapValues { (module, rows) ->
            rows.jsonArray.take(2).mapNotNull { row -> runCatching {
                val obj = row.jsonObject
                val envelope = obj.getValue("proof").jsonObject
                val proof = proofs.getOrPut(envelope) { restoreManifest(envelope) }
                val entry = proof.modules.getValue(module).jsonObject
                val meta = Metadata.parse(if (obj.string("arm") == "rollout") entry else entry.getValue("fallback").jsonObject)
                Body(obj, meta, validateBody(module, meta, obj.string("raw").encodeToByteArray()))
            }.getOrNull() }
        }
        Cache(current, bodies)
    }.getOrDefault(Cache())

    private fun publish(next: Cache) {
        if (next == cache) return
        val disk = buildJsonObject {
            put("manifest", requireNotNull(next.manifest).envelope)
            put("bodies", buildJsonObject {
                next.bodies.forEach { (module, rows) -> put(module, JsonArray(rows.map { it.disk })) }
            })
        }
        save(disk.toString())
        cache = next
    }

    private fun selections(manifest: Manifest): Map<String, Selection> {
        if (manifest.kill) return emptyMap()
        val id = installation()
        return manifest.modules.filterKeys { it in strategyModules }.mapValues { (_, entry) ->
            select(entry.jsonObject, id)
        }
    }

    fun ownerRecognitionEnabled(): Boolean {
        val snapshot = cache
        if (snapshot.manifest?.kill == true) return false
        return active(snapshot)["voiceprint"]?.overrides?.switches?.get("improveOwner")?.booleanOrNull ?: true
    }

    fun active(): Map<String, StrategyVersion> = active(cache)

    private fun active(snapshot: Cache): Map<String, StrategyVersion> {
        val current = snapshot.manifest ?: return emptyMap()
        return selections(current).mapValues { (module, choice) ->
            val usable = snapshot.bodies[module].orEmpty().filter { compatible(it.meta) }
            val body = usable.find { it.meta == choice.target } ?: usable.firstOrNull {
                choice.group == "rollout" && it.meta.version != choice.target?.version
            }
            StrategyVersion(body?.meta?.version ?: "builtin", choice.group, body?.values ?: StrategyValues())
        }
    }

    suspend fun refresh() = lock.withLock {
        val old = cache.manifest
        val response = get("/v1/strategy/manifest", old?.etag)
        val current = when (response.status) {
            304 -> requireNotNull(old).also { require(it.etag != null && it.etag == response.etag) }
            200 -> manifest(response.bytes, requireNotNull(response.signature), response.etag).also {
                require(old == null || it.number > old.number ||
                    (it.number == old.number && it.envelope["raw"] == old.envelope["raw"]))
            }
            else -> error("策略清单 HTTP ${response.status}")
        }
        val selected = selections(current)
        // 先提交清单：撤回和总开关立即对新任务生效。304 也会补拉上次未完成的模块。
        publish(Cache(current, cache.bodies.filterKeys { it in current.modules }))
        for ((module, choice) in selected) {
            val meta = choice.target ?: continue
            if (!compatible(meta)) continue
            val rows = cache.bodies[module].orEmpty()
            val cached = rows.find { it.meta == meta }
            val body = cached ?: try {
                val reply = get("/v1/strategy/modules/$module/${meta.version}", null)
                require(reply.status == 200)
                val values = validateBody(module, meta, reply.bytes)
                Body(buildJsonObject {
                    put("proof", current.envelope)
                    put("arm", choice.group)
                    put("raw", reply.bytes.decodeToString())
                }, meta, values)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { continue }
            publish(cache.copy(bodies = cache.bodies + (module to (listOf(body) + rows.filter { it.meta != meta }).take(2))))
        }
    }
}

package app.resound.official

import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class OfficialConfig(val api: String, val minVersionCode: Int, val switches: Map<String, Boolean>, val notices: List<Notice>) {
    companion object {
        fun direct(api: String) = OfficialConfig(api.trimEnd('/'), 0,
            (OfficialPurpose.all.map { it.wire } + "purchase").associateWith { true }, emptyList())
    }
}

data class SignedConfig(val bytes: ByteArray, val signature: ByteArray)

class OfficialDiscovery(
    private val sources: List<String>,
    private val fetch: suspend (String) -> SignedConfig,
    private val verify: (ByteArray, ByteArray) -> Boolean,
    private val cached: () -> SignedConfig?,
    private val save: (SignedConfig) -> Unit,
    private val direct: OfficialConfig?,
) {
    private val lock = Mutex()
    private var current = direct

    private fun parse(file: SignedConfig): OfficialConfig {
        require(verify(file.bytes, file.signature))
        val root = Json.parseToJsonElement(file.bytes.decodeToString()).jsonObject
        val url = Url(root.text("api"))
        require(url.protocol == URLProtocol.HTTPS && url.host.isNotBlank() && url.user == null &&
            url.password == null && url.parameters.isEmpty() && url.fragment.isEmpty())
        val switches = root.getValue("switches").jsonObject
        return OfficialConfig(url.toString().trimEnd('/'), root.getValue("minVersionCode").jsonPrimitive.int,
            OfficialPurpose.all.associate { purpose ->
                purpose.wire to (switches[purpose.wire] ?: switches.getValue(purpose.group.wire)).jsonPrimitive.boolean
            } + ("purchase" to switches.getValue("purchase").jsonPrimitive.boolean), root.notices())
    }

    suspend fun resolve(refresh: Boolean = false): OfficialConfig = lock.withLock {
        direct?.let { return it }
        if (!refresh) current?.let { return it }
        for (source in sources) {
            try {
                val file = fetch(source)
                val config = parse(file)
                save(file)
                current = config
                return config
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* 尝试下一处托管 */ }
        }
        current ?: runCatching { cached()?.let(::parse) }.getOrNull()?.also { current = it }
            ?: throw OfficialException(OfficialError.Network)
    }
}

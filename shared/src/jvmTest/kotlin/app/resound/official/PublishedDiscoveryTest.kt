package app.resound.official

import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** scripts/publish_official_service.py 生成的发现文件，App 能验签并解析出地址 */
class PublishedDiscoveryTest {
    private fun root() = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "official-service").isDirectory || File(it, "settings.gradle.kts").isFile }

    @Test fun generatedFileVerifiesAndParses() = runBlocking {
        val dir = File(root(), "official-service")
        assumeTrue(File(dir, "official-service.json").isFile)
        val bytes = File(dir, "official-service.json").readBytes()
        val sig = File(dir, "official-service.json.sig").readBytes()
        val hex = File(root(), "app/src/main/assets/device-cards-public-key.hex").readText().trim()
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
        val verify = { b: ByteArray, s: ByteArray -> Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(b); verify(s) } }
        val config = OfficialDiscovery(listOf("ms"), { SignedConfig(bytes, sig) }, verify, { null }, {}, null).resolve()
        assertEquals("https://api.taosheng.app", config.api)
        assertEquals(true, config.switches["digest"])
    }
}

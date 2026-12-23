package app.resound.link

import kotlinx.coroutines.ensureActive
import java.io.*
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

private val random = SecureRandom()
internal fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
internal fun newLinkId(): String = buildString {
    val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
    var bits = 0
    var pending = 0
    for (b in randomBytes(16)) {
        pending = (pending shl 8) or (b.toInt() and 255)
        bits += 8
        while (bits >= 5) {
            bits -= 5
            append(alphabet[(pending ushr bits) and 31])
        }
    }
    append(alphabet[(pending shl (5 - bits)) and 31])
}

internal class LinkKeys(val encryption: ByteArray, val authentication: ByteArray) {
    private fun mac() = Mac.getInstance("HmacSHA256").apply {
        init(SecretKeySpec(authentication, "HmacSHA256"))
    }

    fun pack(kind: String, from: String, hash: ByteArray): String =
        mac().doFinal("pack$kind$from".toByteArray() + hash).copyOf(16).toHexString()

    fun iv(id: String) = mac().doFinal("iv$id".toByteArray()).copyOf(16)

    fun encrypt(out: OutputStream, iv: ByteArray, write: (OutputStream) -> Unit) {
        val tag = mac()
        val signed = object : OutputStream() {
            override fun write(b: Int) { out.write(b); tag.update(b.toByte()) }
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                tag.update(b, off, len)
            }
        }
        signed.write(iv)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(encryption, "AES"), IvParameterSpec(iv))
        }
        CipherOutputStream(signed, cipher).use(write)
        out.write(tag.doFinal())
    }
}

/** 逐项写入，不依赖文件系统、默认排序或当前时钟。 */
internal class LinkZip(private val zip: ZipOutputStream) {
    private var last = ""
    suspend fun entry(path: String, body: suspend (Writer) -> Unit) {
        coroutineContext.ensureActive()
        require(path > last)
        last = path
        zip.putNextEntry(ZipEntry(path).apply { time = 0L })
        val writer = zip.bufferedWriter()
        body(writer)
        writer.flush()
        zip.closeEntry()
    }
    suspend fun text(path: String, text: String) = entry(path) { it.write(text) }
}

internal data class SealedPack(val id: String, val file: File)

/** 编号依赖 ZIP 末尾才确定的散列。暂存流使用一次性内存密钥，第二遍只读压缩流，绝不重查可变数据。 */
internal suspend fun sealPack(
    dir: File, keys: LinkKeys, kind: String, from: String, render: suspend LinkZip.() -> Unit,
): SealedPack {
    val context = coroutineContext
    val staging = File(dir, "zip.part")
    val target = File(dir, "pack.part")
    val secret = SecretKeySpec(randomBytes(32), "AES")
    val nonce = IvParameterSpec(randomBytes(16))
    fun scratch(mode: Int) = Cipher.getInstance("AES/CTR/NoPadding").apply { init(mode, secret, nonce) }
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        staging.outputStream().buffered().use { file ->
            val encrypted = CipherOutputStream(file, scratch(Cipher.ENCRYPT_MODE))
            ZipOutputStream(DigestOutputStream(encrypted, digest).buffered()).use { LinkZip(it).render() }
        }
        val hash = digest.digest()
        val id = keys.pack(kind, from, hash)
        val decode = scratch(Cipher.DECRYPT_MODE)
        target.outputStream().buffered().use { file ->
            keys.encrypt(file, keys.iv(id)) { out ->
                staging.inputStream().use { input ->
                    val buffer = ByteArray(32768)
                    fun emit(bytes: ByteArray?) {
                        if (bytes == null) return
                        digest.update(bytes)
                        out.write(bytes)
                    }
                    while (true) {
                        context.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        emit(decode.update(buffer, 0, n))
                    }
                    emit(decode.doFinal())
                }
            }
        }
        check(hash.contentEquals(digest.digest()))
        val file = File(dir, id)
        if (!target.renameTo(file)) throw LinkException(LinkError.StorageFull)
        return SealedPack(id, file)
    } catch (e: IOException) {
        throw LinkException(LinkError.StorageFull)
    } finally {
        staging.delete()
        target.delete()
    }
}

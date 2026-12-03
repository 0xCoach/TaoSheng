package app.resound.push

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as DocumentColumns
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** SAF 操作通过小接口隔离，可用内存存储验证读回/失败，不访问用户文件夹。 */
internal interface FolderDocuments {
    fun directories(path: String)
    fun write(path: String): OutputStream
    fun size(path: String): Long?
    fun read(path: String): InputStream?
    fun delete(path: String)
    fun rename(from: String, to: String)
}
internal class SafFolderDocuments(private val context: Context, tree: String) : FolderDocuments {
    private val uri = Uri.parse(tree)
    private fun root(): DocumentFile {
        check(context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission })
        return checkNotNull(DocumentFile.fromTreeUri(context, uri)).also { check(it.exists() && it.isDirectory && it.canWrite()) }
    }
    private class Node(val uri: Uri, val directory: Boolean, val size: Long?)
    /** DocumentFile.findFile 对每个文件各查一次名字，文件一多就很慢，还会吞掉查询错误；这里一次查询找到，区分缺文件与权限/存储失败。 */
    private fun child(directory: Uri, name: String): Node? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(directory, DocumentsContract.getDocumentId(directory))
        val cursor = context.contentResolver.query(children, arrayOf(DocumentColumns.COLUMN_DOCUMENT_ID, DocumentColumns.COLUMN_DISPLAY_NAME,
            DocumentColumns.COLUMN_MIME_TYPE, DocumentColumns.COLUMN_SIZE), null, null, null) ?: error("无法查询文件夹")
        return cursor.use {
            while (it.moveToNext()) if (it.getString(1) == name) return@use Node(DocumentsContract.buildDocumentUriUsingTree(directory, it.getString(0)),
                it.getString(2) == DocumentColumns.MIME_TYPE_DIR, if (it.isNull(3)) null else it.getLong(3))
            null
        }
    }
    private fun create(directory: Uri, type: String, name: String): Uri =
        checkNotNull(DocumentsContract.createDocument(context.contentResolver, directory, type, name))
    private fun parent(path: String, create: Boolean): Pair<Uri?, String> {
        val parts = path.split('/')
        require(parts.none { it.isBlank() || it == "." || it == ".." || '\\' in it })
        var directory = root().uri
        for (part in parts.dropLast(1)) {
            val found = child(directory, part)
            check(found == null || found.directory)
            directory = found?.uri ?: if (create) create(directory, DocumentColumns.MIME_TYPE_DIR, part) else return null to parts.last()
        }
        return directory to parts.last()
    }
    private fun file(path: String): Node? {
        val (directory, name) = parent(path, false)
        return directory?.let { child(it, name) }?.also { check(!it.directory) }
    }
    override fun directories(path: String) { parent(if (path.isBlank()) "_" else "$path/_", true) }
    override fun write(path: String): OutputStream {
        val (directory, name) = parent(path, true)
        val found = child(directory!!, name)
        check(found?.directory != true)
        return checkNotNull(context.contentResolver.openOutputStream(found?.uri ?: create(directory, "application/octet-stream", name), "wt"))
    }
    override fun read(path: String): InputStream? = file(path)?.let { checkNotNull(context.contentResolver.openInputStream(it.uri)) }
    override fun size(path: String): Long? = file(path)?.let { node -> checkNotNull(node.size).also { check(it >= 0) } }
    override fun delete(path: String) { file(path)?.let { check(DocumentsContract.deleteDocument(context.contentResolver, it.uri)) } }
    override fun rename(from: String, to: String) {
        require(from.substringBeforeLast('/', "") == to.substringBeforeLast('/', ""))
        val source = checkNotNull(file(from))
        val target = to.substringAfterLast('/')
        // 重名时系统会自动改成别的名字，要核对最终文件名。
        val renamed = DocumentsContract.renameDocument(context.contentResolver, source.uri, target) ?: source.uri
        check(DocumentFile.fromSingleUri(context, renamed)?.name == target)
    }
}
internal class LocalFolderStorage(private val docs: FolderDocuments) : FolderStorage {
    constructor(context: Context, tree: String) : this(SafFolderDocuments(context, tree))
    private fun <T> available(block: () -> T): T = try { block() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { throw PushFailure("文件夹不可用，请重新选择") }
    override fun directories(path: String) = available { docs.directories(path) }
    override fun delete(path: String) = available { docs.delete(path) }
    override fun put(path: String, content: String, state: PushSyncState) = text(path, content)
    /** 保存通道时先确认能写、能读回、能删，不等正式同步。 */
    fun probe() { text(PROBE, "ok"); delete(PROBE) }
    fun size(path: String): Long? = available { docs.size(path) }
    fun audio(path: String, file: File, checkActive: () -> Unit = {}) = writeVerified(path, { file.inputStream() }, checkActive)
    fun text(path: String, content: String) = writeVerified(path, { content.byteInputStream(Charsets.UTF_8) })
    private fun writeVerified(path: String, source: () -> InputStream, checkActive: () -> Unit = {}) = available {
        val part = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" } + ".${path.substringAfterLast('/')}.part"
        val expected = MessageDigest.getInstance("SHA-256")
        source().use { input -> docs.write(part).use { out ->
            val buffer = ByteArray(65536)
            while (true) { checkActive(); val n = input.read(buffer); if (n < 0) break; expected.update(buffer, 0, n); out.write(buffer, 0, n) }
        } }
        val actual = MessageDigest.getInstance("SHA-256")
        checkNotNull(docs.read(part)).use { input ->
            val buffer = ByteArray(65536)
            while (true) { checkActive(); val n = input.read(buffer); if (n < 0) break; actual.update(buffer, 0, n) }
        }
        check(expected.digest().contentEquals(actual.digest()))
        checkActive(); docs.delete(path); docs.rename(part, path)
    }
    fun send(format: PushFormat, message: PushMessage) = available {
        val daily = message.memory
        val date = daily?.getString("date") ?: java.time.Instant.ofEpochMilli(message.at).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
        val path = if (daily == null) "推送记录/$date.md" else "$date.md"
        val text = daily?.getString("markdown") ?: (docs.read(path)?.bufferedReader()?.use { it.readText() }.orEmpty().trimEnd() +
            "\n\n## ${app.resound.OutputTime().moment(message.at)} ${message.title}\n\n${message.rendered(format)}\n")
        text(path, text)
    }
    private companion object { const val PROBE = "taosheng-check.txt" }
}

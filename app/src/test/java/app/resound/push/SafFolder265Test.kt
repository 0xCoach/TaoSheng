package app.resound.push

import android.app.Application
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

/** 用真实 DocumentsProvider 走一遍手机文件夹的读写；不代替设备上的系统提供方。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class SafFolder265Test {
    @Test fun writesOverwritesAndCleansThroughDocumentsProvider() {
        val context = RuntimeEnvironment.getApplication()
        val root = File(context.cacheDir, "saf265").apply { deleteRecursively(); mkdirs() }
        val provider = TreeProvider(root)
        provider.attachInfo(context, ProviderInfo().apply {
            authority = "saf265"; exported = true; grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"; writePermission = "android.permission.MANAGE_DOCUMENTS"
        })
        ShadowContentResolver.registerProviderInternal("saf265", Forward(provider).apply { attachInfo(context, ProviderInfo().apply { authority = "saf265" }) })
        val tree = DocumentsContract.buildTreeDocumentUri("saf265", "root")
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(tree, flags)

        // 模拟环境不记 URI 授权，只放行这一项检查
        val granted = object : android.content.ContextWrapper(context) {
            override fun checkCallingOrSelfUriPermission(uri: android.net.Uri, modeFlags: Int) = android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        val store = LocalFolderStorage(granted, tree.toString())
        store.probe()
        assertEquals(0, root.listFiles()!!.size)
        store.text("daily/2026-12/a.md", "旧")
        store.text("daily/2026-12/a.md", "新内容")
        assertEquals("新内容", File(root, "daily/2026-12/a.md").readText())
        assertEquals(listOf("a.md"), File(root, "daily/2026-12").list()!!.toList())
        assertEquals("新内容".toByteArray().size.toLong(), store.size("daily/2026-12/a.md"))
        assertNull(store.size("daily/2027-01/a.md"))
        store.delete("daily/2026-12/a.md")
        assertNull(store.size("daily/2026-12/a.md"))
    }
}

/** 模拟环境只会调用旧的五参数 query，而 DocumentsProvider 只支持新的，这里转一下 */
private class Forward(private val to: DocumentsProvider) : android.content.ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? =
        to.query(uri, projection, null as android.os.Bundle?, null)
    override fun call(method: String, arg: String?, extras: android.os.Bundle?) = to.call(method, arg, extras)
    override fun openFile(uri: android.net.Uri, mode: String) = to.openFile(uri, mode)
    override fun getType(uri: android.net.Uri) = to.getType(uri)
    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?) = null
    override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: android.net.Uri, selection: String?, args: Array<out String>?) = 0
}

private class TreeProvider(private val root: File) : DocumentsProvider() {
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS)
    private fun file(id: String) = if (id == "root") root else File(root, id.removePrefix("root/"))
    private fun id(file: File) = if (file == root) "root" else "root/" + file.relativeTo(root).path
    private fun rows(projection: Array<out String>?, files: List<File>): Cursor = MatrixCursor(projection ?: columns).apply {
        for (f in files) {
            val row = newRow()
            row.add(Document.COLUMN_DOCUMENT_ID, id(f)); row.add(Document.COLUMN_DISPLAY_NAME, f.name)
            row.add(Document.COLUMN_MIME_TYPE, if (f.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream")
            row.add(Document.COLUMN_SIZE, f.length())
            row.add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE or Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME)
        }
    }
    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(emptyArray())
    override fun queryDocument(documentId: String, projection: Array<out String>?) = rows(projection, listOf(file(documentId).also { if (!it.exists()) throw java.io.FileNotFoundException() }))
    override fun queryChildDocuments(parent: String, projection: Array<out String>?, sort: String?) = rows(projection, file(parent).listFiles()!!.toList())
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))
    override fun isChildDocument(parent: String, child: String) = child == parent || child.startsWith("$parent/")
    override fun createDocument(parent: String, mime: String, name: String): String =
        id(File(file(parent), name).also { if (mime == Document.MIME_TYPE_DIR) it.mkdir() else it.createNewFile() })
    override fun deleteDocument(documentId: String) { check(file(documentId).delete()) }
    override fun renameDocument(documentId: String, name: String): String {
        val from = file(documentId); val to = File(from.parentFile, name)
        check(!to.exists() && from.renameTo(to)); return id(to)
    }
}

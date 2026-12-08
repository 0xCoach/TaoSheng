package app.resound.backup

import app.resound.testing.takeRequestOrFail
import okhttp3.Credentials
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.io.IOException

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [29], manifest = org.robolectric.annotation.Config.NONE, application = android.app.Application::class)
class WebDavClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: WebDavClient
    @Before fun setup() {
        webDavPause = {}
        server = MockWebServer(); server.start()
        client = WebDavClient(BackupConfig(server.url("/dav/").toString()), "回响", "me@example.com", "private-password")
    }
    @After fun close() { server.shutdown() }
    private fun response(vararg names: String) = MockResponse().setResponseCode(207).setBody(
        "<d:multistatus xmlns:d='DAV:'>" + names.joinToString("") {
            "<d:response><d:href>${server.url("/dav/").newBuilder().addPathSegment(WebDavClient.FOLDER).addPathSegment(it).build().encodedPath}</d:href><d:propstat><d:prop><d:resourcetype/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        } + "</d:multistatus>")
    @Test fun parsesEncodedNamesAndIgnoresTemporaryFiles() {
        server.enqueue(response("resound-2026-10-23-0310.zip", "foreign.zip", "回响-2026-10-23-0311.zip.part"))
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(listOf("resound-2026-10-23-0310.zip"), client.list())
        val request = server.takeRequestOrFail()
        assertEquals("PROPFIND", request.method); assertEquals("1", request.getHeader("Depth"))
        assertEquals(Credentials.basic("me@example.com", "private-password"), request.getHeader("Authorization"))
    }
    /** 坚果云等服务返回的 href 写法不一：小写百分号编码、直接中文、带域名的完整地址，都要认得 */
    @Test fun acceptsHrefVariantsFromServers() {
        val encoded = server.url("/dav/").newBuilder().addPathSegment("回响备份").addPathSegment("回响-2026-10-24-1237-23965-abcdef12.zip").build().encodedPath
        fun item(href: String) = "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>10</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        server.enqueue(MockResponse().setResponseCode(404)) // 新目录尚未建立；仍须列出旧目录。
        server.enqueue(MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d='DAV:'>" +
            item(encoded.lowercase()) +
            item("/dav/回响备份/回响-2026-10-24-1238-00001-abcdef12.zip") +
            item(server.url("/dav/").toString().removeSuffix("/dav/") + "/dav/%E5%9B%9E%E5%93%8D%E5%A4%87%E4%BB%BD/%E5%9B%9E%E5%93%8D-2026-10-24-1239-00002-abcdef12.zip") +
            item("/dav/别的目录/回响-2026-10-24-1240-00003-abcdef12.zip") +
            "</d:multistatus>"))
        assertEquals(listOf("回响-2026-10-24-1237-23965-abcdef12.zip", "回响-2026-10-24-1238-00001-abcdef12.zip", "回响-2026-10-24-1239-00002-abcdef12.zip"),
            client.list())
    }

    @Test fun longListingIsLimitedByResponsesRatherThanXmlEvents() {
        val directory = "/dav/${WebDavClient.FOLDER}/objects/"
        val count = 10_001
        val xml = buildString {
            append("<d:multistatus xmlns:d='DAV:'>")
            repeat(count) { n ->
                val name = n.toString(16).padStart(64, '0') + ".bin"
                append("<d:response><d:href>$directory$name</d:href><d:propstat><d:prop>")
                append("<d:getcontentlength>4</d:getcontentlength><d:getetag>etag</d:getetag>")
                repeat(8) { append("<d:ignored>value</d:ignored>") }
                append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
            }
            append("</d:multistatus>")
        }
        server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
        assertEquals(count, client.volumes().files("objects").size)
    }
    @Test fun missingDirectoryIsCreated() {
        server.enqueue(MockResponse().setResponseCode(404)); server.enqueue(MockResponse().setResponseCode(201))
        client.ensureDirectory()
        assertEquals("PROPFIND", server.takeRequestOrFail().method); assertEquals("MKCOL", server.takeRequestOrFail().method)
    }
    @Test fun successfulMoveConsumesPartWithoutDelete() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(201)) }
        val file = File.createTempFile("backup", ".zip").apply { writeText("archive") }
        try { client.upload(file, "resound-2026-10-23-0310.zip") } finally { file.delete() }
        val put = server.takeRequestOrFail(); val move = server.takeRequestOrFail()
        assertEquals("PUT", put.method); assertEquals("archive", put.body.readUtf8()); assertTrue(put.path!!.endsWith(".part"))
        assertEquals("MOVE", move.method); assertEquals(put.path, move.path); assertEquals("F", move.getHeader("Overwrite"))
        assertTrue(move.getHeader("Destination")!!.endsWith("0310.zip"))
        assertEquals(2, server.requestCount)
    }
    @Test fun replacesDeviceManifestWhenServerRejectsOverwriteMove() {
        val dav = BackupWebDavDispatcher().apply { conflictOnOverwrite = true }
        server.dispatcher = dav
        val store = client.volumes()
        val name = "device-archives/${"a".repeat(64)}.json"
        val path = "/dav/${WebDavClient.FOLDER}/$name"
        val file = File.createTempFile("manifest", ".json")
        try {
            store.put(name, file.apply { writeText("""{"version":1}""") })
            dav.requests.clear()
            store.put(name, file.apply { writeText("""{"version":2}""") })
            val requests = dav.requests.toList()
            assertEquals(listOf("PUT", "MOVE", "HEAD", "DELETE", "MOVE"), requests.map { it.method })
            assertEquals("T", requests[1].getHeader("Overwrite"))
            assertEquals(path, requests[3].path)
            assertEquals("F", requests[4].getHeader("Overwrite"))
            assertEquals(requests[1].path, requests[4].path)
            assertEquals(file.readText(), dav.read(path).decodeToString())
            assertFalse(dav.paths().any { it.endsWith(".part") })
        } finally { file.delete() }
    }

    @Test fun failedUploadNeverDeletesFormalBackups() {
        server.enqueue(MockResponse().setResponseCode(507)); server.enqueue(MockResponse().setResponseCode(404))
        val file = File.createTempFile("backup", ".zip")
        try { client.upload(file, "resound-2026-10-23-0310.zip"); fail() }
        catch (e: BackupFailure) { assertEquals("坚果云空间不足", e.human) }
        finally { file.delete() }
        assertEquals("PUT", server.takeRequestOrFail().method)
        val delete = server.takeRequestOrFail(); assertEquals("DELETE", delete.method); assertTrue(delete.path!!.endsWith(".part"))
        assertEquals(2, server.requestCount)
    }
    @Test fun onlyOldestExcessBackupsAreDeleted() {
        server.enqueue(response(*(1..10).reversed().map { "resound-2026-10-%02d-0310.zip".format(it) }.toTypedArray()))
        repeat(3) { server.enqueue(MockResponse().setResponseCode(204)) }
        assertEquals(7, client.retain(7)); server.takeRequestOrFail()
        // 删的是最旧的 3 份；先删哪份不重要
        val deleted = (1..3).map { server.takeRequestOrFail().also { r -> assertEquals("DELETE", r.method) }.path!!.takeLast(14) }.toSet()
        assertEquals((1..3).map { "10-%02d-0310.zip".format(it) }.toSet(), deleted)
    }
    @Test fun fixedErrorsNeverExposeServerText() {
        listOf(401 to "账号或应用密码不对", 507 to "坚果云空间不足", 503 to "网盘限制了请求次数", 429 to "网盘限制了请求次数").forEach { (status, expected) ->
            // 503 短重试一次，429 直接返回。
            repeat(if (status == 503) 2 else 1) { server.enqueue(MockResponse().setResponseCode(status).setBody("secret diagnostic password")) }
            try { client.list(); fail() } catch (e: Exception) { assertEquals(expected, backupError(e).human) }
        }
        assertEquals("网络不通", backupError(IOException("private detail")).human)
        server.shutdown()
        try { client.list(); fail() } catch (e: IOException) { assertEquals("网络不通", backupError(e).human) }
    }
    @Test fun writeProbeCreatesAndRemovesTemporaryFile() {
        server.enqueue(response()); server.enqueue(MockResponse().setResponseCode(201)); server.enqueue(MockResponse().setResponseCode(204))
        client.testWrite(); server.takeRequestOrFail()
        val put = server.takeRequestOrFail(); val delete = server.takeRequestOrFail()
        assertEquals("PUT", put.method); assertEquals("DELETE", delete.method); assertEquals(put.path, delete.path)
    }
    @Test fun legacyFolderIsReadOnlyAndRecognitionIgnoresDisplayName() {
        val renamed = WebDavClient(BackupConfig(server.url("/dav/").toString()), "新名称", "test@example.com", "test")
        assertNotNull(renamed.metadata("回响-2026-10-23-0310.zip"))
        assertNotNull(renamed.metadata("resound-2026-10-23-0310.zip"))
        assertNull(renamed.metadata("新名称-2026-10-23-0310.zip"))
        val legacy = "回响-2026-10-23-0310.zip"
        try { renamed.delete(legacy); fail() } catch (_: IllegalArgumentException) { }
        val file = File.createTempFile("resound", ".zip")
        try {
            try { renamed.upload(file, legacy); fail() } catch (_: IllegalArgumentException) { }
            server.enqueue(MockResponse().setBody("legacy archive"))
            renamed.download(legacy, file)
            assertEquals("legacy archive", file.readText())
            val request = server.takeRequestOrFail()
            assertEquals("GET", request.method)
            assertEquals(listOf("dav", "回响备份", legacy), request.requestUrl!!.pathSegments)
            assertEquals(1, server.requestCount)
        } finally { file.delete() }
    }

    @Test fun combinesBothFoldersButRetentionDeletesOnlyEnglishBackups() {
        val recent = "resound-2026-10-24-0310.zip"
        val old = "resound-2026-10-22-0310.zip"
        val legacy = "回响-2026-10-23-0310.zip"
        server.enqueue(response(recent, old, legacy)) // 新目录中的错放文件不能路由到旧目录去删。
        val href = server.url("/dav/").newBuilder().addPathSegment("回响备份").addPathSegment(legacy).build().encodedPath.lowercase()
        server.enqueue(MockResponse().setResponseCode(207).setBody(
            "<d:multistatus xmlns:d='DAV:'><d:response><d:href>$href</d:href>" +
                "<d:status>HTTP/1.1 200 OK</d:status></d:response></d:multistatus>"))
        assertEquals(listOf(recent, legacy, old), client.backups().map { it.name })
        server.takeRequestOrFail(); server.takeRequestOrFail()
        server.enqueue(response(recent, old, legacy))
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals(1, client.retain(1))
        assertEquals(listOf("dav", WebDavClient.FOLDER, ""), server.takeRequestOrFail().requestUrl!!.pathSegments)
        val deleted = server.takeRequestOrFail()
        assertEquals("DELETE", deleted.method)
        assertEquals(listOf("dav", WebDavClient.FOLDER, old), deleted.requestUrl!!.pathSegments)
        assertEquals(4, server.requestCount)
    }

}

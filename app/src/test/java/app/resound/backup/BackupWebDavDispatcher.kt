package app.resound.backup

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.util.Collections
import java.util.Base64
import java.util.Locale

/** 备份仓库测试用的有状态 WebDAV；PUT/MOVE 后可列出并读回原始字节。 */
internal class BackupWebDavDispatcher : Dispatcher() {
    val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())
    @Volatile var failBackupUploads = false
    @Volatile var failDiaryUploads = false
    @Volatile var conflictOnOverwrite = false
    @Volatile var reject: (RecordedRequest) -> Boolean = { false }
    var now: () -> Long = System::currentTimeMillis
    var quota = Int.MAX_VALUE
    var listLimit = Int.MAX_VALUE
    var throttled = 0
        private set
    private val usage = mutableMapOf<String, ArrayDeque<Long>>()
    fun damage(path: String, truncate: Boolean = false) = synchronized(files) {
        val bytes = files.getValue(path)
        if (truncate) files[path] = bytes.copyOf(bytes.size / 2) else bytes[0] = bytes[0].inc()
    }
    private val files = mutableMapOf<String, ByteArray>()
    private val directories = mutableSetOf("/dav/", "/dav/${WebDavClient.FOLDER}/")

    fun read(path: String): ByteArray = synchronized(files) { files.getValue(path).clone() }
    fun paths(): Set<String> = synchronized(files) { files.keys.toSet() }
    fun seed(path: String, bytes: ByteArray) = synchronized(files) {
        var parent = path.substringBeforeLast('/')
        while (parent.isNotEmpty()) {
            directories += "$parent/"
            parent = parent.substringBeforeLast('/')
        }
        files[path] = bytes.clone()
    }
    fun remove(path: String) = synchronized(files) { files.remove(path) }

    private fun etag(bytes: ByteArray) = "\"${bytes.contentHashCode()}\""

    override fun dispatch(request: RecordedRequest): MockResponse = synchronized(files) {
        requests += request
        val url = request.requestUrl!!
        val path = url.encodedPath
        val directory = path.trimEnd('/') + "/"
        fun response(code: Int) = MockResponse().setResponseCode(code)
        val account = request.getHeader("Authorization")?.substringAfter("Basic ")?.let {
            String(Base64.getDecoder().decode(it)).substringBefore(':').lowercase(Locale.ROOT)
        }.orEmpty()
        val window = usage.getOrPut(account) { ArrayDeque() }
        val time = now()
        while (window.firstOrNull()?.let { it <= time - NutstoreRequests.WINDOW_MS } == true) window.removeFirst()
        val over = window.size >= quota
        window.addLast(time)
        if (over || reject(request)) {
            throttled++
            return@synchronized response(503)
        }
        when (request.method) {
            "PROPFIND" -> if (directory !in directories) response(404) else {
                val children = directories.filter { it != directory && it.startsWith(directory) && '/' !in it.removePrefix(directory).trimEnd('/') }
                    .sorted().map { name ->
                        "<d:response><d:href>$name</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
                            "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
                    }
                val items = files.filterKeys { it.startsWith(directory) && '/' !in it.removePrefix(directory) }.toSortedMap()
                    .map { (name, bytes) ->
                        "<d:response><d:href>$name</d:href><d:propstat><d:prop>" +
                            "<d:getcontentlength>${bytes.size}</d:getcontentlength><d:getetag>${etag(bytes)}</d:getetag><d:getlastmodified>Mon, 01 Jan 2024 00:00:00 GMT</d:getlastmodified></d:prop>" +
                            "<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
                    }
                val rows = if (request.getHeader("Depth") == "0") "" else (children + items).take(listLimit).joinToString("")
                response(207).setBody("<d:multistatus xmlns:d='DAV:'>$rows</d:multistatus>")
            }
            "MKCOL" -> response(if (directories.add(directory)) 201 else 405)
            "GET" -> files[path]?.let { response(200).setHeader("ETag", etag(it)).setBody(Buffer().write(it)) } ?: response(404)
            "HEAD" -> response(if (path in files) 200 else 404)
            "PUT" -> when {
                (failBackupUploads && WebDavClient.FOLDER in url.pathSegments) ||
                    (failDiaryUploads && WebDavClient.DIARY_FOLDER in url.pathSegments) -> response(503)
                request.getHeader("If-None-Match") != null || request.getHeader("If-Match") != null -> response(400)
                path.substringBeforeLast('/') + "/" !in directories -> response(409)
                else -> {
                    val bytes = request.body.clone().readByteArray()
                    files[path] = bytes
                    response(201).setHeader("ETag", etag(bytes))
                }
            }
            "MOVE" -> {
                val destination = request.getHeader("Destination")!!.toHttpUrl().encodedPath
                if (destination in files && (conflictOnOverwrite || request.getHeader("Overwrite") == "F")) {
                    return@synchronized response(409)
                }
                val bytes = files.remove(path)
                if (bytes == null) response(404) else { files[destination] = bytes; response(201) }
            }
            "DELETE" -> { files.remove(path); response(204) }
            else -> response(405)
        }
    }
}

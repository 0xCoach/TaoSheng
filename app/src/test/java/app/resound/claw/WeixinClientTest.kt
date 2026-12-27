package app.resound.claw

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WeixinClientTest {
    @Test fun privateReplyAndCdnUseSeparateRequests() = runBlocking {
        val paths = mutableListOf<String>()
        val client = WeixinClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath.substringAfterLast('/')
            paths.add(path)
            val buffer = Buffer()
            req.body?.writeTo(buffer)
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            val body = when (path) {
                "get_bot_qrcode" -> """{"qrcode":"code","qrcode_img_content":"https://liteapp.weixin.qq.com/test"}"""
                "get_qrcode_status" -> """{"status":"confirmed","bot_token":"mock","ilink_user_id":"self"}"""
                "getuploadurl" -> """{"upload_param":"mock-param"}"""
                "upload" -> {
                    check(req.header("Authorization") == null)
                    check(buffer.size == 16L)
                    response.header("x-encrypted-param","result")
                    ""
                }
                "sendmessage" -> {
                    check(req.header("Authorization") == "Bearer mock")
                    val msg = JSONObject(buffer.readUtf8()).getJSONObject("msg")
                    check(msg.getString("to_user_id") == "self")
                    check(msg.getString("context_token") == "thread")
                    val item = msg.getJSONArray("item_list").getJSONObject(0)
                    check(item.getInt("type") == 4)
                    check(item.getJSONObject("file_item").getString("file_name") == "test.md")
                    """{"message_id":"accepted"}"""
                }
                else -> throw java.io.IOException()
            }
            response.body(body.toResponseBody()).build()
        })
        val login = client.login { assertEquals("https://liteapp.weixin.qq.com/test",it) }
        assertFalse("sendmessage" in paths)
        var checks = 0
        client.send(login,"thread",Reply.File("test.md","demo".toByteArray())) { checks++ }
        assertEquals(3,checks)
        assertEquals(listOf("get_bot_qrcode","get_qrcode_status","getuploadurl","upload","sendmessage"),paths)
    }
}

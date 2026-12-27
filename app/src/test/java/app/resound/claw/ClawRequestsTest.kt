package app.resound.claw

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.zip.ZipInputStream

class ClawRequestsTest {
    private val today = LocalDate.of(2026,12,27)
    private var now = 1000L
    private var action = "export"
    private var classifications = 0
    private var reads = 0
    private var answers = 0
    private val router = ClawRequests({ _, _ ->
        classifications++
        """{"action":"$action","from":"2026-11-01","to":"2026-11-30"}"""
    }, { answers++; "模拟回答" }, { start,end ->
        reads++
        memoryFile(start,end) { date -> if (date.dayOfMonth % 2 == 1) "模拟记录 $date" else null }
    }, {today}, {now})

    @Test fun commandsBypassModel() = runBlocking {
        assertEquals("涛声-2026-12-27.md",(router.handle(" 最新记忆 ") as Reply.File).name)
        assertTrue(router.handle("昨日记忆") is Reply.Text)
        for (command in listOf("帮助", "使用帮助", "菜单")) {
            assertEquals(help, (router.handle(command) as Reply.Text).value)
        }
        assertTrue(help.contains(".md") && help.contains(".zip"))
        assertEquals(0,classifications)
    }
    @Test fun questionCannotExport() = runBlocking {
        action = "ask"
        assertEquals("模拟回答",(router.handle("上月做了些什么？") as Reply.Text).value)
        action = "deny"
        router.handle("删除文件")
        action = "unexpected"
        router.handle("不认识的动作")
        assertEquals(1,answers)
        assertEquals(0,reads)
    }
    private suspend fun propose(command: String = "打包上月记忆") {
        val message = (router.handle(command) as Reply.Text).value
        assertTrue("回复「确认」" in message && "确认码" !in message)
        if (command != "解除绑定") assertTrue("2026-11-01 至 2026-11-30" in message)
    }
    @Test fun singleUseExportAndZipContents() = runBlocking {
        propose()
        assertEquals(0,reads)
        val file = router.handle(" 确认 ") as Reply.File
        val names = ZipInputStream(file.bytes.inputStream()).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        assertEquals((1..30 step 2).map { "2026-11-${it.toString().padStart(2,'0')}.md" }, names)
        router.handle("确认")
        assertEquals(1,reads)
        assertEquals(1,classifications)
    }
    @Test fun expiresCancelsAndSupersedes() = runBlocking {
        propose()
        now += 300000
        router.handle("确认")
        propose()
        router.handle("确认", now - 1)
        for (other in listOf("取消", "帮助", "确认 123456")) {
            propose()
            router.handle(other)
            router.handle("确认")
        }
        assertEquals(0,reads)
        propose("解除绑定")
        assertSame(Reply.Disconnect,router.handle("确认"))
        assertTrue(router.handle("确认") is Reply.Text)
    }
    @Test fun ownerAndFreshness() {
        val m = JSONObject().put("message_type",1).put("from_user_id","owner").put("create_time_ms",now+1000)
            .put("context_token","context").put("message_id","abc")
            .put("item_list",JSONArray().put(JSONObject().put("text_item",JSONObject().put("text","测试"))))
        assertEquals("测试",incoming(m,"owner",0,now)?.text)
        assertNull(incoming(m,"other",0,now))
        assertNull(incoming(m,"owner",now+2000,now))
        assertNull(incoming(m.put("group_id","group"),"owner",0,now))
    }
    @Test fun restartDoesNotReplay() {
        val b = Binding(WeixinLogin("test.weixin.qq.com","fake","owner"),"account",123)
        assertTrue(b.accept("one"))
        b.cursor = "last"
        val restored = Binding.decode(b.encode())
        assertFalse(restored.accept("one"))
        assertTrue(restored.accept("two"))
        assertEquals("last",restored.cursor)
    }
}

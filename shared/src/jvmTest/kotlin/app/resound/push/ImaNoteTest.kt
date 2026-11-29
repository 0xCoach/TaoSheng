package app.resound.push

import org.junit.Assert.*
import org.junit.Test

/** ima 笔记：标题取自一级标题，文件头和会变的标题要去掉；凭证只进安全区 */
class ImaNoteTest {
    @Test fun noteBodyDropsFileHeaderAndChangingTitle() {
        val card = PushBodyRules.card("每日记录", "2026-11-28", "回顾、时间线", "2026年11月28日 星期六 · 讨论方案等 3 件事", 3, "本文时间为 UTC+8\n\n## 时间线\n\n### E1 · 标题")
        assertEquals("本文时间为 UTC+8\n\n## 时间线\n\n### E1 · 标题\n", PushBodyRules.noteBody(card))
        assertEquals("正文", PushBodyRules.noteBody("# 标题\n\n正文"))
        // 没有文件头时，标题后面的分隔线不能被当成文件头的结尾
        assertEquals("---\n\n分隔线后的正文", PushBodyRules.noteBody("# 标题\n\n---\n\n分隔线后的正文"))
        // 实测 ima 会把锚点当正文留下来、双链在笔记里点不了：锚点和原话链接去掉，指向事件的只留事件编号
        assertEquals("## 时间线\n\n\n### E1 · 10:00 事件\n\n- I2 · 待办 · 发报价 · 进行中 · E1\n", PushBodyRules.noteBody(
            "# 标题\n\n## 时间线\n\n<a id=\"E1\"></a>\n### E1 · 10:00 事件\n\n- I2 · 待办 · 发报价 · 进行中 · [[daily/2026-11/2026-11-28-Sat_daily-record#E1]]\n\n原话：[[transcripts/2026-11/2026-11-28-Sat_transcript.md]]"))
    }

    @Test fun imaOnlyWritesMarkdownAndKeepsCredentialsSecret() {
        assertEquals(listOf("clientId", "apiKey", "folder"), PushFieldRules.fields(PushKind.Ima).map { it.key })
        assertEquals(listOf(true, true, false), PushFieldRules.fields(PushKind.Ima).map { it.secret })
        val body = "# 标题\n正文  \n**重点**"
        assertEquals(body, PushBodyLayout.convert(PushKind.Ima, PushFormat.Markdown, body))
    }
}

package app.resound.ask

import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.data.readSql
import app.resound.net.Obj

internal fun SourceDatabase.askHistory(currentConversation: () -> Long?): AskSourceProvider {
    // 只有已保存的消息才能进入历史；空标题会话和流式中间态均不产生出处。
    val visible = """FROM ask_messages m JOIN ask_conversations c ON c.id=m.conversationId
        WHERE m.conversationId IS NOT ?1 AND m.role IN ('User','Assistant') AND trim(m.text)<>''"""
    return RecordSource(AskSourceInfo("ask_history", "问问历史", "提供已保存对话中的问题和回答摘要",
        setOf("ask_messages", "ask_conversations"), "at", "index_ask_messages_at", setOf("ask_message")), zone,
        { null }, {
            db.readSql("SELECT max(m.at) $visible", arrayOf(currentConversation())) { c ->
                if (c.step() && !c.isNull(0)) time(c.getLong(0)).take(10) else null
            }
        }) { range, accept ->
        scan("""SELECT m.id,m.at,m.role,substr(m.text,1,650),substr(c.title,1,80),c.id $visible
            AND m.at>=?2 AND m.at<?3 ORDER BY m.at DESC,m.id DESC""",
            arrayOf(currentConversation(), range.start(zone), range.end(zone))) { c ->
            val role = if (c.text(2) == "User") "提问" else "回答"
            val source = AskSource("ask_message", c.getLong(0), c.getLong(1), "$role · ${c.text(4)}", c.text(3))
            accept(Observation(source, role, fields = Obj().put("conversationId", c.getLong(5)).put("role", role)))
        }
    }
}

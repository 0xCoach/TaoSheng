package app.resound.topic

/** 按提示词给出两种固定回答：一段笔记，或整场目录（每节都归进唯一的章节）。 */
internal object NotesReplies {
    fun isOutline(system: String) = system.contains("排目录")
    fun extract(title: String = "讨论", text: String = "提交报告", line: Int = 1) =
        """{"sections":[{"title":"$title","notes":[{"head":"报告","text":"$text","lines":[$line]}]}],"decisions":[],"actions":[]}"""
    fun outline(user: String, title: String = "整场标题", todos: String = ""): String {
        val sections = Regex("(?m)^S(\\d+) ").findAll(user).map { it.groupValues[1] }.toList()
        return """{"chapters":{"1":"章节"},"assign":[${sections.joinToString(",") { """{"s":$it,"t":"","c":"章节"}""" }}],""" +
            """"highlights":{${(1..7).joinToString(",") { """"$it":{"text":"最重要的事","n":[1]}""" }}},"todos":[$todos],"title":"$title","summary":"总述"}"""
    }
}

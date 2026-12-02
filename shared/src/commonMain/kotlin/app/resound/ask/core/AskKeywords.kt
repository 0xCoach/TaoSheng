package app.resound.ask.core

internal object AskKeywords {
    private const val MAX_WORDS = 8
    private const val MAX_LENGTH = 80
    private const val HAN = """[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]"""
    private val tokens = Regex("$HAN+|[a-zA-Z0-9]+")
    private val han = Regex("$HAN+")
    private val fillers = Regex(
        "我想知道|我想问|我想|帮我|查一下|看一下|一下|说过|说了|提到|刷了|看了|" +
            "有没有|是不是|什么时候|哪一个|什么|哪些|多少|多久|几点|怎么|为何|没有",
    )
    private val standalone = setOf("我", "我们", "你", "的", "了", "都", "说", "吗", "呢", "和", "与", "或", "当天", "那天")
    private val genericPairs = setOf("什么", "怎么", "怎样", "是否", "这是", "的是", "关于", "哪种", "哪个", "问题")

    /** 精确词没有结果时，只拆模型给出的短语，保持原查询的日期和来源。 */
    fun shorter(words: List<String>): List<String> =
        words.flatMap { word -> han.findAll(word).flatMap { it.value.windowed(2).asSequence() }.toList() }
            .distinct().filterNot { it in words || it in genericPairs }.take(MAX_WORDS)

    fun from(texts: List<String>): List<String> {
        val words = texts.flatMap { text ->
            tokens.findAll(text.replace(fillers, " ")).map { it.value }.filter { it !in standalone }
                .map { it.take(MAX_LENGTH) }.toList()
        }.distinct()
        val fragments = words.filter { it.length > 4 && han.matches(it) }.map { word ->
            // 先给中间与两端名额，长句用相邻二字片段补足。
            val pairs = word.windowed(2)
            listOf(pairs[pairs.size / 2], pairs[pairs.size * 3 / 4], pairs[pairs.size / 4],
                pairs.last(), pairs.first()) + pairs
        }
        val extras = buildList {
            val longest = fragments.maxOfOrNull { it.size } ?: 0
            for (i in 0 until longest) {
                for (group in fragments) group.getOrNull(i)?.let(::add)
            }
        }
        return (words + extras).distinct().take(MAX_WORDS)
    }
}

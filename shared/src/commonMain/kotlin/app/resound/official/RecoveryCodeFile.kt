package app.resound.official

/** 与界面共用。文件中的说明文字不参与匹配，歧义时不替用户选码。 */
object RecoveryCodeFile {
    private fun pattern(digit: String) = Regex(
        "(?<![A-Za-z0-9])$digit(?:[\\s\\uFEFF-]*$digit){19}(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE,
    )

    // 用户输入按服务端规则接受 I / L / O。
    private val input = pattern("[0-9A-TV-Z]")
    // 诊断里只匹配实际写法：20 位连写，或 5 位一组、分隔一致，且含字母。放得太宽会误遮相邻的日期和编号。
    private val issued = "[0-9A-HJKMNP-TV-Z]{5}".let {
        Regex("(?<![A-Za-z0-9])(?=[0-9 -]*[A-Z])$it([ -]?)$it\\1$it\\1$it(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
    }

    fun text(code: String): String {
        val clean = requireNotNull(parse(code)) { "恢复码格式不正确" }
        return "涛声恢复码\n${clean.chunked(RecoveryCodeFormat.GROUP).joinToString("-")}\n\n" +
            "换手机或重装涛声后，用这个码把原来的额度转回本机。\n请妥善保管，不要发给任何人，包括客服。\n"
    }

    fun parse(text: String): String? = input.findAll(text).map {
        it.value.filter(Char::isLetterOrDigit).uppercase().replace('I', '1').replace('L', '1').replace('O', '0')
    }.distinct().take(2).singleOrNull()

    fun redact(text: String): String = issued.replace(text, "[恢复码已隐藏]")
}

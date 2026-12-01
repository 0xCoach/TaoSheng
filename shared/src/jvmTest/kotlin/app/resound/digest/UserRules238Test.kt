package app.resound.digest

import app.resound.digest.core.DigestPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 我的整理规则：插在待办上下文之前，空的不改指令，超长截断 */
class UserRules238Test {
    private val template = "规则正文\n\n# 待办上下文\n资料说明"

    @Test fun emptyRulesLeaveTemplateUntouched() {
        assertEquals(template, DigestPrompt.withUserRules(template, "  \n "))
    }

    @Test fun rulesGoBeforeTodoContextAsBullets() {
        val out = DigestPrompt.withUserRules(template, "• 别人说的知识不用记\n\n- 客户回电算待办 ")
        val rules = out.indexOf("# 负责人补充的整理规则")
        assertTrue(rules in 1 until out.indexOf("# 待办上下文"))
        assertTrue(out.contains("\n- 别人说的知识不用记\n- 客户回电算待办\n\n# 待办上下文"))
    }

    @Test fun customTemplateWithoutTodoSectionGetsRulesAppended() {
        val out = DigestPrompt.withUserRules("我自己的指令", "家务不算待办")
        assertTrue(out.startsWith("我自己的指令\n\n# 负责人补充的整理规则"))
        assertTrue(out.endsWith("- 家务不算待办"))
    }

    @Test fun overlongRulesAreCut() {
        val out = DigestPrompt.withUserRules(template, "长".repeat(DigestPrompt.USER_RULES_MAX + 50))
        assertEquals(DigestPrompt.USER_RULES_MAX, out.count { it == '长' })
    }

    @Test fun realTemplateHasTheAnchor() {
        val real = java.io.File("../app/src/main/assets/prompts/digest.md").readText()
        assertTrue("官方指令里要有“# 待办上下文”，否则规则会落到末尾", real.contains("# 待办上下文"))
    }
}

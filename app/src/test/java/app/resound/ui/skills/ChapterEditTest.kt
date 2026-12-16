package app.resound.ui.skills

import app.resound.skills.FieldType
import app.resound.skills.FieldValue
import org.junit.Assert.assertEquals
import org.junit.Test

/** 章节笔记在编辑框里带章节名，保存后分章和原话依据都还在。 */
class ChapterEditTest {
    private val notes = FieldValue(items = listOf("甲：一", "乙：二", "丙：三"), sections = listOf("背景", "背景", "做法"), refs = listOf(listOf(1L), listOf(2L), listOf(3L)))

    @Test fun untouchedTextComesBackTheSame() {
        val text = fieldText(FieldType.Bullets, notes)
        assertEquals("# 背景\n甲：一\n乙：二\n\n# 做法\n丙：三", text)
        assertEquals(notes, fieldValue(FieldType.Bullets, text, notes))
    }
    @Test fun editedLinesKeepTheirChapterAndOnlyLoseTheirOwnSource() {
        val saved = fieldValue(FieldType.Bullets, "# 背景\n甲：改了\n# 做法\n丙：三\n丁：新加", notes)
        assertEquals(listOf("背景", "做法", "做法"), saved.sections)
        assertEquals(listOf(emptyList(), listOf(3L), emptyList()), saved.refs)
    }
    @Test fun ordinaryListsStayPlain() {
        val plain = FieldValue(items = listOf("# 一"))
        assertEquals(plain, fieldValue(FieldType.Bullets, fieldText(FieldType.Bullets, plain), plain))
    }
}

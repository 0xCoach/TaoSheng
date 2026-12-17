package app.resound.digest.core

import app.resound.net.Arr
import app.resound.net.Obj

/** 按实际发出的模板决定协议；自定义模板和升级前已付费的待解析回复仍可重放。 */
object DigestEvidence {
    fun required(template: String) = "\"evidence\"" in template

    /** 模型自报的依据编号；整数或数字字符串都认，其余忽略。 */
    internal fun numbers(refs: Arr?): List<Long> =
        if (refs == null) emptyList() else (0 until refs.length()).mapNotNull {
            when (val value = refs.get(it)) {
                is Long -> value
                is Double -> value.takeIf { v -> v % 1.0 == 0.0 }?.toLong()
                is String -> value.trim().toLongOrNull()
                else -> null
            }
        }

    /**
     * 依据只用来排除张冠李戴：给出的编号全在本事件以外才丢弃这条陈述，部分越界（常见只差一两行）照留。
     * 模型漏写或写错格式时保留原文：自报编号本身不能证明内容真实，不该因此清空标题摘要。
     */
    internal fun supported(refs: Arr?, range: IntRange): Boolean =
        numbers(refs).let { refs -> refs.isEmpty() || refs.any { it in range.first.toLong()..range.last.toLong() } }

    internal fun named(name: String, lines: List<TranscriptLineData>, unseparated: Set<Long>): Boolean =
        lines.any { line ->
            val identified = line.segmentId !in unseparated && line.speakerName == name &&
                line.speakerTag?.startsWith("uncertain:") != true
            identified || if (name == "我") !line.voiceInputJson.isNullOrBlank() else name in line.text
        }

    internal fun points(event: Obj, refs: Arr?, range: IntRange): List<String> {
        val points = event.optJSONArray("points") ?: return emptyList()
        val aligned = refs != null && points.length() == refs.length()
        return (0 until points.length()).mapNotNull { i ->
            (points.get(i) as? String)?.trim()?.takeIf { it.isNotEmpty() && (!aligned || supported(refs!!.get(i) as? Arr, range)) }
        }
    }
}

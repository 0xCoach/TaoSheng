package app.resound.digest.core

import app.resound.net.Arr
import app.resound.net.Obj

/** 按实际发出的模板决定协议；自定义模板和升级前已付费的待解析回复仍可重放。 */
object DigestEvidence {
    fun required(template: String) = "\"evidence\"" in template

    internal fun valid(refs: Arr?, range: IntRange): Boolean =
        refs != null && refs.length() > 0 && (0 until refs.length()).all {
            val number = refs.get(it) as? Long
            number != null && number in range.first.toLong()..range.last.toLong()
        }

    internal fun named(name: String, lines: List<TranscriptLineData>, unseparated: Set<Long>): Boolean =
        lines.any { line ->
            val identified = line.segmentId !in unseparated && line.speakerName == name &&
                line.speakerTag?.startsWith("uncertain:") != true
            identified || if (name == "我") !line.voiceInputJson.isNullOrBlank() else name in line.text
        }

    internal fun points(event: Obj, refs: Arr?, range: IntRange): List<String> {
        val points = event.optJSONArray("points") ?: return emptyList()
        if (refs == null || points.length() != refs.length()) return emptyList()
        return (0 until points.length()).mapNotNull { i ->
            (points.get(i) as? String)?.trim()?.takeIf { it.isNotEmpty() && valid(refs.get(i) as? Arr, range) }
        }
    }
}

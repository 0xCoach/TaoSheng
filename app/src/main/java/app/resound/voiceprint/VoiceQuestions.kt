package app.resound.voiceprint

import app.resound.data.QuestionLine
import app.resound.data.TranscriptLineEntity
import java.time.LocalDate
import kotlin.math.abs

/** 两轮都先从不同日期各取一句，再取各天的第二句。排名只决定提问顺序。 */
internal object VoiceQuestions {
    const val BUDGET = 30
    const val RANGE = 30 * 86_400_000L

    data class Choice(val row: QuestionLine, val date: LocalDate, val uncovered: Boolean,
                      val score: Float?, val speech: Long, val text: String? = null) {
        fun measured(line: TranscriptLineEntity, observations: List<WindowedVoiceprint.Observation>,
                     templates: List<FloatArray>): Choice? {
            val voiced = observations.mapNotNull { it.feature?.takeIf { f -> f.vector != null } }
            val duration = voiced.sumOf { it.durationMillis }
            if (duration == 0L) return null
            val owner = if (templates.isEmpty()) null else voiced.sumOf {
                SpeakerIdentity.score(requireNotNull(it.vector), templates).toDouble() * it.durationMillis
            }.div(duration).toFloat()
            return copy(score = owner, speech = duration, text = line.text)
        }

        fun question() = VoiceprintQuestion(row.id, requireNotNull(text), row.startAt, row.endAt - row.startAt)
    }

    fun ranked(choices: List<Choice>): List<Choice> {
        val byDate = choices.sortedWith(compareByDescending<Choice> {
            it.score != null && it.score >= VoiceprintThresholds.MAYBE && it.score < WindowedVoiceprint.SURE
        }.thenByDescending { it.uncovered }
            .thenBy { it.score?.let { score -> abs(score - WindowedVoiceprint.SURE) } ?: Float.MAX_VALUE }
            .thenByDescending { it.speech }
            .thenByDescending { it.speech.toDouble() / (it.row.endAt - it.row.startAt) }
            .thenByDescending { it.row.startAt })
            .distinctBy { it.row.segmentId }
        val counts = mutableMapOf<LocalDate, Int>()
        return byDate.map { choice ->
            val occurrence = counts.getOrDefault(choice.date, 0)
            counts[choice.date] = occurrence + 1
            occurrence to choice
        }.sortedBy { it.first }.map { it.second }
    }
}

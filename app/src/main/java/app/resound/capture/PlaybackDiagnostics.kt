package app.resound.capture

import android.content.Context
import app.resound.audio.PlaybackSource
import app.resound.transcribe.PlaybackOverride

/** 仅保留最近的状态变化，和播放标题历史分开。 */
internal class PlaybackDiagnostics(context: Context) {
    private val prefs = context.getSharedPreferences("speaker-diagnostics", Context.MODE_PRIVATE)
    private val lock = Any()
    private var last: String? = null

    fun record(at: Long, observation: PlaybackObservation, source: PlaybackSource?, rule: PlaybackOverride, paused: Boolean) {
        val configs = observation.configs.distinct().sortedWith(compareBy({ it.usage }, { it.routedType }))
        val rendered = configs.joinToString(",") { "usage=${it.usage}/route=${it.routedType ?: "Unknown"}" }
        val line = "扬声器路由=${observation.speakerRoute} 外放=${observation.state.speakerPlaying} 音量为0=${observation.volumeZero} " +
            "isMusicActive=${observation.musicActive} 播放配置=[$rendered] " +
            "媒体路由=${observation.mediaRoutes} 会话补判=${observation.sessionFallback} " +
            "App=${source?.pkg ?: "Unknown"} 途径=${source?.kind ?: "Unknown"} 档位=$rule 外放暂停=$paused"
        synchronized(lock) {
            if (last == line || last == null && !observation.musicActive && configs.isEmpty() && !paused) return
            last = line
            val rows = (rows() + "$at\t$line").takeLast(MAX_ROWS)
            prefs.edit().putString(KEY, rows.joinToString("\n")).apply()
        }
    }

    fun dump(): String = synchronized(lock) {
        rows().joinToString("\n").ifEmpty { "暂无" }
    }

    fun forget(from: Long, until: Long) = synchronized(lock) {
        val rows = rows()
        val kept = rows.filterNot { row ->
            row.substringBefore('\t').toLongOrNull()?.let { it >= from && it < until } == true
        }
        if (kept.size != rows.size) {
            check(prefs.edit().putString(KEY, kept.joinToString("\n")).commit())
            last = null
        }
    }

    private fun rows() = prefs.getString(KEY, null).orEmpty().lineSequence().filter { it.isNotEmpty() }.toList()

    private companion object {
        const val KEY = "observations"
        const val MAX_ROWS = 60
    }
}

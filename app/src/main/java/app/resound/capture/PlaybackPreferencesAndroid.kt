package app.resound.capture

import android.content.SharedPreferences
import app.resound.transcribe.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** [installedAt]：本机首次安装涛声的时间，用来区分默认“不录”和自己选的“不录”（见 [migratePlaybackDefault]）。 */
fun playbackSettings(prefs: SharedPreferences, installedAt: Long): PlaybackSettingsStore = synchronized(PlaybackDefaultLock) {
    val key = "playbackMode"
    val prefix = "playbackApp."
    val values = prefs.all
    val saved = if (key in values) {
        PlaybackMode.entries.find { it.name == values[key] } ?: PlaybackMode.Digest
    } else migratePlayback(
        values["skipPlayback"] as? Boolean, values["includePlaybackDigest"] as? Boolean,
    )
    val mode = if (values[DEFAULT_MIGRATED] == true) saved else migratePlaybackDefault(saved, installedAt)
    if (values[key] != mode.name || values[DEFAULT_MIGRATED] != true)
        check(prefs.edit().putString(key, mode.name).putBoolean(DEFAULT_MIGRATED, true).commit())
    val apps = values.entries.filter { it.key.startsWith(prefix) }.mapNotNull { (key, value) ->
        PlaybackOverride.entries.find { it.name == value && it != PlaybackOverride.Default }
            ?.let { key.removePrefix(prefix) to it }
    }.toMap()
    return PlaybackSettingsStore(PlaybackPreferences(mode, apps)) { next ->
        val edit = prefs.edit().putString(key, next.mode.name)
        prefs.all.keys.filter { it.startsWith(prefix) && it.removePrefix(prefix) !in next.apps }.forEach(edit::remove)
        next.apps.forEach { (pkg, rule) -> edit.putString(prefix + pkg, rule.name) }
        check(edit.commit())
    }
}

/** 0.8.5 起外放默认改回“照常记录”的迁移只做一次 */
private const val DEFAULT_MIGRATED = "playbackDefault085"
private object PlaybackDefaultLock

fun playbackSettings(context: android.content.Context): PlaybackSettingsStore =
    playbackSettings(context.getSharedPreferences("transcribe", 0), installedAt(context))

private fun installedAt(context: android.content.Context): Long = try {
    @Suppress("DEPRECATION")
    context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime
} catch (e: Exception) { 0L }

/** 供现有两个 Compose 控件过渡，所有写入均进入统一设置。 */
class LegacyPlaybackControls(private val settings: PlaybackSettings, private val scope: CoroutineScope) {
    private fun selected(mode: PlaybackMode) = settings.preferences.map { it.mode == mode }
        .stateIn(scope, SharingStarted.Eagerly, settings.preferences.value.mode == mode)
    val enabled = selected(PlaybackMode.Skip)
    val includePlaybackDigest = selected(PlaybackMode.Digest)
    fun setEnabled(value: Boolean) = settings.setDefault(if (value) PlaybackMode.Skip else PlaybackMode.Transcribe)
    fun setIncludePlaybackDigest(value: Boolean) = settings.setDefault(if (value) PlaybackMode.Digest else PlaybackMode.Transcribe)
}

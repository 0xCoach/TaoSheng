package app.resound.official

import android.content.SharedPreferences

/** 最多记 1024 次运行，满了从最早的开始覆盖。 */
internal class AndroidRunNames(private val prefs: SharedPreferences) : RunNameStore {
    @Synchronized
    override fun remember(runId: String, name: String) {
        if (prefs.getString("name:$runId", null) == name) return
        val editor = prefs.edit().putString("name:$runId", name)
        if (!prefs.contains("name:$runId")) {
            val slot = prefs.getInt("next", 0)
            prefs.getString("slot:$slot", null)?.let { editor.remove("name:$it") }
            editor.putString("slot:$slot", runId).putInt("next", (slot + 1) % LIMIT)
        }
        editor.apply()
    }

    override fun lookup(runId: String): String? = prefs.getString("name:$runId", null)

    private companion object { const val LIMIT = 1024 }
}

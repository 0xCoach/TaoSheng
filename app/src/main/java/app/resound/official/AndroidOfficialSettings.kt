package app.resound.official

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AndroidOfficialSettings(private val prefs: SharedPreferences) : OfficialSettings, OfficialBindingStore {
    private val fallback = MutableStateFlow(prefs.getBoolean("fallback", false))
    private val cloud = MutableStateFlow(prefs.getBoolean("cloud", false))
    private val cap = MutableStateFlow(prefs.getInt("dailyCap", -1).takeIf { it >= 0 })
    private val revision = MutableStateFlow(prefs.getString("consent", null))
    private val support = MutableStateFlow(validSupportId(prefs.getString("supportId", null)))
    val supportId = support.asStateFlow()
    override val allowCreditFallback = fallback.asStateFlow()
    override val cloudAsrEnabled = cloud.asStateFlow()
    override val cloudAsrDailyCap = cap.asStateFlow()
    override val consentedProcessorsRevision = revision.asStateFlow()

    fun rememberSupportId(id: String?) {
        val valid = validSupportId(id) ?: return
        if (valid == support.value) return
        prefs.edit().putString("supportId", valid).apply()
        support.value = valid
    }

    override fun setAllowCreditFallback(on: Boolean) {
        check(prefs.edit().putBoolean("fallback", on).commit())
        fallback.value = on
    }
    override fun setCloudAsrEnabled(on: Boolean) {
        check(prefs.edit().putBoolean("cloud", on).commit())
        cloud.value = on
    }
    override fun setCloudAsrDailyCap(credits: Int?) {
        require(credits == null || credits >= 0)
        check(prefs.edit().putInt("dailyCap", credits ?: -1).commit())
        cap.value = credits
    }
    override val cloudAsrIntroSeen get() = prefs.getBoolean("cloudIntro", false)
    override fun markCloudAsrIntroSeen() { prefs.edit().putBoolean("cloudIntro", true).apply() }
    override fun consentProcessors(revision: String) {
        require(revision.isNotBlank())
        check(prefs.edit().putString("consent", revision).commit())
        this.revision.value = revision
    }

    override fun pendingBinding(): PendingBinding? {
        val id = prefs.getString("miniProgramBindId", null) ?: return null
        val expiresAt = prefs.getLong("miniProgramBindExpiresAt", 0)
        return expiresAt.takeIf { it > 0 }?.let { PendingBinding(id, it) }
    }

    override fun savePendingBinding(binding: PendingBinding?) {
        val edit = prefs.edit()
        if (binding == null) {
            edit.remove("miniProgramBindId").remove("miniProgramBindExpiresAt")
        } else {
            edit.putString("miniProgramBindId", binding.bindId)
                .putLong("miniProgramBindExpiresAt", binding.expiresAt)
        }
        check(edit.commit())
    }

    override fun removedDevice() = prefs.getString("miniProgramRemovedDevice", null)

    override fun saveRemovedDevice(id: String?) {
        check(prefs.edit().putString("miniProgramRemovedDevice", id).commit())
    }
}

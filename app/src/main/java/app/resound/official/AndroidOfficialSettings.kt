package app.resound.official

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AndroidOfficialSettings(private val prefs: SharedPreferences) : OfficialSettings, ExperienceConsentSettings {
    private val fallback = MutableStateFlow(prefs.getBoolean("fallback", false))
    private val cloud = MutableStateFlow(prefs.getBoolean("cloud", false))
    private val cap = MutableStateFlow(prefs.getInt("dailyCap", -1).takeIf { it >= 0 })
    private val revision = MutableStateFlow(prefs.getString("consent", null))
    override val allowCreditFallback = fallback.asStateFlow()
    override val cloudAsrEnabled = cloud.asStateFlow()
    override val cloudAsrDailyCap = cap.asStateFlow()
    override val consentedProcessorsRevision = revision.asStateFlow()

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
    override fun acceptedExperienceRevision(): String? = prefs.getString("experienceConsent", null)

    override fun declinedExperienceRevision(): String? = prefs.getString("experienceDeclined", null)

    override fun declineExperienceRevision(revision: String) {
        require(revision.isNotBlank())
        check(prefs.edit().putString("experienceDeclined", revision).commit())
    }

    override fun acceptExperienceRevision(revision: String) {
        require(revision.isNotBlank())
        check(prefs.edit().putString("experienceConsent", revision).commit())
    }

    override fun consentProcessors(revision: String) {
        require(revision.isNotBlank())
        check(prefs.edit().putString("consent", revision).commit())
        this.revision.value = revision
    }
}

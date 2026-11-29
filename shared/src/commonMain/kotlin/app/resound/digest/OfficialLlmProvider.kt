package app.resound.digest

import app.resound.official.OfficialError

object OfficialLlmProvider {
    const val ID = "taosheng-official"
    const val NAME = "官方整理服务"
    val entry = SavedProvider(ID, null, NAME, "", "服务端选模", false)

    /** 已选官方时可以直接用点数。切换过去时必须允许点数兜底。 */
    fun eligible(candidateId: String, selectedId: String, allowCreditFallback: Boolean, blocker: OfficialError?): Boolean =
        candidateId != ID || (blocker != OfficialError.FeatureDisabled && (selectedId == ID || allowCreditFallback))
}

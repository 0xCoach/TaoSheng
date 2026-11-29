package app.resound.update

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 保留版本信息给关于页和诊断，屏蔽所有应用内更新操作。 */
internal class DisabledAppUpdater(override val currentVersion: String) : AppUpdater {
    override val state = MutableStateFlow<UpdateState>(UpdateState.Idle).asStateFlow()
    override val autoCheck = MutableStateFlow(false).asStateFlow()
    override val isPreviewBuild: Boolean get() = "-preview." in currentVersion

    override fun check(manual: Boolean) = Unit
    override fun download() = Unit
    override fun install() = Unit
    override fun later() = Unit
    override fun skip() = Unit
    override fun setAutoCheck(enabled: Boolean) = Unit
    override fun canInstall() = false
}

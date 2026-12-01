package app.resound.digest

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.resound.MainActivity
import app.resound.ResoundApp

/** 恢复首页时给官方整理一次立即执行机会，同时保留原来的补漏入口。 */
class DigestForegroundRecovery(private val app: ResoundApp) : Application.ActivityLifecycleCallbacks {
    override fun onActivityResumed(activity: Activity) {
        app.pipelineScheduler.trigger("打开App", foreground = activity is MainActivity)
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}

package app.resound.digest

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.resound.ResoundApp

/** 回到 App 时补做已经到点、但被系统耽误的转写和整理；没到点的不提前做。 */
class DigestForegroundRecovery(private val app: ResoundApp) : Application.ActivityLifecycleCallbacks {
    override fun onActivityResumed(activity: Activity) {
        app.pipelineScheduler.trigger("打开App")
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}

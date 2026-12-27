package app.resound.notice

import android.app.Activity
import android.app.Application
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.AtomicFile
import app.resound.official.OfficialClient
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** 进入前台、切换账户或余额变化时重新核对，离开前台不保留上次的投放结果。 */
internal fun RemoteNotices.observeAccount(app: Application, scope: CoroutineScope, service: OfficialClient) {
    val foreground = MutableStateFlow(false)
    app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        private var count = 0
        override fun onActivityStarted(activity: Activity) { foreground.value = ++count > 0 }
        override fun onActivityStopped(activity: Activity) { foreground.value = --count > 0 }
        override fun onActivityCreated(activity: Activity, state: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    })
    scope.launch(Dispatchers.IO) {
        combine(foreground, service.wallet, service.removed) { active, wallet, removed ->
            if (!active || removed) null else wallet?.copy(revision = 0) ?: Unit
        }.distinctUntilChanged().collectLatest { key ->
            replaceAccount(emptyList())
            if (key == null) return@collectLatest
            delay(500)
            while (true) {
                val cards = try {
                    service.homeCards().filterNot { it.id in dismissed.value }.map { n ->
                        val image = n.image
                        if (image == null || loadAsset(image, service)) n else n.copy(image = null)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyList() }
                coroutineContext.ensureActive()
                replaceAccount(cards)
                val expiry = cards.mapNotNull { it.endAt }.minOrNull() ?: Long.MAX_VALUE
                delay((expiry - System.currentTimeMillis()).coerceIn(1000L, 300_000L))
                replaceAccount(emptyList())
            }
        }
    }
}

private suspend fun RemoteNotices.loadAsset(image: NoticeImage, service: OfficialClient): Boolean {
    try {
        val target = File(accountDir, image.file)
        fun valid(data: ByteArray): Boolean {
            if (data.size > NoticeRules.MAX_IMAGE) return false
            val hash = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            if (hash != image.sha256) return false
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            return bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096 &&
                bounds.outWidth * bounds.outHeight <= 4_194_304
        }
        if (target.isFile && valid(target.readBytes())) return true
        val bytes = service.asset("/v1/assets/" + image.sha256.take(32))
        if (!valid(bytes)) return false
        val file = AtomicFile(target)
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (e: Exception) { file.failWrite(output); throw e }
        return true
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { return false }
}

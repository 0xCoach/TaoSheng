package app.resound.skills

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import app.resound.AppGraph
import app.resound.diagnostics.FailureNotes
import app.resound.push.Notifier
import app.resound.push.PushTopic
import kotlinx.coroutines.CancellationException
import java.time.ZoneId
import java.util.concurrent.TimeUnit

internal class SkillPhoneNotifications(
    private val dao: SkillDao,
    private val files: SkillFiles,
    private val notifier: Notifier,
    private val now: () -> Long,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    internal data class Dispatch(val next: Long?, val retry: Boolean)

    fun defer(skillId: String): Boolean {
        val skill = files.skills.value.find { it.id == skillId } ?: return false
        return skill.enabled && skill.push && skill.trigger is SkillTrigger.AfterDigest && nextOpening(skillId) != null
    }

    private fun nextOpening(skillId: String) = files.pushWindows.value[skillId]?.nextOpening(now(), zone())

    suspend fun dispatch(): Dispatch {
        var next: Long? = null
        var retry = false
        for (id in dao.pendingPhoneSkills()) {
            try {
                val opening = dao.transaction {
                    val rows = dao.pendingPhoneCards(id)
                    if (rows.isEmpty()) return@transaction null
                    val skill = files.skills.value.find { it.id == id }
                    if (skill?.enabled == true && skill.push && skill.trigger is SkillTrigger.AfterDigest) {
                        nextOpening(id)?.let { return@transaction it }
                        val latest = rows.first()
                        val (title, body) = if (rows.size == 1) {
                            val card = latest.storedCard()
                            SkillCardPush.title(card) to SkillCardPush.body(card)
                        } else {
                            "${skill.name} · ${rows.size} 张新卡" to buildString {
                                rows.take(8).forEach { appendLine("· ${it.title}") }
                                if (rows.size > 8) appendLine("另有 ${rows.size - 8} 张，打开技能页查看")
                            }.trimEnd()
                        }
                        // 卡片深链也是通知标识，发出后提交前若被中断，重试更新同一条通知。
                        notifier.send(title, body, "resound://card?open=card&id=${latest.id}", PushTopic.SkillCard)
                    }
                    rows.map { it.id }.chunked(500).forEach { dao.clearPendingPhone(it) }
                    null
                }
                if (opening != null) next = minOf(next ?: opening, opening)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FailureNotes.record("skills/SkillPhoneNotifications.dispatch", e)
                retry = true
            }
        }
        return Dispatch(next, retry)
    }
}

internal class SkillPhoneNotificationScheduler(context: Context) {
    private val manager = WorkManager.getInstance(context)

    fun start() {
        // 覆盖入库后、提交单次调度前进程退出的情形。
        manager.enqueueUniquePeriodicWork("skill-phone-recovery", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SkillPhoneNotificationWork>(15, TimeUnit.MINUTES).build())
        wake()
    }

    fun wake() = manager.enqueue(OneTimeWorkRequestBuilder<SkillPhoneNotificationWork>().build())

    fun at(opening: Long) = manager.enqueueUniqueWork("skill-phone-opening-$opening", ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<SkillPhoneNotificationWork>()
            .setInitialDelay((opening - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .build())
}

class SkillPhoneNotificationWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!AppGraph.isSkillsReady) return Result.retry()
        val result = (AppGraph.skills as LocalSkillRepository).dispatchPhoneNotifications()
        result.next?.let { SkillPhoneNotificationScheduler(applicationContext).at(it).await() }
        return if (result.retry) Result.retry() else Result.success()
    }
}

package app.resound.push

import org.junit.Assert.*
import org.junit.Test

/** 手机里的文件夹不连云端，“有新内容就推”可选 5 分钟；云端通道仍至少 15 分钟 */
class LocalFolderGapTest {
    private val minute = 60_000L
    @Test fun onlyLocalFolderOffersFiveMinutes() {
        assertEquals(5, SubscriptionRules.gapChoices(PushKind.LocalFolder).first())
        PushKind.entries.filter { it != PushKind.LocalFolder }.forEach {
            assertEquals("${it.name} 仍至少 15 分钟", 15, SubscriptionRules.gapChoices(it).min())
        }
    }
    @Test fun fiveMinutePassesValidationAndSchedules() {
        val sub = PushSubscription(trigger = RecordTrigger.OnChange(5))
        val caps = PushCapabilities(records = true, audio = false, incremental = true, folder = true, formats = setOf(PushFormat.Markdown))
        assertEquals(sub.trigger, SubscriptionRules.tighten(sub, caps).trigger)
        assertEquals(105 * minute, SubscriptionRules.changeAt(sub.trigger, 100 * minute, 101 * minute))
    }
}

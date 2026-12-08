package app.resound.push

import org.junit.Assert.*
import org.junit.Test

class ContentTiming289Test {
    @Test fun oldTriggerAndSummaryAndMessageUpdatesAreMappedForEachKind() {
        val triggers = listOf(RecordTrigger.OnChange(45), RecordTrigger.Manual, RecordTrigger.Schedule(listOf(420, 1320), setOf(1, 5)))
        for (kind in PushKind.entries) for (trigger in triggers) for (enabled in listOf(false, true)) {
            val prior = PushSubscription(summaries = enabled, trigger = trigger, incremental = enabled, rangeDays = 14)
            val migrated = SubscriptionJson.read(SubscriptionJson.encode(prior), kind)
            assertEquals(kind.name, prior, migrated)
            assertEquals(SubscriptionRules.timing(trigger), migrated.recordsTiming)
            assertEquals(migrated.recordsTiming, migrated.linesTiming)
            assertEquals(listOf(enabled, enabled, enabled), listOf(migrated.dailyReview, migrated.weeklyReview, migrated.skillCards))
            assertEquals(if (enabled) MessageUpdate.OnlyChanges else MessageUpdate.WholeDay, migrated.messageUpdate)
        }
    }

    @Test fun onlySingleDayScheduledMessagesBecomeYesterdayAndMigrationIsIdempotent() {
        val old = PushSubscription(trigger = RecordTrigger.Schedule(listOf(480, 1320)), rangeDays = 1, incremental = false)
        for (kind in listOf(PushKind.Email, PushKind.Telegram)) {
            val migrated = SubscriptionJson.read(SubscriptionJson.encode(old), kind)
            assertEquals(PushTiming.Yesterday(480), migrated.recordsTiming)
            assertEquals(migrated.recordsTiming, migrated.linesTiming)
            assertEquals(MessageUpdate.WholeDay, migrated.messageUpdate)
            assertNull(migrated.rangeDays)
            val reread = SubscriptionJson.read(SubscriptionJson.encode(migrated), kind)
            assertEquals(migrated.recordsTiming, reread.recordsTiming)
            assertEquals(migrated.linesTiming, reread.linesTiming)
            assertTrue(reread.migratedYesterday)
        }
        for (kind in listOf(PushKind.MarkdownFolder, PushKind.Notion, PushKind.Webhook)) {
            assertEquals(old, SubscriptionJson.read(SubscriptionJson.encode(old), kind))
        }
        val change = old.copy(trigger = RecordTrigger.OnChange(30), recordsTiming = PushTiming.OnChange(30), linesTiming = PushTiming.OnChange(30))
        assertEquals(change, SubscriptionJson.read(SubscriptionJson.encode(change), PushKind.Email))
    }

    @Test fun channelDefaultsAndFixedIncrementalPolicy() {
        val capable = PushCapabilities(records = true, incremental = true, folder = true, formats = PushFormat.entries.toSet())
        for (kind in PushKind.entries) {
            val s = PushSubscription.defaults(kind)
            assertTrue(s.dailyReview && s.weeklyReview)
            assertEquals(LinesMode.Off, s.lines)
            val changed = SubscriptionRules.tighten(s.copy(incremental = false, fullCheckAt = null), kind, capable)
            when (kind) {
                PushKind.MarkdownFolder, PushKind.LocalFolder, PushKind.Notion -> {
                    assertTrue(s.skillCards && changed.incremental)
                    assertEquals(1320, changed.fullCheckAt)
                    assertEquals(PushTiming.OnChange(30), s.recordsTiming)
                }
                PushKind.Ima -> { assertTrue(changed.incremental); assertNull(changed.fullCheckAt) }
                PushKind.Webhook -> { assertTrue(s.incremental); assertFalse(changed.incremental) }
                PushKind.Email, PushKind.Telegram -> {
                    assertEquals(PushTiming.Yesterday(1320), s.recordsTiming)
                    assertTrue(s.reminders)
                    assertFalse(s.skillCards)
                }
                else -> { assertTrue(s.records.isEmpty() && s.reminders); assertFalse(s.skillCards) }
            }
        }
    }

    @Test fun additionalContentRoundTripsAndOldRowsDefaultOff() {
        val s = PushSubscription.defaults(PushKind.Webhook).copy(
            sleep = true, sleepAt = 540, topics = true, topicsTiming = PushTiming.Today(listOf(720), setOf(1, 5)),
            things = true, thingsTiming = PushTiming.Manual)
        val json = SubscriptionJson.encode(s)
        val restored = SubscriptionJson.read(json, PushKind.Webhook)
        assertEquals(s, restored)
        val old = kotlinx.serialization.json.JsonObject(json.filterKeys {
            it !in setOf("sleep", "sleepAt", "topics", "topicsTiming", "things", "thingsTiming")
        })
        val restoredOld = SubscriptionJson.read(old, PushKind.Webhook)
        assertFalse(restoredOld.sleep || restoredOld.topics || restoredOld.things)
        assertNull(restoredOld.sleepAt)
        assertEquals(PushTiming.OnChange(30), restoredOld.thingsTiming)
        for (kind in PushKind.entries) {
            val defaults = PushSubscription.defaults(kind)
            assertFalse(defaults.sleep || defaults.topics || defaults.things)
        }
        val yesterday = s.copy(thingsTiming = PushTiming.Yesterday(420))
        assertEquals(PushTiming.Today(listOf(420)), SubscriptionJson.read(SubscriptionJson.encode(yesterday), PushKind.Webhook).thingsTiming)
    }
}

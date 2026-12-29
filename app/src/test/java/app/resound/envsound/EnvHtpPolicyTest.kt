package app.resound.envsound

import org.junit.Assert.*
import org.junit.Test

class EnvHtpPolicyTest {
    private fun route(n: Int, chip: String = "SM8650", threads: Int = 1) =
        EnvHtpPolicy.eligible(chip, EnvSoundRules.windows(n), threads)

    @Test fun fullWindowsOnly() {
        for (seconds in listOf(10, 20, 30, 31, 90)) assertTrue(route(seconds * 16000))
        for (seconds in listOf(1, 6, 9, 11, 12, 19, 21, 25, 29)) assertFalse(route(seconds * 16000))
        for (length in listOf(159999, 160001, 319999, 320001, 479999)) assertFalse(route(length))
    }

    @Test fun untestedChipsAndLatencySensitiveModeUseCpu() {
        for (chip in listOf("SM8450", "SM8475", "SM8550", "SM8750", "SM8850", "Kirin", ""))
            assertFalse(route(160000, chip))
        assertFalse(route(160000, threads = 2))
    }

    private val names = EnvSoundRules.storedNames.toList().let { required ->
        required + List(527 - required.size) { "other-$it" }
    }

    @Test fun preserveMultiWordAudioSetLabelsAndRejectMalformedLists() {
        val rows = listOf("index,mid,display_name") + names.mapIndexed { i, n -> "$i,/m/x,\"$n\"" }
        assertEquals(names, EnvHtpPolicy.labels(rows))
        for (bad in listOf(rows.dropLast(1), rows.dropLast(1) + rows[1],
            rows.dropLast(1) + "526,/m/x,\"${names[0]}\"")) {
            assertThrows(IllegalArgumentException::class.java) { EnvHtpPolicy.labels(bad) }
        }
    }

    @Test fun invalidResultsFailClosedToCpu() {
        for (value in listOf(Float.NaN, Float.POSITIVE_INFINITY, -1f, 1.2f, 0f)) {
            assertThrows(IllegalArgumentException::class.java) {
                EnvHtpPolicy.scores(names, FloatArray(527) { value })
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnvHtpPolicy.scores(names, FloatArray(526) { 0.5f })
        }
    }

    @Test fun recheckBeforeFilteringEvenWhenEvidenceComesFromDifferentWindows() {
        val speech = names.associateWith { if (it == "Speech") .7f else 0f }
        val music = names.associateWith { if (it == "Music") .95f else 0f }
        assertFalse(EnvHtpPolicy.needsReview(speech))
        assertTrue(EnvHtpPolicy.needsReview(music))
        assertTrue(EnvHtpPolicy.needsReview(EnvSoundRules.merge(640000, listOf(speech, music, speech))))
        assertFalse(EnvHtpPolicy.needsReview(EnvSoundRules.merge(320000, listOf(speech, music))))
    }
}

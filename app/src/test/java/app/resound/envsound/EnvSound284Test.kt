package app.resound.envsound

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EnvSound284Test {
    private val enabled = EnvSoundSettings(enabled = true)

    @Test fun labelsUseTheNewCutoffsAndRetainTheOtherCutoffs() {
        val cutoffs = mapOf("Typing" to .2f, "Bark" to .3f, "Water" to .2f, "Air conditioning" to .05f,
            "Walk, footsteps" to .2f, "Alarm clock" to .1f, "Baby cry, infant cry" to .2f,
            "Music" to .8f, "Rain" to .2f, "Car" to .3f, "Knock" to .3f, "Siren" to .3f)
        val below = EnvSoundRules.labels(cutoffs.mapValues { it.value - .0001f }, enabled, media = false)
        assertTrue(below.tags.isEmpty())
        assertTrue(below.sounds.isEmpty())
        val above = EnvSoundRules.labels(cutoffs.mapValues { it.value + .0001f }, enabled, media = false)
        assertEquals(EnvTag.entries.toSet(), above.tags)
        assertEquals(SpecialSound.entries.toSet(), above.sounds)
    }

    @Test fun newJsonKeepsOnlyUsefulScorePrecisionAndGapMetadata() {
        val scores = mapOf("Rain" to .23456f, "Music" to .00099f, "Typing" to .001f, "Bark" to .29999f)
        val json = JSONObject(EnvSoundEvidence(scores, scores, 48000, 32000).json())
        val gap = json.getJSONObject("_gap075")
        assertEquals(setOf("_gap075", "Rain", "Typing", "Bark"), json.keys().asSequence().toSet())
        assertEquals(setOf("availableSamples", "usedSamples", "status", "scores"), gap.keys().asSequence().toSet())
        assertEquals(48000, gap.getInt("availableSamples"))
        assertEquals(32000, gap.getInt("usedSamples"))
        assertEquals("ready", gap.getString("status"))
        for (evidence in listOf(json, gap.getJSONObject("scores"))) {
            assertEquals(.234, evidence.getDouble("Rain"), 0.0)
            assertEquals(.001, evidence.getDouble("Typing"), 0.0)
            assertEquals(.299, evidence.getDouble("Bark"), 0.0)
            assertFalse(evidence.has("Music"))
        }
    }
}

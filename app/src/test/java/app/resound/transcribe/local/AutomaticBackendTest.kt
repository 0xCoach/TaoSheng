package app.resound.transcribe.local

import org.junit.Assert.*
import org.junit.Test

class AutomaticBackendTest {
    private val cpu = LocalBackend.Cpu
    private val npu = LocalBackend.Npu

    @Test fun supportedModelsHaveCpuWhilePreparingAndAfterFailure() {
        for (chip in listOf("SM8450", "SM8475", "SM8550", "SM8650", "SM8750", "SM8850")) {
            for (name in listOf(chip, " ${chip.lowercase()}-ac ", "${chip}P")) {
                assertEquals(chip, NpuModels.forSoc(name)?.soc)
                val cold = LocalFacts(npu, LocalModels.supportedSoc(name), false, false, null)
                assertEquals(listOf(cpu,npu), LocalModels.missingBackends(cold))
                val pending = cold.copy(cpuReady = true)
                assertEquals(cpu, LocalEngine.choose(pending))
                assertEquals(listOf(npu), LocalModels.missingBackends(pending))
                val ready = pending.copy(npuReady = true)
                assertEquals(npu, LocalEngine.choose(ready))
                assertEquals(npu, LocalEngine.choose(ready.copy(npuCheck = true)))
                assertEquals(cpu, LocalEngine.choose(ready.copy(npuCheck = false)))
                assertTrue(LocalModels.missingBackends(ready).isEmpty())
            }
        }
    }

    @Test fun unknownSocNeverRequestsSnapdragonAssets() {
        for (name in listOf("", "unknown", "Kirin 9010", "MT6989", "Exynos 2400", "SM86500", "SM8350", "Tensor G4")) {
            val cold = LocalFacts(npu, LocalModels.supportedSoc(name), false, false, null)
            assertEquals(listOf(cpu), LocalModels.missingBackends(cold))
            assertEquals(cpu, LocalEngine.choose(cold.copy(cpuReady = true, npuReady = true)))
        }
    }

    @Test fun explicitCpuDoesNotRequestAnAccelerator() {
        val facts = LocalFacts(cpu, true, false, false, null)
        assertEquals(listOf(cpu), LocalModels.missingBackends(facts))
        assertEquals(cpu, LocalEngine.choose(facts.copy(cpuReady = true, npuReady = true)))
    }
}

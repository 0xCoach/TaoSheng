package app.resound.transcribe.local

import org.junit.Assert.*
import org.junit.Test

class KirinPolicyTest {
    @Test fun excludesQnnAndUnrelatedDevices() {
        for (name in listOf("HUAWEI LIO-AL00","Kirin 9010","HiSilicon","HONOR","卓易通","HarmonyOS")) {
            assertTrue(KirinPolicy.candidate(false,name,4096))
            assertFalse(KirinPolicy.candidate(true,name,4096))
        }
        for (size in listOf(16384L, -1L)) assertFalse(KirinPolicy.candidate(false,"Kirin",size))
        for (name in listOf("generic Android","MT6989","Pixel 9","Samsung",""))
            assertFalse(KirinPolicy.candidate(false,name,4096))
    }

    @Test fun neverShortensOrChangesLanguage() {
        fun graphs(n: Int) = KirinPolicy.graphs(n, LocalAsrLanguage.Auto)
        for (n in listOf(1,107)) assertEquals(listOf(128,404),graphs(n))
        for (n in listOf(108,124,125,400)) assertEquals(listOf(404),graphs(n))
        for (n in listOf(-1,0,401,500)) assertTrue(graphs(n).isEmpty())
        for (lang in LocalAsrLanguage.entries.drop(1))
            assertTrue(KirinPolicy.graphs(50,lang).isEmpty())
    }
}

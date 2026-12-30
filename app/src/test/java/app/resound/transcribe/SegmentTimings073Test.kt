package app.resound.transcribe

import org.junit.Assert.*
import org.junit.Test

class SegmentTimings073Test {
    @Test fun localDiarizationCpuIsOptionalAndDoesNotIncreaseElapsedTime() {
        var clock = 100L
        val timing = SegmentTimings(8, TranscribeSource.Local, 4000) { clock }
        assertFalse(timing.line().contains("分人CPU"))
        timing.add(AsrPart.Diarize, 100)
        timing.add(AsrPart.DiarizeCpu, 165)
        clock += 150
        val row = timing.line()
        assertTrue(row.contains("分人=100ms"))
        assertTrue(row.contains("分人CPU=165ms"))
        assertTrue(row.contains("总计=150ms"))
    }

    @Test fun sumsMeasurementsAndDoesNotInventCloudInferenceBreakdown() {
        var clock = 100L
        val timing = SegmentTimings(7, TranscribeSource.Doubao, 3000) { clock }
        timing.add(AsrPart.EnvLoad, 10); timing.add(AsrPart.EnvLoad, 2)
        timing.add(AsrPart.Upload, 50); timing.add(AsrPart.Wait, 200)
        timing.outcome = "Done"; clock = 500
        val row = timing.line()
        assertTrue(row.contains("环境加载=12ms"))
        assertTrue(row.contains("上传=50ms")); assertTrue(row.contains("等结果=200ms"))
        assertTrue(row.contains("分人=未提供")); assertTrue(row.contains("识别=未提供"))
        assertFalse(row.contains("分人CPU"))
        assertTrue(row.contains("总计=400ms")); assertTrue(row.contains("状态=Done"))
    }
}

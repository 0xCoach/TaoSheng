package app.resound.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import app.resound.capture.CaptureTuning
import java.io.File
import java.nio.ByteOrder

/** 离线流式编码暂存 PCM，Opus/OGG 的完整配置或写入失败均回退 AAC/M4A；OGG 由 [OggOpusWriter] 自己写，不经系统 OggWriter。编码器原生崩溃时由 [OggGuard] 暂时直接用 AAC。 */
object SegmentEncoder {
    fun encode(pcm: File, base: File): File {
        var opusError: Exception? = null
        for ((mime, ext, container) in listOf(
            Triple(MediaFormat.MIMETYPE_AUDIO_OPUS, "ogg", MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG),
            Triple(MediaFormat.MIMETYPE_AUDIO_AAC, "m4a", MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))) {
            val ogg = container == MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
            if (ogg && !OggGuard.oggAllowed()) continue
            val output = File(base.path + ".$ext")
            val partial = File(output.path + ".part")
            try {
                if (ogg) OggGuard.writing { encodeOne(pcm, partial, mime, container) } else encodeOne(pcm, partial, mime, container)
                check(partial.length() > 0 && partial.renameTo(output)) { "编码文件落盘失败" }
                return output
            } catch (e: Exception) {
                partial.delete()
                if (opusError == null) opusError = e else { e.addSuppressed(opusError); throw e }
            }
        }
        error("无可用编码器")
    }
    fun encodeAac(pcm: File, target: File) {
        val partial = File(target.path + ".part")
        try {
            encodeOne(pcm, partial, MediaFormat.MIMETYPE_AUDIO_AAC, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            check(partial.length() > 0 && partial.renameTo(target)) { "AAC 编码文件落盘失败" }
        } finally { partial.delete() }
    }
    private fun encodeOne(pcm: File, target: File, mime: String, container: Int) {
        val codec = MediaCodec.createEncoderByType(mime)
        var muxer: MediaMuxer? = null
        var started = false
        try {
            val format = MediaFormat.createAudioFormat(mime, 16_000, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, CaptureTuning.BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val ogg = container == MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
            if (!ogg) muxer = MediaMuxer(target.path, container)
            var oggWriter: OggOpusWriter? = null
            var config: ByteArray? = null
            fun openOgg() {
                if (oggWriter != null) return
                val head = (codec.outputFormat.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
                    ?.let(OggOpusWriter::opusHead)) ?: config?.let(OggOpusWriter::opusHead)
                oggWriter = OggOpusWriter(target, checkNotNull(head) { "编码器没给 OpusHead" })
                started = true
            }
            try {
            val info = MediaCodec.BufferInfo()
            var track = -1; var eosIn = false; var eosOut = false; var samples = 0L
            var lastProgress = android.os.SystemClock.elapsedRealtime()
            pcm.inputStream().buffered().use { input ->
                val bytes = ByteArray(8192)
                // 离线编码不等实时：喂满空闲输入、一次取光已出的帧，两边都没进展时才短等，否则只有约 2 倍速。
                while (!eosOut) {
                    check(android.os.SystemClock.elapsedRealtime() - lastProgress < 15_000) { "编码器无进展" }
                    var moved = false
                    while (!eosIn) {
                        val index = codec.dequeueInputBuffer(0)
                        if (index < 0) break
                        val buffer = codec.getInputBuffer(index)!!
                        buffer.clear()
                        buffer.order(ByteOrder.LITTLE_ENDIAN)
                        val n = input.read(bytes, 0, minOf(bytes.size, buffer.remaining()) and -2)
                        if (n < 0) { codec.queueInputBuffer(index, 0, 0, samples * 1_000_000 / 16_000, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eosIn = true }
                        else { buffer.put(bytes, 0, n); codec.queueInputBuffer(index, 0, n, samples * 1_000_000 / 16_000, 0); samples += n / 2 }
                        lastProgress = android.os.SystemClock.elapsedRealtime(); moved = true
                    }
                    while (!eosOut) {
                        val index = codec.dequeueOutputBuffer(info, if (moved) 0 else 10_000)
                        if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            check(!started)
                            if (ogg) openOgg() else { track = muxer!!.addTrack(codec.outputFormat); muxer.start(); started = true }
                        } else if (index >= 0) {
                            try {
                                val data = codec.getOutputBuffer(index)!!
                                data.position(info.offset); data.limit(info.offset + info.size)
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                    if (ogg) config = ByteArray(info.size).also { data.get(it) }
                                } else if (info.size > 0) {
                                    if (ogg) { openOgg(); oggWriter!!.write(ByteArray(info.size).also { data.get(it) }) }
                                    else { check(started); muxer!!.writeSampleData(track, data, info) }
                                }
                                eosOut = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            } finally { codec.releaseOutputBuffer(index, false) }
                        }
                        lastProgress = android.os.SystemClock.elapsedRealtime(); moved = true
                    }
                }
            }
            check(started) { "编码器未输出格式" }
            if (ogg) oggWriter!!.finish(samples * 3) else muxer!!.stop()
            started = false
            } finally { oggWriter?.close() }
        } finally {
            runCatching {
                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                 codec.stop() }; codec.release()
            if (started) runCatching {
                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                 muxer?.stop() }
            muxer?.release()
        }
    }
}

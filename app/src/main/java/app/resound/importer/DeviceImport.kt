package app.resound.importer

import android.content.Context
import app.resound.data.CaptureDatabase
import app.resound.data.RecordingOrigin
import app.resound.devices.*
import app.resound.devices.driver.AudioSpan
import kotlinx.coroutines.*
import java.io.File
import java.io.RandomAccessFile

/** 卡 119 将返回的函数传给 DeviceSync。完成指的是解码切段成功入库，而非仅入队。 */
internal fun deviceImport(context: Context, db: CaptureDatabase, importer: AndroidAudioImporter): suspend (File, DeviceFile, DeviceSlice, String) -> Unit =
    { source, file, slice, key ->
        val id = java.util.UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        val old = db.imports().byPending(id)
        if (old?.ingestComplete != true || old.error != null) {
            if (importer.entry(id) == null) {
                val converted = File(context.filesDir, "device-sync/convert-$key.wav")
                converted.parentFile!!.mkdirs()
                try {
                    // 列表时长可能只有整秒；全量导入必须保留实际音频尾部。
                    val actualDuration = if (file.timeline.isNotEmpty()) requireNotNull(file.durationMillis) else if (file.format == FileFormat.Pcm16) source.length() / 32 else ImportMedia(context).inspect(source).duration
                    val effective = if (slice.from == 0L && slice.to == file.durationMillis) slice.copy(to = actualDuration) else slice
                    deviceWav(source, converted, file.format, effective, file.timeline)
                    if (old != null) db.imports().update(old.copy(error = null, ingestComplete = false))
                    importer.receiveDevice(converted, id, file.name, effective.start, effective.to - effective.from, RecordingOrigin.DEVICE_PREFIX + key)
                } finally { converted.delete() }
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                val record = db.imports().byPending(id)
                if (record?.ingestComplete == true) {
                    check(record.error == null) { "设备录音导入失败" }; break
                }
                delay(250)
            }
        }
        if (slice.from == 0L && slice.to == file.durationMillis) {
            val fingerprint = audioFingerprint(source)
            db.folderImports().remember(ImportFingerprint(fingerprint, System.currentTimeMillis()))
            db.imports().byPending(id)?.let { db.folderImports().link(fingerprint, it.id) }
        }
    }

/**
 * 设备只存了有声音的部分时，按时间表把每段放回真实时刻，空档补静音，这样后面切段、排时间都和普通录音一样。
 * 采样率固定 16 kHz。表外多出来的尾巴接在最后一段后面；声音比表短时，缺的地方是静音。
 */
internal class TimelineSpreader(private val timeline: List<AudioSpan>, private val write: suspend (ShortArray) -> Unit) {
    private var written = 0L
    private var index = 0
    private var left = timeline.first().durationMillis * 16
    private suspend fun silence(until: Long) {
        while (written < until) {
            val count = minOf(until - written, SILENCE.size.toLong()).toInt()
            write(if (count == SILENCE.size) SILENCE else ShortArray(count)); written += count
        }
    }
    suspend fun accept(samples: ShortArray) {
        var at = 0
        while (at < samples.size) {
            if (left == 0L && index < timeline.lastIndex) { index++; left = timeline[index].durationMillis * 16 }
            silence(timeline[index].atMillis * 16)
            val count = if (index == timeline.lastIndex) samples.size - at else minOf(left, (samples.size - at).toLong()).toInt()
            write(if (at == 0 && count == samples.size) samples else samples.copyOfRange(at, at + count))
            at += count; written += count; left = (left - count).coerceAtLeast(0)
        }
    }
    suspend fun finish(total: Long) = silence(total)
    private companion object { val SILENCE = ShortArray(16_000) }
}

/** 所有封装格式复用系统解码；裸 PCM16 约定为 16kHz 单声道小端。 */
internal suspend fun deviceWav(source: File, target: File, format: FileFormat, slice: DeviceSlice,
                               timeline: List<AudioSpan> = emptyList()) {
    RandomAccessFile(target, "rw").use { out ->
        out.setLength(0); out.write(ByteArray(44))
        var index = 0L
        suspend fun consume(samples: ShortArray) {
            currentCoroutineContext().ensureActive()
            val first = maxOf(0L, slice.from * 16 - index).coerceAtMost(samples.size.toLong()).toInt()
            val last = maxOf(0L, slice.to * 16 - index).coerceAtMost(samples.size.toLong()).toInt()
            if (last > first) {
                val bytes = ByteArray((last - first) * 2)
                for (i in first until last) {
                    bytes[(i - first) * 2] = samples[i].toByte()
                    bytes[(i - first) * 2 + 1] = (samples[i].toInt() shr 8).toByte()
                }
                out.write(bytes)
            }
            index += samples.size
        }
        val spread = if (timeline.isEmpty()) null else TimelineSpreader(timeline, ::consume)
        val sink: suspend (ShortArray) -> Unit = spread?.let { it::accept } ?: ::consume
        if (format == FileFormat.Pcm16) {
            require(source.length() % 2 == 0L)
            source.inputStream().buffered().use { input ->
                val bytes = ByteArray(8192)
                while (true) {
                    var n = 0
                    while (n < bytes.size) { val read = input.read(bytes, n, bytes.size - n); if (read < 0) break; n += read }
                    if (n == 0) break
                    sink(ShortArray(n / 2) { ((bytes[it * 2].toInt() and 255) or (bytes[it * 2 + 1].toInt() shl 8)).toShort() })
                }
            }
        } else ImportDecoder().decode(source, consume = sink)
        spread?.finish(slice.to * 16)
        require(index >= slice.to * 16) { "音频短于声明时长" }
        val size = out.length() - 44
        require(size in 1..0xffffffffL - 36)
        out.seek(0)
        fun le(value: Long, count: Int) { repeat(count) { out.write((value shr (it * 8)).toInt() and 255) } }
        out.writeBytes("RIFF"); le(size + 36, 4); out.writeBytes("WAVEfmt "); le(16, 4)
        le(1, 2); le(1, 2); le(16000, 4); le(32000, 4); le(2, 2); le(16, 2)
        out.writeBytes("data"); le(size, 4); out.fd.sync()
    }
}

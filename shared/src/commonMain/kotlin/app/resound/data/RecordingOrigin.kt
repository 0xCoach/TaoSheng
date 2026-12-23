package app.resound.data

import androidx.sqlite.SQLiteConnection
import app.resound.topic.OUTSIDE_TOPICS
import kotlin.math.abs
import kotlin.math.sin

/** 卡 345：用户停掉的导入段，界面和导入纪要据此说明原因 */
const val IMPORT_STOPPED = "已停止转写"

/**
 * importRecordId 保留导入任务的外键（设备同步、失败重试、清理都需要）。
 * 日常录音的来源为 null，只有独立导入文件才以记录编号作为来源。SQL 中录音段别名为 s。
 */
object RecordingOrigin {
    const val DEVICE_PREFIX = "device:"
    const val FILE_RECORD = "deviceRecording=0"
    const val ID = "CASE WHEN s.importRecordId IS NOT NULL THEN (SELECT id FROM import_records WHERE id=s.importRecordId AND $FILE_RECORD) END"
    internal fun forSegment(alias: String) = ID.replace("s.importRecordId", "$alias.importRecordId")

    // 旧版每个切片都用传输键派生自己的 pendingId。完整文件还可能有普通指纹，不能据此改判。
    const val LEGACY_KEYS = """SELECT substr(fingerprint,8) FROM import_fingerprints WHERE fingerprint GLOB '${DEVICE_PREFIX}?*'
        UNION SELECT `key` FROM device_transfers WHERE imported=1"""
    const val MARK_DEVICE = "UPDATE import_records SET deviceRecording=1 WHERE pendingId=? AND $FILE_RECORD"

    // 和日常整理相同的原话门槛，迁移与后续每次读取共用。专题接管的原话另由专题处理。
    const val FILE_SPEECH = "s.status='Done' AND s.playbackDigest!=1 AND l.voiceInputPendingUntil IS NULL AND $OUTSIDE_TOPICS"

    // 仅处理应用识别的任务状态，未知状态的数据原样保留。
    const val IMPORT_STATES = "('Transcribing','Summarizing','Failed','Done')"
    // 必须在设备和旧专题来源回填之后执行。导入中、转写中的记录仍按原来的任务完成。
    private const val LEGACY = """$FILE_RECORD AND status IN $IMPORT_STATES AND ingestComplete=1
        AND NOT EXISTS (SELECT 1 FROM segments s WHERE s.importRecordId=import_records.id AND s.status IN ('Pending','Running'))"""
    const val PAUSE_LEGACY = """UPDATE import_records SET summaryRequested=0,
        status=CASE WHEN status='Done' THEN status ELSE 'Failed' END,
        error=CASE WHEN status='Done' THEN error ELSE COALESCE(error,'请点重新整理继续') END
        WHERE $LEGACY AND summaryRequested=1"""
    const val RESUME_UNREAD = """UPDATE import_records SET summaryRequested=1, status='Transcribing', error=NULL
        WHERE $LEGACY AND EXISTS (SELECT 1 FROM segments s INDEXED BY index_segments_importRecordId
            CROSS JOIN transcript_lines l ON l.segmentId=s.id
            WHERE s.importRecordId=import_records.id AND l.digestedAt IS NULL AND $FILE_SPEECH)"""

    internal fun backfill(db: SQLiteConnection) {
        db.prepare(LEGACY_KEYS).use { keys ->
            db.prepare(MARK_DEVICE).use { mark ->
                while (keys.step()) {
                    mark.bindText(1, pendingId(keys.getText(0)))
                    mark.step()
                    mark.reset()
                }
            }
        }
    }

    // 兼容 DeviceImport 的 UUID.nameUUIDFromBytes（UUID v3）。跨平台的同步迁移不能调用 java.util.UUID。
    private val shifts = intArrayOf(7,12,17,22, 5,9,14,20, 4,11,16,23, 6,10,15,21)
    private val constants = IntArray(64) { (abs(sin(it + 1.0)) * 4294967296.0).toLong().toInt() }

    fun pendingId(key: String): String {
        val input = key.encodeToByteArray()
        val padded = input.copyOf((input.size + 9 + 63) / 64 * 64)
        padded[input.size] = 0x80.toByte()
        repeat(8) { padded[padded.size - 8 + it] = (input.size * 8L ushr (8 * it)).toByte() }
        val state = intArrayOf(0x67452301, 0xefcdab89.toInt(), 0x98badcfe.toInt(), 0x10325476)
        for (offset in padded.indices step 64) {
            val words = IntArray(16)
            repeat(64) { i ->
                words[i / 4] = words[i / 4] or ((padded[offset + i].toInt() and 255) shl (8 * (i % 4)))
            }
            var (a, b, c, d) = state
            repeat(64) { i ->
                val f = when (i / 16) {
                    0 -> (b and c) or (b.inv() and d)
                    1 -> (d and b) or (d.inv() and c)
                    2 -> b xor c xor d
                    else -> c xor (b or d.inv())
                }
                val word = when (i / 16) { 0 -> i; 1 -> 5 * i + 1; 2 -> 3 * i + 5; else -> 7 * i }
                val next = b + (a + f + constants[i] + words[word % 16]).rotateLeft(shifts[i / 16 * 4 + i % 4])
                a = d; d = c; c = b; b = next
            }
            state[0] += a; state[1] += b; state[2] += c; state[3] += d
        }
        val bytes = ByteArray(16) { (state[it / 4] ushr (8 * (it % 4))).toByte() }
        bytes[6] = ((bytes[6].toInt() and 15) or 0x30).toByte()
        bytes[8] = ((bytes[8].toInt() and 63) or 0x80).toByte()
        return bytes.toHexString().let { "${it.take(8)}-${it.substring(8,12)}-${it.substring(12,16)}-${it.substring(16,20)}-${it.drop(20)}" }
    }
}

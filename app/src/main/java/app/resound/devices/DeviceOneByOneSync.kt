package app.resound.devices

import app.resound.data.CaptureDatabase
import app.resound.devices.driver.DeviceException
import app.resound.devices.driver.DeviceFiles
import app.resound.devices.driver.ErrorCode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** 驱动自己收发，传输队列用不到原始通道 */
internal object NoDeviceLink : DeviceLink {
    override val mtu = 0
    override suspend fun read(service: String, characteristic: String): ByteArray = throw DeviceException(ErrorCode.Unsupported)
    override suspend fun write(service: String, characteristic: String, bytes: ByteArray, withResponse: Boolean) = throw DeviceException(ErrorCode.Unsupported)
    override fun notifications(service: String, characteristic: String): Flow<ByteArray> = emptyFlow()
}

/**
 * 设备一次只给一份录音时的同步：要一份，下载并导入成功后告诉设备“存好了”，再要下一份，直到给完。
 * 没存好的不确认，设备会留着，下次再给。返回没存好的份数。
 */
internal class DeviceOneByOneSync(
    private val device: String,
    private val driver: String,
    private val files: DeviceFiles,
    private val db: CaptureDatabase,
    /** 用户已经删除这段时间的内容时返回 false：不再导入，但照样确认，免得设备一直给 */
    private val allowed: (DeviceFile) -> Boolean,
    private val position: (Int, Int?) -> Unit,
    /** 下载、校验、导入这一份；失败记在传输队列里，断开则抛出 */
    private val transfer: suspend (DriverFileAdapter, DeviceFile) -> Unit,
) {
    suspend fun run(): Int {
        // 只用来显示“共几段”，问不到不影响同步
        var expected = try { files.remaining() } catch (e: DeviceException) { if (e.code == ErrorCode.Timeout) null else throw e }
        val seen = mutableSetOf<String>(); val failed = mutableSetOf<String>()
        repeat(MAX_ROUNDS) {
            val adapter = DriverFileAdapter(driver, files)
            val file = adapter.list(NoDeviceLink).firstOrNull() ?: return failed.size
            if (seen.add(file.id)) {
                expected = expected?.coerceAtLeast(seen.size)
                position(seen.size, expected)
            }
            val allowed = allowed(file)
            if (allowed && !saved(file)) transfer(adapter, file)
            if (!allowed || saved(file)) { files.confirm(adapter.original(file), adapter.original(file).checksum); failed -= file.id }
            else failed += file.id
        }
        throw DeviceException(ErrorCode.ProtocolError, "too many recordings in one sync")
    }
    private suspend fun saved(file: DeviceFile) = db.deviceSync().rows(device)
        .filter { it.fileId == file.id && it.size == file.bytes && it.startedAt == file.startedAt && it.duration == file.durationMillis }
        .let { rows -> rows.isNotEmpty() && rows.all { it.imported } }
    private companion object { const val MAX_ROUNDS = 5_000 }
}

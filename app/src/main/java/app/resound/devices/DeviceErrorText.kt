package app.resound.devices

import app.resound.devices.driver.ErrorCode

/** 设备只报错误码，文字在这里翻译 */
internal fun ErrorCode.text(): String = when (this) {
    ErrorCode.Unsupported -> "这台设备不支持这个操作"
    ErrorCode.BadArgs -> "设备没接受这个设置"
    ErrorCode.NotBound -> "设备还没和这部手机绑定"
    ErrorCode.AlreadyBound -> "设备已经绑定了别的手机，请先在旧手机上解绑或重置设备"
    ErrorCode.BindTimeout -> "绑定超时，请在设备上按键确认后重试"
    ErrorCode.BusyRetry -> "设备正忙，稍后再试"
    ErrorCode.NotFound -> "设备里找不到这段录音"
    ErrorCode.NotConfirmed -> "录音还没确认保存，设备拒绝删除"
    ErrorCode.ChecksumMismatch -> "传输校验没对上，会自动重传"
    ErrorCode.StorageFull -> "设备存储已满"
    ErrorCode.LowBattery -> "设备电量太低"
    ErrorCode.StateConflict -> "设备当前状态不允许这样做（比如还在录音，要先在设备上停止保存）"
    ErrorCode.VendorError -> "设备报告了一个错误"
    ErrorCode.Disconnected -> "设备连接断开了，靠近手机后重试"
    ErrorCode.Timeout -> "设备没有响应，靠近手机后重试"
    ErrorCode.ProtocolError -> "设备回的数据看不懂，可能是固件不兼容"
    ErrorCode.CryptoFailed -> "和设备的加密握手失败"
    ErrorCode.WriteTooLong -> "命令太长，设备收不下"
    ErrorCode.PermissionDenied -> "缺少蓝牙权限"
    ErrorCode.FirmwareTooOld -> "设备固件太旧，请先在它原来的 App 里升级固件"
}

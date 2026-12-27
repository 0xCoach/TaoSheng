package app.resound.claw

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.resound.ResoundApp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

/** 只有下拉面板可见时才观察状态。用户解锁并点击后才能开放。 */
class WeChatTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null
    private val service get() = (application as ResoundApp).claw

    override fun onStartListening() {
        super.onStartListening()
        observer?.cancel()
        observer = scope.launch {
            service.state.collectLatest { connection ->
                val active = connection.opening != null
                qsTile?.apply {
                    state = when {
                        !connection.bound || connection.phase == Phase.Checking -> Tile.STATE_UNAVAILABLE
                        active -> Tile.STATE_ACTIVE
                        else -> Tile.STATE_INACTIVE
                    }
                    subtitle = when {
                        !connection.bound -> "请先在涛声配对"
                        connection.phase == Phase.Checking -> "正在检查"
                        connection.phase == Phase.Retry -> "正在重连"
                        active -> "点击结束"
                        connection.hint.isNotEmpty() -> "请打开涛声查看"
                        else -> "开放 30 分钟"
                    }
                    contentDescription = "微信连接，$subtitle"
                    updateTile()
                }
            }
        }
    }

    override fun onClick() {
        super.onClick()
        val before = service.state.value
        if (!before.bound || before.phase == Phase.Checking) return
        unlockAndRun {
            if (before.opening != null) service.pause() else service.resume()
        }
    }

    override fun onStopListening() {
        observer?.cancel()
        observer = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

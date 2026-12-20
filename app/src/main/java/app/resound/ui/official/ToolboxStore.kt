package app.resound.ui.official

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.official.BindingState
import app.resound.official.MiniProgramCode
import app.resound.official.OfficialException
import app.resound.official.OfficialService
import app.resound.official.bindingMessage
import app.resound.official.miniProgramDeviceName
import app.resound.official.openWechat
import app.resound.official.saveMiniProgramCode
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 涛声工具箱（微信小程序）：绑定后点数两边通用，在小程序里购买，换手机用微信找回。钱包信息带 miniProgramStore 时才出现。 */
internal const val TOOLBOX = "涛声工具箱"

/** 这台手机的绑定情况；还没查到为 null，此时不显示绑定入口，避免闪一下。 */
@Composable
internal fun rememberToolboxBinding(service: OfficialService, key: Any?): State<app.resound.official.BindStatus?> {
    val binding = remember { mutableStateOf<app.resound.official.BindStatus?>(null) }
    LaunchedEffect(key) { runCatching { service.bindStatus(null) }.onSuccess { binding.value = it } }
    return binding
}

/** 余额下面的绑定入口，只给没绑定的人看。点数由服务端给，不送时只说明用处。 */
@Composable
internal fun BindRow(gift: Int?, onBind: () -> Unit) {
    val c = Rs.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (gift != null) "首次绑定微信，送 $gift 点" else "绑定微信", style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.text)
            Text("在小程序里购买，换手机也能找回", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 2.dp))
        }
        Text("绑定", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.onAccent,
            modifier = Modifier.padding(start = 12.dp).clip(RoundedCornerShape(50)).background(c.accent).springClick(onBind)
                .padding(horizontal = 16.dp, vertical = 7.dp))
    }
}

/** 已绑定时的状态说明；没绑定的入口在余额下面。 */
@Composable
internal fun ToolboxCard() {
    val c = Rs.colors
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(TOOLBOX, style = RsType.headline, color = c.text, modifier = Modifier.weight(1f))
            Text("已绑定微信", style = RsType.caption, color = c.good)
        }
        // 微信不提供微信号和昵称，用两边相同的支持编号让用户认出绑的是哪个微信
        AppGraph.officialSupportId?.collectAsStateWithLifecycle()?.value?.let {
            Text("支持编号 $it，小程序里也是这个。", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 8.dp))
        }
        Text("点数两边通用，可在小程序「我的」里管理设备。", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
    }
}

/** 这台手机在小程序里被移除了：可以重新绑定回微信钱包，或开一个新钱包。 */
@Composable
internal fun RemovedCard(onRebind: () -> Unit, onStartNew: () -> Unit) {
    val c = Rs.colors
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Text("这台手机已从微信钱包移除", style = RsType.headline, color = c.text)
        Spacer(Modifier.height(4.dp))
        Text("可能是在${TOOLBOX}里移除了这台设备。重新绑定微信就能回到原来的钱包，也可以开一个新钱包。录音和本机转写不受影响。",
            style = RsType.caption, color = c.textSecondary)
        Spacer(Modifier.height(12.dp))
        ActionButton("重新绑定", ActionKind.Primary, Modifier.fillMaxWidth(), onClick = onRebind)
        Spacer(Modifier.height(4.dp))
        Text("开新钱包", style = RsType.subhead, color = c.textSecondary,
            modifier = Modifier.align(Alignment.CenterHorizontally).springClick(onStartNew).padding(8.dp))
    }
}

/**
 * 绑定或购买面板。[buy] 为 true 时：已绑定直接给购买页小程序码；没绑定只扫一次码，在小程序里绑好就接着购买。
 * 回到 App 时刷新余额，买完的点数自动显示。
 */
@Composable
internal fun ToolboxSheet(service: OfficialService, buy: Boolean, onDismiss: () -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 绑定时会切到微信，涛声可能被系统回收，所以要能恢复
    val numberBefore by rememberSaveable { mutableStateOf(AppGraph.officialSupportId?.value) }
    val binding by service.binding.collectAsStateWithLifecycle()
    var storeCode by remember { mutableStateOf<MiniProgramCode?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    // 本面板里刚绑定成功：显示一次结果，再按需要进入购买
    var justBound by remember { mutableStateOf<BindingState.Bound?>(null) }

    fun fail(e: Throwable) { error = (e as? OfficialException)?.error?.bindingMessage() ?: "暂时失败，请稍后再试" }
    suspend fun startBind() {
        error = null; loading = true
        runCatching { service.bindStart(miniProgramDeviceName(), forPurchase = buy) }.onFailure(::fail)
        loading = false
    }
    suspend fun loadStore() {
        error = null; loading = true
        runCatching { service.storeCode() }.onSuccess { storeCode = it }.onFailure(::fail)
        loading = false
    }

    LaunchedEffect(Unit) {
        // 有进行中的绑定（例如刚才切去微信、App 被关过）就接着等，不重新取码
        if (binding is BindingState.Waiting) { loading = false; return@LaunchedEffect }
        val bound = buy && runCatching { service.bindStatus(null).maskedOpenid != null }.getOrDefault(false)
        if (bound) loadStore() else startBind()
    }
    // 等待确认期间每 3 秒查一次，离开面板就停
    if (binding is BindingState.Waiting) LaunchedEffect(Unit) { service.pollBinding() }
    LaunchedEffect(binding) {
        val b = binding
        if (b is BindingState.Bound && justBound == null && storeCode == null) { justBound = b; loading = false }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch { if (storeCode != null || justBound != null) runCatching { service.refreshWallet() } else service.resumeBinding() }
    }

    val title = when {
        storeCode != null -> "去${TOOLBOX}购买"
        justBound != null -> "绑定成功"
        buy -> "绑定微信并购买"
        else -> "绑定${TOOLBOX}"
    }
    RsSheet(title, null, onDismiss = onDismiss) {
        val bound = justBound
        val code = storeCode
        val waiting = binding as? BindingState.Waiting
        when {
            code != null -> {
                CodeImage(code)
                Steps(listOf("点下面的按钮，小程序码会存进相册并打开微信", "微信里点右上角＋ → 扫一扫 → 相册，选这张图", "在小程序里选好后购买，点数两边通用"))
                Text("买完回到涛声，余额会自动刷新。", style = RsType.caption, color = c.textTertiary)
                SaveAndOpen(code)
            }
            bound != null -> {
                val number = AppGraph.officialSupportId?.collectAsStateWithLifecycle()?.value
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    bound.grantedCredits?.takeIf { it > 0 }?.let { Text("送你 $it 点，已到账", style = RsType.headline, color = c.good) }
                    Text(if (buy) "购买页已在小程序里打开，回微信接着选就行。买完回到涛声，余额会自动刷新。"
                        else "点数在涛声和${TOOLBOX}里通用。", style = RsType.subhead, color = c.textSecondary)
                    // 加入已有账号时编号会变，只在这时说明
                    if (numberBefore != null && number != null && number != numberBefore)
                        Text("支持编号已换成 $number，原来的编号仍然有效。", style = RsType.subhead, color = c.textSecondary)
                }
                if (buy) {
                    ActionButton("回微信继续购买", ActionKind.Primary, Modifier.fillMaxWidth()) {
                        if (!openWechat(context)) error = "没能打开微信，请手动切回微信"
                    }
                    ActionButton("已经买好了", ActionKind.Secondary, Modifier.fillMaxWidth(), onClick = onDismiss)
                } else ActionButton("好的", ActionKind.Primary, Modifier.fillMaxWidth(), onClick = onDismiss)
                if (buy) Text(if (loading) "正在获取…" else "小程序已经关了？重新获取购买码", style = RsType.caption, color = c.textTertiary,
                    modifier = Modifier.align(Alignment.CenterHorizontally).springClick { if (!loading) scope.launch { loadStore() } }.padding(6.dp))
            }
            waiting != null -> {
                val image = waiting.image
                if (image != null) CodeImage(image) else Text("刚才的小程序码已经发出，在微信里确认后这里会自动更新。",
                    style = RsType.subhead, color = c.textSecondary)
                waiting.checkCode?.let { CheckCode(it) }
                Countdown(waiting.expiresAt)
                Steps(listOf("点下面的按钮，小程序码会存进相册并打开微信", "微信里点右上角＋ → 扫一扫 → 相册，选这张图",
                    if (buy) "核对数字和上面一致，点“确认绑定”，接着就能选点数购买" else "在小程序里核对数字和上面一致，点“确认绑定”"))
                Text("也可以用另一台手机的微信直接扫这个码。别人发来的码不要确认。", style = RsType.caption, color = c.textTertiary)
                if (image != null) SaveAndOpen(image)
                Text("重新获取", style = RsType.subhead, color = c.textSecondary,
                    modifier = Modifier.align(Alignment.CenterHorizontally).springClick { scope.launch { startBind() } }.padding(8.dp))
            }
            binding is BindingState.Expired && !loading -> {
                Text("小程序码已过期。", style = RsType.subhead, color = c.textSecondary)
                ActionButton("重新获取", ActionKind.Primary, Modifier.fillMaxWidth()) { scope.launch { startBind() } }
            }
            loading -> Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
                Text("正在获取小程序码…", style = RsType.subhead, color = c.textTertiary)
            }
            else -> ActionButton("重试", ActionKind.Primary, Modifier.fillMaxWidth()) {
                scope.launch { if (buy && justBound != null) loadStore() else startBind() }
            }
        }
        (error ?: (binding as? BindingState.Failed)?.message)?.let {
            Text(it, style = RsType.subhead, color = c.critical, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun CodeImage(code: MiniProgramCode) {
    val bitmap = remember(code) { BitmapFactory.decodeByteArray(code.bytes, 0, code.bytes.size)?.asImageBitmap() }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // 小程序码本身是白底，暗色下也放在白色圆角块里，便于扫码
        Box(Modifier.size(200.dp).clip(RoundedCornerShape(20.dp)).background(Color.White).padding(14.dp)) {
            bitmap?.let { Image(it, "$TOOLBOX 小程序码", Modifier.fillMaxSize()) }
        }
    }
}

@Composable
private fun CheckCode(code: String) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("核对码", style = RsType.caption, color = c.textTertiary)
        Text(code.toList().joinToString(" "), style = RsType.title.copy(fontSize = 34.sp, fontWeight = FontWeight.SemiBold,
            letterSpacing = 4.sp), color = c.text)
    }
}

@Composable
private fun Countdown(expiresAt: Long) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAt) { while (now < expiresAt) { delay(1000); now = System.currentTimeMillis() } }
    val left = ((expiresAt - now) / 1000).coerceAtLeast(0)
    Text(if (left > 0) "%d:%02d 内有效".format(left / 60, left % 60) else "已过期，等待确认结果…",
        style = RsType.caption, color = Rs.colors.textTertiary, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun Steps(lines: List<String>) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.fill).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        lines.forEachIndexed { i, line ->
            Row {
                Text("${i + 1}", style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.accent, modifier = Modifier.width(18.dp))
                Text(line, style = RsType.subhead, color = c.text)
            }
        }
    }
}

@Composable
private fun SaveAndOpen(code: MiniProgramCode) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    ActionButton(if (busy) "正在保存…" else "保存并打开微信", ActionKind.Primary, Modifier.fillMaxWidth(), enabled = !busy) {
        busy = true
        scope.launch {
            val saved = saveMiniProgramCode(context, code)
            busy = false
            if (!saved) { Toast.makeText(context, "没能存进相册，可以截屏后在微信里扫", Toast.LENGTH_LONG).show(); return@launch }
            if (!openWechat(context)) Toast.makeText(context, "已存进相册。没找到微信，请装好微信后再扫", Toast.LENGTH_LONG).show()
            else Toast.makeText(context, "已存进相册，在微信扫一扫里选这张图", Toast.LENGTH_SHORT).show()
        }
    }
}

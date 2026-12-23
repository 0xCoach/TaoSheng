package app.resound.ui.verify

import androidx.compose.foundation.background
import app.resound.ui.theme.fade
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 按钮的轻重：主要 = 实心暖橙；次要 = 浅底；危险 = 红字浅红底 */
enum class ActionKind { Primary, Secondary, Danger }

/** 面板里的整行按钮 */
@Composable
fun ActionButton(text: String, kind: ActionKind, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val c = Rs.colors
    val (bg, fg) = when (kind) {
        ActionKind.Primary -> c.primary to c.onPrimary
        ActionKind.Secondary -> c.fill to c.text
        ActionKind.Danger -> c.critical.copy(alpha = 0.1f) to c.critical
    }
    Box(
        modifier.fillMaxWidth().springClick { if (enabled) onClick() }.clip(RoundedCornerShape(16.dp))
            .background(if (enabled) bg else bg.copy(alpha = bg.alpha * 0.5f)).padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = if (enabled) fg else fg.copy(alpha = 0.5f))
    }
}

/**
 * 面板内容滚到底后还在往上甩的余量，不交给外面的面板：面板已经全展开，余量交出去它会被往上顶一下再弹回来，
 * 快速上滑时就会上下弹好几次。往下的余量照常交出去，保留“下拉关闭”。
 */
private val KeepUpwardScroll = object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
    override fun onPostScroll(consumed: androidx.compose.ui.geometry.Offset, available: androidx.compose.ui.geometry.Offset,
                              source: androidx.compose.ui.input.nestedscroll.NestedScrollSource) =
        if (available.y < 0f) available.copy(x = 0f) else androidx.compose.ui.geometry.Offset.Zero
    override suspend fun onPostFling(consumed: androidx.compose.ui.unit.Velocity, available: androidx.compose.ui.unit.Velocity) =
        if (available.y < 0f) available.copy(x = 0f) else androidx.compose.ui.unit.Velocity.Zero
}

/**
 * 底部弹出的面板都用它，不直接用系统的 ModalBottomSheet。
 *
 * 系统组件把状态栏留白放在面板里面，并随面板离顶部的距离增减。内容接近满屏时，面板往上冲一点，留白就变，高度和停靠点跟着变，
 * 动画会带着最初的甩动速度从头再来，于是一直弹到手指碰它为止。把留白移到面板外面，高度不再随位置变，这个循环就不存在了；
 * 拖动和下拉关闭都是系统原来的。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StableBottomSheet(
    onDismissRequest: () -> Unit,
    sheetState: androidx.compose.material3.SheetState,
    containerColor: Color,
    dragHandle: (@Composable () -> Unit)?,
    insets: WindowInsets = BottomSheetDefaults.windowInsets,
    /** false：点外面、下滑、按返回都不关，只能由面板里的按钮关 */
    dismissible: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) = ModalBottomSheet(
    onDismissRequest = onDismissRequest,
    modifier = Modifier.windowInsetsPadding(insets.only(WindowInsetsSides.Top)),
    sheetState = sheetState,
    containerColor = containerColor,
    dragHandle = dragHandle,
    contentWindowInsets = { insets.only(WindowInsetsSides.Bottom) },
    sheetGesturesEnabled = dismissible,
    properties = ModalBottomSheetProperties(shouldDismissOnBackPress = dismissible, shouldDismissOnClickOutside = dismissible),
    content = content,
)

/** 关闭被拒绝后多久把面板升回来：留出调用方移除面板的时间 */
private const val SHEET_RETURN_MS = 120L

/** 从底部弹出的面板：标题 + 说明 + 内容；所有确认、编辑类弹窗统一用它 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RsSheet(title: String, subtitle: String? = null,
            /** 点外面、下滑、按返回时调用；null = 必须在面板里点按钮作决定，这些动作都不关 */
            onDismiss: (() -> Unit)?,
            /** 内容会随选择变长变短的面板设为 true：固定高度，避免高度突变时系统误判成下滑关闭 */
            fixedHeight: Boolean = false,
            scrollState: androidx.compose.foundation.ScrollState? = null,
            /** 标题行右侧（如“⋯”更多菜单） */
            trailing: (@Composable () -> Unit)? = null,
            content: @Composable ColumnScope.() -> Unit) {
    val c = Rs.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // 系统组件会记住第一次传入的关闭动作；内容切换后要按最新的来
    val latestDismiss by rememberUpdatedState(onDismiss)
    StableBottomSheet(
        // 系统是先把面板滑走、再来问能不能关。调用方不同意关（正在保存、必须先确认）时面板还在，只是看不见，
        // 透明窗口会挡住整页点击，像卡死一样（327）。所以没关掉就把面板升回来；真关掉了，这个协程随面板一起取消。
        onDismissRequest = { latestDismiss?.invoke(); scope.launch { delay(SHEET_RETURN_MS); sheetState.show() } },
        sheetState = sheetState,
        containerColor = c.elevated,
        dismissible = onDismiss != null,
        // 拖不动的面板不画拖动条
        dragHandle = { if (onDismiss == null) Spacer(Modifier.height(25.dp))
            else Box(Modifier.padding(vertical = 10.dp).size(width = 36.dp, height = 5.dp).clip(CircleShape).background(if (c.isDark) c.textTertiary.fade(0.35f) else c.separator)) },
    ) {
        Column(
            Modifier.then(if (fixedHeight) Modifier.fillMaxHeight(0.92f) else Modifier)
                .nestedScroll(KeepUpwardScroll)
                .verticalScroll(scrollState ?: rememberScrollState()).imePadding().padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (trailing == null) Text(title, style = RsType.title, color = c.text)
            else Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = RsType.title, color = c.text, modifier = Modifier.weight(1f))
                trailing()
            }
            subtitle?.let { Text(it, style = RsType.subhead, color = c.textSecondary) }
            Spacer(Modifier.height(2.dp))
            content()
        }
    }
}

/** 面板里的输入框 */
@Composable
fun SheetInput(value: String, hint: String, wrap: Boolean = false, onChange: (String) -> Unit) {
    val c = Rs.colors
    // wrap：长内容自动折行显示（最多 6 行，再长可滚动）；仍是一段话，回车不插入换行
    BasicTextField(
        value, if (wrap) { v -> onChange(v.replace("\n", "")) } else onChange, singleLine = !wrap, maxLines = if (wrap) 6 else 1, textStyle = RsType.body.copy(color = c.text), cursorBrush = SolidColor(c.accent),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.fill).padding(horizontal = 16.dp, vertical = 14.dp),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, style = RsType.body, color = c.textTertiary); inner() } },
    )
}

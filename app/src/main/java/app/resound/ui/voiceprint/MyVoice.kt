package app.resound.ui.voiceprint

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.Pill
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import app.resound.voiceprint.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val NEED_SECONDS = 30
internal const val NEED_SAMPLES = 3
/** 样本来自这么多个不同的日子后，就不再劝人继续标 */
private const val ENOUGH_DAYS = 3
private const val DOUBLE_TAP_MILLIS = 400L

/** 学到什么程度了：一句大白话，标注后的提示和声纹页共用 */
internal fun voiceProgress(s: VoiceprintState): String = when {
    s.ready && s.days >= ENOUGH_DAYS -> "样本已够，不用再标"
    s.ready -> "已能认出你；换个时间、地点再标几句会更稳"
    s.samples == 0 -> "标几句你说的话，累计 $NEED_SECONDS 秒就能认出你"
    s.seconds >= NEED_SECONDS -> "声音够长了，再标 ${(NEED_SAMPLES - s.samples).coerceAtLeast(1)} 句就能认出你"
    else -> "已收 ${s.seconds} / $NEED_SECONDS 秒，再标几句不同时候说的话"
}

internal fun voiceFraction(s: VoiceprintState): Float =
    if (s.ready) 1f else minOf(s.samples / NEED_SAMPLES.toFloat(), s.seconds / NEED_SECONDS.toFloat()).coerceIn(0f, 1f)

/** 标“这是我”后要等样本存好才有新进度；同一组重复标、没取到清楚声音时数字不变，等一小会儿就照现状说 */
internal suspend fun progressAfterMark(repo: VoiceprintRepository, lineId: Long): String {
    val before = repo.state.value
    repo.markMe(lineId)
    val now = withTimeoutOrNull(2_500) { repo.state.first { it.samples != before.samples || it.seconds != before.seconds || it.ready != before.ready } }
    return "已记下。" + voiceProgress(now ?: repo.state.value)
}

/** 声纹页最上面：认“我”认到什么程度，以及“听几句”快速确认 */
@Composable
internal fun MyVoiceCard(repo: VoiceprintRepository) {
    val c = Rs.colors
    val state by repo.state.collectAsStateWithLifecycle()
    var asking by remember { mutableStateOf(false) }
    if (asking) QuestionSheet(repo) { asking = false }
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("认出我", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, modifier = Modifier.weight(1f))
            Pill("听几句", filled = !state.ready) { asking = true }
        }
        Spacer(Modifier.height(10.dp))
        VoiceBar(state)
        Spacer(Modifier.height(8.dp))
        Text(voiceProgress(state), style = RsType.subhead, color = if (state.ready) c.good else c.textSecondary)
        Text("点“听几句”，涛声挑几句录音放给你听，你只要回答是不是你。", style = RsType.caption, color = c.textTertiary,
            modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun VoiceBar(state: VoiceprintState) {
    val c = Rs.colors
    val f by animateFloatAsState(voiceFraction(state), spring(stiffness = Spring.StiffnessLow), label = "voice")
    Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(c.fill)) {
        Box(Modifier.fillMaxWidth(f).height(6.dp).clip(CircleShape).background(if (state.ready) c.good else c.accent))
    }
}

/** 一句一句放，点“是我”“不是我”就自动放下一句；点错了可以回到上一句重答 */
@Composable
internal fun QuestionSheet(repo: VoiceprintRepository, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val state by repo.state.collectAsStateWithLifecycle()
    var round by remember { mutableIntStateOf(0) }
    var questions by remember { mutableStateOf<List<VoiceprintQuestion>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var index by remember { mutableIntStateOf(0) }
    var note by remember { mutableStateOf<String?>(null) }
    val current = questions?.getOrNull(index)
    // 连点两下时，第二下不能算成对下一句的回答（那句还没听）
    val shownAt = remember(current?.lineId) { android.os.SystemClock.uptimeMillis() }
    fun answer(save: () -> Unit) {
        if (android.os.SystemClock.uptimeMillis() - shownAt < DOUBLE_TAP_MILLIS) return
        save(); index++
    }

    suspend fun play(q: VoiceprintQuestion) {
        note = null
        try {
            val file = repo.questionAudio(q.lineId)
            if (file == null) note = "这句录音已经不在了，跳过就好" else SamplePlayer.play(playKey(q), file)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { note = "没能播放，点一下再试" }
    }
    LaunchedEffect(round) {
        questions = null; failed = false; index = 0
        try { questions = repo.questions() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    LaunchedEffect(current?.lineId) { SamplePlayer.stop(); current?.let { play(it) } }
    // 切到别的 App 就停：播放期间日常录音是暂停的，不能一直占着
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) SamplePlayer.stop()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); SamplePlayer.stop() }
    }

    RsSheet("听一句，是不是你", onDismiss = onDismiss) {
        VoiceBar(state)
        Text(voiceProgress(state), style = RsType.subhead, color = if (state.ready) c.good else c.textSecondary)
        val list = questions
        when {
            failed -> {
                Text("没挑出来，请稍后再试。", style = RsType.body, color = c.textSecondary)
                ActionButton("再试一次", ActionKind.Secondary) { round++ }
            }
            list == null -> Text("正在挑几句，可能要等几秒…", style = RsType.body, color = c.textSecondary,
                modifier = Modifier.padding(vertical = 28.dp))
            list.isEmpty() -> {
                Text("现在没有合适的句子。录音还在、说得够长的话才能拿来问，过一天再来看看。", style = RsType.body, color = c.textSecondary)
                ActionButton("知道了", ActionKind.Primary) { onDismiss() }
            }
            current == null -> {
                Text("这几句听完了，谢谢。新的判断会在后台更新。", style = RsType.body, color = c.text)
                ActionButton("完成", ActionKind.Primary) { onDismiss() }
                if (!state.ready || state.days < ENOUGH_DAYS) ActionButton("再听几句", ActionKind.Secondary) { round++ }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) { Back { index = list.lastIndex } }
            }
            else -> {
                AnimatedContent(current, transitionSpec = {
                    (fadeIn(tween(180)) + slideInHorizontally(tween(220)) { it / 8 }) togetherWith fadeOut(tween(120))
                }, contentKey = { it.lineId }, label = "question") { q ->
                    QuestionCard(q, list.indexOf(q) + 1, list.size) {
                        if (SamplePlayer.playingKey == playKey(q)) SamplePlayer.stop() else scope.launch { play(q) }
                    }
                }
                note?.let { Text(it, style = RsType.caption, color = c.critical) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton("不是我", ActionKind.Secondary, Modifier.weight(1f)) { answer { repo.markNotMe(current.lineId) } }
                    ActionButton("是我", ActionKind.Primary, Modifier.weight(1f)) { answer { repo.markMe(current.lineId) } }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    if (index > 0) Back { index-- }
                    Link("听不清，跳过") { answer {} }
                }
            }
        }
    }
}

private fun playKey(q: VoiceprintQuestion) = "question-${q.lineId}"
private val askedAt = java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm", java.util.Locale.CHINA)

@Composable
private fun QuestionCard(q: VoiceprintQuestion, number: Int, total: Int, onPlay: () -> Unit) {
    val c = Rs.colors
    val playing = SamplePlayer.playingKey == playKey(q)
    RsCard(color = c.fill, padding = PaddingValues(16.dp)) {
        Text("$number / $total · ${java.time.Instant.ofEpochMilli(q.at).atZone(java.time.ZoneId.systemDefault()).format(askedAt)}",
            style = RsType.caption, color = c.textTertiary)
        Spacer(Modifier.height(8.dp))
        Text("“${q.text}”", style = RsType.body, color = c.text, maxLines = 4, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Spacer(Modifier.height(14.dp))
        Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(c.card)) {
            Box(Modifier.fillMaxWidth(if (playing) SamplePlayer.progress else 0f).height(4.dp).clip(CircleShape).background(c.accent))
        }
        Spacer(Modifier.height(12.dp))
        Pill(if (playing) "停止" else "再听一遍", filled = false, onClick = onPlay)
    }
}

@Composable
private fun Back(onClick: () -> Unit) = Link("点错了，回上一句", onClick)

@Composable
private fun Link(text: String, onClick: () -> Unit) = Text(text, style = RsType.subhead, color = Rs.colors.textSecondary, textAlign = TextAlign.Center,
    modifier = Modifier.springClick(onClick).padding(horizontal = 14.dp, vertical = 10.dp))

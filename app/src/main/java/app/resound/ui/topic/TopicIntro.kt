package app.resound.ui.topic

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.topic.TopicKind
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.springClick

/** 第一次打开专题时说明一次：专题是做什么的、各类型出什么结果、怎么用。看过（无论怎么关掉）不再出现。 */
@Composable
internal fun TopicIntro() {
    val prefs = LocalContext.current.getSharedPreferences("topic-intro", Context.MODE_PRIVATE)
    var open by remember { mutableStateOf(!prefs.getBoolean(SEEN, false)) }
    if (!open) return
    fun close() { prefs.edit().putBoolean(SEEN, true).apply(); open = false }
    val c = Rs.colors
    app.resound.ui.verify.RsSheet("专题录音是做什么的", onDismiss = ::close) {
        Text("开会、听课、访谈或者对着手机口述时，打开专题。这一整段会当作一件事来整理，结束后自动出一份成稿。",
            style = RsType.body, color = c.textSecondary)
        Heading("选哪种类型，出什么结果")
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.fill).padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            KINDS.forEach { (kind, text) ->
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = c.text)) { append(kind.title) }
                    append("  "); append(text)
                }, style = RsType.subhead, color = c.textSecondary)
            }
        }
        Text("类型选错了，进行中随时可以改；结束后也可以改了重新整理。", style = RsType.caption, color = c.textTertiary)
        Heading("怎么用")
        USAGE.forEach { Text("·  $it", style = RsType.subhead, color = c.textSecondary) }
        if (topicUsesPoints()) Text("·  $POINTS_NOTE", style = RsType.subhead, color = c.textSecondary)
        Spacer(Modifier.height(4.dp))
        app.resound.ui.verify.ActionButton("知道了", app.resound.ui.verify.ActionKind.Primary) { close() }
    }
}

/** 整理走官方服务时才扣点；用自己密钥的不提点数 */
@Composable
internal fun topicUsesPoints(): Boolean = app.resound.AppGraph.isLlmProvidersReady &&
    app.resound.AppGraph.llmProviders.activeId.collectAsStateWithLifecycle().value == app.resound.digest.OfficialLlmProvider.ID

/** 第一次用专题前，在开始按钮上方提醒一次扣点较多；点“知道了”或开始过一场后不再出现 */
@Composable
internal fun TopicPointsNote() {
    val prefs = LocalContext.current.getSharedPreferences("topic-intro", Context.MODE_PRIVATE)
    var noted by remember { mutableStateOf(prefs.getBoolean(POINTS_SEEN, false)) }
    if (noted || !topicUsesPoints()) return
    PointsNoteCard { pointsNoted(prefs); noted = true }
}

@Composable
internal fun PointsNoteCard(onDismiss: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.accentSoft).padding(start = 14.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(POINTS_NOTE, style = RsType.caption, color = c.text, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
        Text("知道了", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.accent,
            modifier = Modifier.springClick(onDismiss).padding(horizontal = 14.dp, vertical = 12.dp))
    }
}

internal fun topicPointsNoted(context: Context) = pointsNoted(context.getSharedPreferences("topic-intro", Context.MODE_PRIVATE))
private fun pointsNoted(prefs: android.content.SharedPreferences) = prefs.edit().putBoolean(POINTS_SEEN, true).apply()

private const val POINTS_SEEN = "points"
private const val POINTS_NOTE = "专题会整理得更细，扣的点数比平时多，录得越久扣得越多"

@Composable
private fun Heading(text: String) =
    Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = Rs.colors.text, modifier = Modifier.padding(top = 4.dp))

private const val SEEN = "seen"
private val KINDS = listOf(
    TopicKind.Meeting to "多人讨论。按说话人整理，先写结论，再列要点、决定、谁做什么、参与的人和关键原话。",
    TopicKind.Training to "一人主讲。不区分说话人，整理主题、要点、知识点、练习作业和讲师强调的话。",
    TopicKind.Call to "两人一来一回。分开写对方说的要点、约定的事、我要做的和对方要做的。",
    TopicKind.Script to "对着手机口述。出两份稿子：去掉口头语、理顺段落的整理版，和只补标点分段的原话版。",
    TopicKind.Normal to "不出纪要，只把这一段合成一件事，放进当天的记录。",
)
private val USAGE = listOf(
    "过程中点「★ 记一下」，纪要里会把这一段标为重点并展开",
    "结束后等转写完，会自动整理，不用一直开着",
    "可以预约到点自动开始；忘了点开始，也能事后选一段时间补建",
)

package app.resound.ui.skills

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.datetime.toKotlinLocalDate
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.skills.SkillCard
import app.resound.skills.SkillOrigin
import app.resound.skills.SkillRepository
import app.resound.skills.SkillRunResult
import app.resound.ui.ReportCopyActions
import app.resound.ui.showReportSummary
import app.resound.ui.skillCardCopyText
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 一张技能卡的详情：内容积木 + 重新生成 / 删除 */
@Composable
fun SkillCardSheet(card: SkillCard, repo: SkillRepository, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val skillExists = repo.skills.collectAsStateWithLifecycle().value.any { it.id == card.skillId }
    val local = repo as? app.resound.skills.LocalSkillRepository
    // 编辑后显示改过的版本；卡片本身来自上层，按 id 订阅最新值
    val flow = remember(card.id) { repo.card(card.id) }
    val live = flow.collectAsStateWithLifecycle(card).value ?: card
    var editing by remember { mutableStateOf(false) }
    val editable = live.fields.any { it.type != app.resound.skills.FieldType.Quotes }
    RsSheet(live.title, "${live.skillName} · ${cardTime(live)}", onDismiss = onDismiss,
        trailing = if (local != null && editable) ({
            Text("编辑", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).springClick { editing = true }.padding(horizontal = 8.dp, vertical = 4.dp))
        }) else null) {
        ReportCopyActions(blocks = { app.resound.ui.skillCardCopyBlocks(live) }) { skillCardCopyText(live) }
        SelectionContainer {
            Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                if (showReportSummary(live)) {
                    Text(live.summary, style = RsType.body, color = c.text,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(if (card.skillId == "weekly") weeklyBackground() else skillInk(card.icon).copy(alpha = 0.08f)).padding(14.dp))
                }
                SkillCardBody(live, quoteOpener(onDismiss))
            }
        }
        Spacer(Modifier.height(4.dp))
        // 后台生成：离开这里也不会中断，好了会发通知
        val key = card.skillId to card.date
        val gen = key in repo.generating.collectAsStateWithLifecycle().value
        val done = repo.generated.collectAsStateWithLifecycle().value[key]
        if (asked && !gen && done != null) note = when (done) {
            is SkillRunResult.Cards -> "已更新"
            is SkillRunResult.Nothing -> "没出新卡：${done.reason}"
            is SkillRunResult.Failed -> done.reason
        }
        note?.let { Text(it, style = RsType.subhead, color = c.textSecondary) }
        if (skillExists) ActionButton(if (gen) "后台生成中…好了会通知你" else "重新生成", ActionKind.Secondary, enabled = !gen) {
            asked = true; note = null
            repo.generate(card.skillId, card.date)
        }
        ActionButton(if (confirmDelete) "确定删除？以后不会再自动出这张卡" else "删除这张卡", ActionKind.Danger) {
            if (!confirmDelete) confirmDelete = true else { repo.deleteCard(card.id); onDismiss() }
        }
    }
    if (editing && local != null) EditCardSheet(live, { local.originalCard(card.id) }, { local.editCardFields(card.id, it) }) { editing = false }
}

/** 列表类字段在编辑框里一行一项 */
internal fun fieldText(type: app.resound.skills.FieldType, v: app.resound.skills.FieldValue?): String = when (type) {
    app.resound.skills.FieldType.Bullets, app.resound.skills.FieldType.Tags, app.resound.skills.FieldType.Checklist ->
        if (v != null && chaptered(v)) v.items.indices.groupBy { v.sections[it] }.entries.joinToString("\n\n") { (title, rows) -> "# $title\n" + rows.joinToString("\n") { v.items[it] } }
        else v?.items.orEmpty().joinToString("\n")
    app.resound.skills.FieldType.Number -> v?.number?.let { n -> if (n % 1.0 == 0.0) n.toLong().toString() else n.toString() }.orEmpty()
    app.resound.skills.FieldType.Rating -> v?.rating?.toString().orEmpty()
    else -> v?.text.orEmpty()
}

private fun chaptered(v: app.resound.skills.FieldValue) = v.items.isNotEmpty() && v.sections.size == v.items.size

/** 编辑框文字变回字段值；分了章的列表以“# ”开头的行是章节名，没改过的条目仍能点回原话；清单按原来的顺序沿用勾选状态，新加的未勾选 */
internal fun fieldValue(type: app.resound.skills.FieldType, text: String, old: app.resound.skills.FieldValue?): app.resound.skills.FieldValue {
    val base = old ?: app.resound.skills.FieldValue()
    val lines = text.lines().map { it.trim().removePrefix("•").removePrefix("-").trim() }.filter { it.isNotEmpty() }
    return when (type) {
        app.resound.skills.FieldType.Bullets, app.resound.skills.FieldType.Tags -> {
            val refs = base.items.zip(base.refs).toMap()
            val rows = mutableListOf<String>(); val titles = mutableListOf<String>()
            var title = ""
            for (line in lines) if (chaptered(base) && line.startsWith("#")) title = line.trimStart('#').trim() else { rows += line; titles += title }
            base.copy(items = rows, sections = if (chaptered(base)) titles else emptyList(), refs = if (refs.isEmpty()) emptyList() else rows.map { refs[it].orEmpty() })
        }
        app.resound.skills.FieldType.Checklist -> {
            val was = base.items.zip(base.checked + List(maxOf(0, base.items.size - base.checked.size)) { false }).toMap()
            val refs = base.items.zip(base.refs).toMap()
            base.copy(items = lines, checked = lines.map { was[it] ?: false }, refs = if (refs.isEmpty()) emptyList() else lines.map { refs[it].orEmpty() })
        }
        app.resound.skills.FieldType.Number -> base.copy(number = text.trim().toDoubleOrNull())
        app.resound.skills.FieldType.Rating -> base.copy(rating = text.trim().toIntOrNull()?.coerceIn(1, 5))
        else -> base.copy(text = text.trim().ifEmpty { null })
    }
}

/** 改技能卡：每一项都能改（原话引用除外）；改过的卡重新生成不会被覆盖，原稿可以找回 */
@Composable
internal fun EditCardSheet(card: SkillCard, original: suspend () -> SkillCard?,
                           save: suspend (Map<String, app.resound.skills.FieldValue>) -> Result<Unit>, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val fields = card.fields.filter { it.type != app.resound.skills.FieldType.Quotes }
    val texts = remember { androidx.compose.runtime.mutableStateMapOf<String, String>().apply { fields.forEach { put(it.key, fieldText(it.type, card.values[it.key])) } } }
    var failed by remember { mutableStateOf(false) }
    RsSheet("编辑卡片", "改过的卡重新生成不会被覆盖，会另出一张新卡。", onDismiss = onDismiss, fixedHeight = true) {
        fields.forEach { f ->
            Text(f.label, style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 6.dp))
            when (f.type) {
                app.resound.skills.FieldType.Rating -> Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                    (1..5).forEach { n ->
                        val on = texts[f.key] == n.toString()
                        Text("$n", style = RsType.subhead, color = if (on) c.onSelected else c.text,
                            modifier = Modifier.clip(androidx.compose.foundation.shape.CircleShape).background(if (on) c.selected else c.fill)
                                .springClick { texts[f.key] = n.toString() }.padding(horizontal = 14.dp, vertical = 8.dp))
                    }
                }
                else -> MultilineInput(texts[f.key].orEmpty(), when (f.type) {
                    app.resound.skills.FieldType.Bullets, app.resound.skills.FieldType.Tags, app.resound.skills.FieldType.Checklist ->
                        if (card.values[f.key]?.let(::chaptered) == true) "一行一项，# 开头的行是章节名" else "一行一项"
                    app.resound.skills.FieldType.Number -> "填数字"
                    else -> "可留空"
                }, single = f.type == app.resound.skills.FieldType.Text || f.type == app.resound.skills.FieldType.Number) { texts[f.key] = it }
            }
        }
        if (failed) Text("没保存成功，再试一次", style = RsType.subhead, color = c.warning)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
            ActionButton("恢复原稿", ActionKind.Secondary, Modifier.weight(1f)) {
                scope.launch {
                    original()?.let { o -> fields.forEach { f -> texts[f.key] = fieldText(f.type, o.values[f.key]) } }
                }
            }
            ActionButton("保存", ActionKind.Primary, Modifier.weight(1f)) {
                scope.launch {
                    val values = fields.associate { f -> f.key to fieldValue(f.type, texts[f.key].orEmpty(), card.values[f.key]) }
                    if (save(values).isSuccess) onDismiss() else failed = true
                }
            }
        }
    }
}

@Composable
private fun MultilineInput(value: String, hint: String, single: Boolean, onChange: (String) -> Unit) {
    val c = Rs.colors
    androidx.compose.foundation.text.BasicTextField(value, onChange, singleLine = single, maxLines = if (single) 1 else 8,
        textStyle = RsType.body.copy(color = c.text), cursorBrush = androidx.compose.ui.graphics.SolidColor(c.accent),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.fill).padding(horizontal = 16.dp, vertical = 14.dp),
        decorationBox = { inner -> androidx.compose.foundation.layout.Box { if (value.isEmpty()) Text(hint, style = RsType.body, color = c.textTertiary); inner() } })
}

/** 给某天手动生成：选一个技能，跑完显示结果 */
@Composable
fun MakeCardSheet(date: LocalDate, repo: SkillRepository, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val skills = repo.skills.collectAsStateWithLifecycle().value.filter { it.origin != SkillOrigin.Core }
    val generating by repo.generating.collectAsStateWithLifecycle()
    val generated by repo.generated.collectAsStateWithLifecycle()
    // 这次打开面板后点过的技能，才显示它的结果
    var asked by remember { mutableStateOf(emptySet<String>()) }
    val label = if (date == LocalDate.now()) "今天" else date.format(DateTimeFormatter.ofPattern("M月d日"))
    RsSheet("给$label 生成卡片", "选一个技能，用这天的记录在后台生成，好了会发通知；已有的同一张会更新。关着的技能也能手动生成。", onDismiss = onDismiss) {
        skills.forEach { s ->
            val busy = (s.id to date.toKotlinLocalDate()) in generating
            val outcome = generated[s.id to date.toKotlinLocalDate()]?.takeIf { s.id in asked && !busy }?.let { r ->
                when (r) {
                    is SkillRunResult.Cards -> "出了 ${r.cards.size} 张，已放进这天"
                    is SkillRunResult.Nothing -> "没出卡：${r.reason}"
                    is SkillRunResult.Failed -> r.reason
                }
            }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.fill)
                .springClick {
                    if (busy) return@springClick
                    asked = asked + s.id
                    repo.generate(s.id, date.toKotlinLocalDate())
                }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                SkillIcon(s.icon, 38.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.name, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
                    val sub = when {
                        busy -> "后台生成中…可以先去做别的，好了会通知你"
                        outcome != null -> outcome
                        else -> s.summary
                    }
                    Text(sub, style = RsType.caption, color = if (busy || outcome != null) skillInk(s.icon) else c.textSecondary, maxLines = 2)
                }
            }
        }
    }
}

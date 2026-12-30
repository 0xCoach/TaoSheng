package app.resound.ui.envsound

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import app.resound.R
import app.resound.envsound.EnvTag
import app.resound.envsound.EventSoundDetails
import app.resound.envsound.SoundSource
import app.resound.envsound.SpecialSound
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType

internal const val MEDIA_LABEL = "疑似媒体"
internal data class SoundBadge(val title: String, @DrawableRes val icon: Int? = null, val special: Boolean = false)

/** 详情与首页用同一组标签。狗叫与宠物共用一次提示，猫和狗同时出现时保留两者。 */
internal fun EventSoundDetails.badges(): List<SoundBadge> = buildList {
    if (sound.media) add(SoundBadge(MEDIA_LABEL, R.drawable.env_mini_tv))
    for (kind in sound.sounds) {
        val icon = when (kind) {
            SpecialSound.BabyCry -> R.drawable.env_mini_baby_cry
            SpecialSound.DogBark -> R.drawable.env_mini_dog
            else -> null
        }
        add(SoundBadge(kind.title, icon, special = true))
    }
    for (tag in sound.tags) when (tag) {
        EnvTag.Pet -> {
            val bark = SpecialSound.DogBark in sound.sounds
            val dog = SoundSource.Dog in sources
            val cat = SoundSource.Cat in sources
            if (dog && !bark) add(SoundBadge("小狗", R.drawable.env_mini_dog))
            if (cat) add(SoundBadge("小猫", R.drawable.env_mini_cat))
            if (!dog && !cat && !bark) add(SoundBadge(tag.title, R.drawable.env_mini_paw))
        }
        EnvTag.Traffic -> {
            val train = SoundSource.Train in sources
            val car = SoundSource.Vehicle in sources
            if (train) add(SoundBadge("列车声", R.drawable.env_mini_train))
            if (car) add(SoundBadge("车辆声", R.drawable.env_mini_car))
            if (!train && !car) add(SoundBadge("交通声", R.drawable.env_mini_traffic))
        }
        EnvTag.Water -> add(SoundBadge(tag.title, R.drawable.env_mini_water))
        EnvTag.Keyboard -> add(SoundBadge(tag.title, R.drawable.env_mini_keyboard))
        EnvTag.Music -> add(SoundBadge(tag.title, R.drawable.env_mini_music))
        else -> add(SoundBadge(tag.title))
    }
}

@Composable
internal fun EventSoundLine(badges: List<SoundBadge>, modifier: Modifier, crowded: Boolean) {
    val first = badges.first()
    val icon = first.icon
    // 只有地点、环境、应用同排时才按剩余空间收起文字，避免小屏只剩一个省略号。
    if (!crowded || icon == null) {
        SoundText(badges, modifier)
        return
    }
    val unit = with(LocalDensity.current) { RsType.caption.fontSize.toDp() }
    BoxWithConstraints(modifier) {
        if (maxWidth < unit * (first.title.length + 1.6f)) {
            Image(painterResource(icon), contentDescription = badges.joinToString("、") { it.title },
                modifier = Modifier.size(unit * 1.24f))
        } else {
            SoundText(badges)
        }
    }
}

@Composable
private fun SoundText(badges: List<SoundBadge>, modifier: Modifier = Modifier) {
    val line = remember(badges) {
        buildAnnotatedString {
            badges.take(2).forEachIndexed { index, badge ->
                if (index > 0) append(" · ")
                badge.icon?.let { appendInlineContent(it.toString()); append(" ") }
                append(badge.title)
            }
            if (badges.size > 2) append(" +" + (badges.size - 2))
        }
    }
    val icons = remember(badges) {
        badges.take(2).mapNotNull { it.icon }.associate { id ->
            id.toString() to InlineTextContent(Placeholder(1.24.em, 1.24.em, PlaceholderVerticalAlign.TextCenter)) {
                Image(painterResource(id), contentDescription = null, modifier = Modifier.fillMaxSize())
            }
        }
    }
    Text(line, modifier = modifier, inlineContent = icons, style = RsType.caption, color = Rs.colors.textTertiary,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EventSoundTags(badges: List<SoundBadge>, modifier: Modifier = Modifier) {
    val c = Rs.colors
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (badge in badges) {
            Row(Modifier.background(if (badge.special) c.accentSoft else c.fill, CircleShape)
                .padding(horizontal = 9.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                badge.icon?.let { Image(painterResource(it), contentDescription = null, modifier = Modifier.size(18.dp)) }
                Text(badge.title, style = RsType.caption, color = if (badge.special) c.accent else c.textSecondary)
            }
        }
    }
}

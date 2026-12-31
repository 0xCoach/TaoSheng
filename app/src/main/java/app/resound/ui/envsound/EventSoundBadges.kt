package app.resound.ui.envsound

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.resound.R
import app.resound.envsound.EnvTag
import app.resound.envsound.EventSoundDetails
import app.resound.envsound.SoundSource
import app.resound.envsound.SpecialSound
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType

internal const val MEDIA_LABEL = "疑似媒体"
internal data class SoundBadge(val title: String, @DrawableRes val icon: Int, val special: Boolean = false)

/** 详情与首页用同一组标签。狗叫与宠物共用一次提示，猫和狗同时出现时保留两者。 */
internal fun EventSoundDetails.badges(): List<SoundBadge> = buildList {
    if (sound.media) add(SoundBadge(MEDIA_LABEL, R.drawable.env_mini_tv))
    for (kind in sound.sounds) {
        val icon = when (kind) {
            SpecialSound.BabyCry -> R.drawable.env_mini_baby_cry
            SpecialSound.DogBark -> R.drawable.env_mini_dog
            SpecialSound.Knock -> R.drawable.env_mini_knock
            SpecialSound.Siren -> R.drawable.env_mini_siren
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
            when {
                train && !car -> add(SoundBadge("列车声", R.drawable.env_mini_train))
                car && !train -> add(SoundBadge("车辆声", R.drawable.env_mini_car))
                else -> add(SoundBadge("交通声", R.drawable.env_mini_traffic))
            }
        }
        EnvTag.Water -> add(SoundBadge(tag.title, R.drawable.env_mini_water))
        EnvTag.Keyboard -> add(SoundBadge(tag.title, R.drawable.env_mini_keyboard))
        EnvTag.Music -> add(SoundBadge(tag.title, R.drawable.env_mini_music))
        EnvTag.Rain -> add(SoundBadge(tag.title, R.drawable.env_mini_rain))
        EnvTag.Appliance -> add(SoundBadge(tag.title, R.drawable.env_mini_fan))
        EnvTag.Footsteps -> add(SoundBadge(tag.title, R.drawable.env_mini_steps))
        EnvTag.AlarmClock -> add(SoundBadge(tag.title, R.drawable.env_mini_alarm))
    }
}

/** 图标随整行点击打开事件详情，长按、多选和左滑也由事件行统一处理。 */
@Composable
internal fun EventSoundIcons(badges: List<SoundBadge>) {
    val description = remember(badges) { badges.joinToString("、", prefix = "环境音，") { it.title } }
    Row(Modifier.semantics { contentDescription = description }, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (badge in badges.take(2)) {
            Image(painterResource(badge.icon), contentDescription = null, modifier = Modifier.size(16.dp))
        }
    }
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
                Image(painterResource(badge.icon), contentDescription = null, modifier = Modifier.size(18.dp))
                Text(badge.title, style = RsType.caption, color = if (badge.special) c.accent else c.textSecondary)
            }
        }
    }
}

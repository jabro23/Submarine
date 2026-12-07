package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import app.submarine.core.*
import kotlin.math.roundToInt

internal val LocalNickTints=compositionLocalOf<Map<String,NickTint>> { emptyMap() }

internal fun readableNick(rgb:Int,background:Color):Color {
    val original=rgb or (0xff shl 24)
    val bg=background.copy(alpha=1f).toArgb()
    val towards=if(ColorUtils.calculateContrast(android.graphics.Color.WHITE,bg)>ColorUtils.calculateContrast(android.graphics.Color.BLACK,bg))
        android.graphics.Color.WHITE else android.graphics.Color.BLACK
    for(step in 0..20) {
        val candidate=ColorUtils.blendARGB(original,towards,step/20f)
        if(ColorUtils.calculateContrast(candidate,bg)>=4.5) return Color(candidate)
    }
    return Color(towards)
}

@Composable internal fun nickColor(actor:String?,background:Color=MaterialTheme.colorScheme.surface,fallback:Color=LocalContentColor.current):Color {
    val rgb=LocalNickTints.current[actor]?.rgb ?: -1
    return remember(rgb,background,fallback) { if(rgb<0) fallback else readableNick(rgb,background) }
}

@Composable internal fun Modifier.nickShimmer(actor:String?,background:Color=MaterialTheme.colorScheme.surface):Modifier {
    val tint=LocalNickTints.current[actor] ?: return this
    if(tint.mode==WordmarkMode.PLAIN) return this
    val base=if(tint.rgb>=0) tint.rgb else MaterialTheme.colorScheme.primary.toArgb()
    val colors=remember(base,background) {
        val hsv=FloatArray(3)
        android.graphics.Color.colorToHSV(base,hsv)
        List(36) { index ->
            val swatch=Color.hsv((hsv[0]+index*10)%360f,hsv[1].coerceAtLeast(.55f),hsv[2].coerceAtLeast(.65f))
            readableNick(swatch.toArgb(),background)
        }
    }
    val phase=rememberInfiniteTransition(label="Nick shimmer").animateFloat(0f,36f,
        infiniteRepeatable(tween(tint.seconds.coerceIn(2,20)*1000,easing=LinearEasing)),label="Nick hue")
    return graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        fun shade(offset:Int):Color {
            val t=phase.value
            val i=(t.toInt()+offset)%colors.size
            return lerp(colors[i],colors[(i+1)%colors.size],t-t.toInt())
        }
        if(tint.mode==WordmarkMode.SOLID) drawRect(shade(0),blendMode=BlendMode.SrcIn)
        else drawRect(Brush.horizontalGradient(listOf(shade(0),shade(5),shade(11))),blendMode=BlendMode.SrcIn)
    }
}

@Composable private fun PublishedNickname(name:String,photo:String,actor:String,tint:NickTint) {
    val background=MaterialTheme.colorScheme.secondaryContainer
    Surface(shape=RoundedCornerShape(22.dp),color=background) {
        Row(Modifier.fillMaxWidth().padding(16.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            app.submarine.Avatar(name,photo=photo,size=48.dp)
            Column(Modifier.weight(1f)) {
                Text(stringResource(LocalizedStrings.ui_current_nick),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                CompositionLocalProvider(LocalNickTints provides mapOf(actor to tint)) {
                    Text(name,Modifier.nickShimmer(actor,background),color=nickColor(actor,background),style=MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}

@Composable internal fun SecretAppearanceSettings(state:VaultState,ownId:String,setLogo:(WordmarkMode,Int)->Unit,setNick:(Int,WordmarkMode,Int)->Unit,disable:()->Unit) {
    SettingsHeading(stringResource(LocalizedStrings.ui_secret_clearance))
    Text(stringResource(LocalizedStrings.ui_overflow_of_submarine_inscription),style=MaterialTheme.typography.titleMedium)
    for((mode,label) in listOf(WordmarkMode.PLAIN to "Без перелива",WordmarkMode.GRADIENT to "Волна по буквам",WordmarkMode.SOLID to "Смена цвета всей надписи")) {
        RadioSetting(label,state.wordmarkMode==mode) { setLogo(mode,state.wordmarkSeconds) }
    }
    ExpandableSetting(state.wordmarkMode!=WordmarkMode.PLAIN,header={ ConnectionWordmark(app.submarine.net.ServiceAccess.GOOGLE,state.wordmarkMode,state.wordmarkSeconds,showDot=false) }) {
        var seconds by remember(state.wordmarkSeconds) { mutableIntStateOf(state.wordmarkSeconds) }
        Text(stringResource(LocalizedStrings.ui_duration_of_overflow_1_s_s, seconds))
        Slider(value=seconds.toFloat(),onValueChange={seconds=it.roundToInt()},valueRange=2f..20f,steps=17,
            onValueChangeFinished={setLogo(state.wordmarkMode,seconds)})
    }
    Text(stringResource(LocalizedStrings.ui_the_color_of_my_nick),style=MaterialTheme.typography.titleMedium)
    val published=state.nickTints[ownId] ?: NickTint()
    PublishedNickname(state.name,state.avatar,ownId,published)
    var tint by remember(published) { mutableStateOf(published) }
    var announcing by remember { mutableStateOf(false) }
    var demonstration by remember { mutableStateOf(false) }
    LaunchedEffect(published) { if(announcing) { demonstration=true; announcing=false } }
    val current=tint.rgb
    fun setTint(rgb:Int) { tint=tint.copy(rgb=rgb) }
    val bg=MaterialTheme.colorScheme.surfaceContainer
    val preview by animateColorAsState(if(current>=0) readableNick(current,bg) else MaterialTheme.colorScheme.onSurface,label="Nick preview")
    Surface(shape=RoundedCornerShape(20.dp),color=bg) {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            CompositionLocalProvider(LocalNickTints provides mapOf(ownId to tint)) {
                Text(state.name,Modifier.nickShimmer(ownId,bg),color=preview,style=MaterialTheme.typography.titleLarge)
            }
            val colors=listOf(0x328c81 to "Бирюза",0x497ad0 to "Лазурь",0x9161c4 to "Аметист",0xc65480 to "Роза",0xcb7132 to "Янтарь",0x539051 to "Зелень")
            for(row in colors.chunked(3)) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                row.forEach { (rgb,label) ->
                    val selected=current==rgb
                    Box(Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(if(selected) 2.dp else 1.dp,if(selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,RoundedCornerShape(14.dp))
                        .selectable(selected,role=Role.RadioButton,onClick={setTint(rgb)}).semantics { contentDescription=label },
                        contentAlignment=Alignment.Center) { Box(Modifier.size(24.dp).background(Color(rgb or (0xff shl 24)),CircleShape)) }
                }
            }
            var custom by remember { mutableStateOf(false) }
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick={custom=true}) { Text(stringResource(LocalizedStrings.ui_your_color)) }
                TextButton(enabled=current>=0 || tint.mode!=WordmarkMode.PLAIN,onClick={tint=NickTint(revision=published.revision)}) { Text(stringResource(LocalizedStrings.ui_drop_it)) }
            }
            ExpandableSetting(tint.mode!=WordmarkMode.PLAIN,header={
                Text(stringResource(LocalizedStrings.ui_the_nick_overflow),style=MaterialTheme.typography.titleSmall)
                for((mode,label) in listOf(WordmarkMode.PLAIN to "Без перелива",WordmarkMode.GRADIENT to "Волна по буквам",WordmarkMode.SOLID to "Смена цвета всего имени")) {
                    RadioSetting(label,tint.mode==mode) { tint=tint.copy(mode=mode,seconds=if(mode==WordmarkMode.PLAIN) 8 else tint.seconds) }
                }
            }) {
                var seconds by remember(tint.seconds) { mutableIntStateOf(tint.seconds) }
                Text(stringResource(LocalizedStrings.ui_duration_of_overflow_1_s_s, seconds))
                Slider(seconds.toFloat(),{seconds=it.roundToInt()},valueRange=2f..20f,steps=17,onValueChangeFinished={tint=tint.copy(seconds=seconds)})
            }
            if(custom) {
                AppearanceColorDialog(stringResource(LocalizedStrings.ui_his_nick_color),
                    if(current<0) preview.toArgb() else current,close={custom=false},apply={setTint(it);custom=false}) { rgb ->
                    Text(state.name,color=readableNick(rgb,MaterialTheme.colorScheme.surfaceContainerHigh),style=MaterialTheme.typography.titleLarge)
                }
            }
            Button(onClick={announcing=true; setNick(current,tint.mode,tint.seconds)},enabled=tint!=published,modifier=Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_announce_changes)) }
            if(demonstration) FrostedAlertDialog(onDismissRequest={demonstration=false},title={Text(stringResource(LocalizedStrings.ui_this_is_what_your_nickname_looks_like))},
                text={ PublishedNickname(state.name,state.avatar,ownId,published) },
                confirmButton={FilledTonalButton(onClick={demonstration=false},modifier=Modifier.fillMaxWidth()) {Text(stringResource(LocalizedStrings.ui_done))}})
        }
    }
    SettingsHint(stringResource(LocalizedStrings.ui_contacts_will_see_the_chosen_hue_after))
    var confirmReset by remember { mutableStateOf(false) }
    FilledTonalButton(onClick={confirmReset=true},modifier=Modifier.fillMaxWidth(),
        colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,contentColor=MaterialTheme.colorScheme.onErrorContainer)) {
        Text(stringResource(LocalizedStrings.ui_disable_the_secret_mode))
    }
    if(confirmReset) FrostedAlertDialog(onDismissRequest={confirmReset=false},title={Text(stringResource(LocalizedStrings.ui_bring_back_the_usual_design))},
        text={Text(stringResource(LocalizedStrings.ui_submarine_and_your_nickname_will_return_to))},
        confirmButton={Button(onClick={confirmReset=false; disable()}) {Text(stringResource(LocalizedStrings.ui_turn_off))}},
        dismissButton={TextButton(onClick={confirmReset=false}) {Text(stringResource(LocalizedStrings.ui_cancellation))}})
}

@Composable internal fun AppearanceColorDialog(title:String,initial:Int,close:()->Unit,apply:(Int)->Unit,preview:@Composable (Int)->Unit) {
    val hsv=remember(initial) { FloatArray(3).also { android.graphics.Color.colorToHSV(initial,it) } }
    var hue by remember(initial) { mutableFloatStateOf(hsv[0]) }
    var saturation by remember(initial) { mutableFloatStateOf(hsv[1]) }
    var value by remember(initial) { mutableFloatStateOf(hsv[2]) }
    val rgb=android.graphics.Color.HSVToColor(floatArrayOf(hue,saturation,value)) and 0xffffff
    FrostedAlertDialog(onDismissRequest=close,title={ Text(title) },text={ Column {
        preview(rgb)
        Text(stringResource(LocalizedStrings.ui_the_hue)); Slider(hue,{hue=it},valueRange=0f..359f)
        Text(stringResource(LocalizedStrings.ui_saturation)); Slider(saturation,{saturation=it})
        Text(stringResource(LocalizedStrings.ui_brightness)); Slider(value,{value=it})
    } },confirmButton={ Button(onClick={apply(rgb)}) { Text(stringResource(LocalizedStrings.ui_apply)) } },
        dismissButton={ TextButton(onClick=close) { Text(stringResource(LocalizedStrings.ui_cancellation)) } })
}

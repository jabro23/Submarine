package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.core.Animatable
import app.submarine.net.ServiceAccess
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.submarine.*
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.*

@Composable private fun ShortcutOrderDialog(state:VaultState,close:()->Unit,save:(List<String>)->Unit) {
    var draft by rememberSaveable { mutableStateOf(ArrayList(orderedShortcuts(state.shortcutOrder).map { it.name })) }
    val order=orderedShortcuts(draft)
    val previewScroll=rememberScrollState()
    val orderScroll=rememberScrollState()
    var dragging by remember { mutableStateOf<ChatShortcut?>(null) }
    var dragY by remember { mutableFloatStateOf(0f) }
    val rowHeight=56.dp
    val spacing=6.dp
    val icons=mapOf(ChatShortcut.CALL to Icons.Outlined.Call,ChatShortcut.VIDEO to Icons.Outlined.Videocam,
        ChatShortcut.PIN to Icons.Outlined.PushPin,ChatShortcut.FAVORITES to Icons.Outlined.Star,
        ChatShortcut.ATTACH to Icons.Outlined.AttachFile)
    val enabled=setOfNotNull(
        ChatShortcut.CALL.takeIf { state.callsEnabled },
        ChatShortcut.VIDEO.takeIf { state.callsEnabled && state.experimentalVideo && state.videoShortcut },
        ChatShortcut.PIN.takeIf { state.pinShortcut },
        ChatShortcut.FAVORITES.takeIf { state.favoriteShortcut },
        ChatShortcut.ATTACH.takeIf { state.attachmentShortcut })
    fun position(shortcut:ChatShortcut)=draft.indexOf(shortcut.name)
    fun place(shortcut:ChatShortcut,to:Int):Boolean {
        val from=position(shortcut)
        if(to !in draft.indices || from==to) return false
        draft=ArrayList(draft).apply { add(to,removeAt(from)) }
        return true
    }
    FrostedAlertDialog(onDismissRequest=close,title={Text(stringResource(LocalizedStrings.ui_order_of_buttons))},text={
        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Surface(shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.secondaryContainer) {
                Row(Modifier.fillMaxWidth().padding(10.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(stringResource(LocalizedStrings.ui_dialogue),Modifier.weight(1f),style=MaterialTheme.typography.titleSmall,maxLines=1)
                    Box(Modifier.widthIn(max=96.dp).horizontalEdgeFade(previewScroll).horizontalScroll(previewScroll)) {
                        val shown=order.filter { it in enabled }
                        Box(Modifier.width(48.dp*shown.size).height(48.dp)) {
                            ChatShortcut.entries.filter { it in enabled }.forEach { shortcut -> key(shortcut) {
                                val x by animateDpAsState(48.dp*shown.indexOf(shortcut),tween(200),label="Preview shortcut position")
                                Icon(icons.getValue(shortcut),shortcut.title,Modifier.offset(x=x).size(48.dp).padding(13.dp))
                            } }
                        }
                    }
                    Icon(Icons.Outlined.MoreVert,stringResource(LocalizedStrings.ui_dialogue_menu),Modifier.size(32.dp).padding(6.dp))
                }
            }
            Text(stringResource(LocalizedStrings.ui_pull_three_bars_the_buttons_go_from),style=MaterialTheme.typography.bodySmall)
            val step=rowHeight+spacing
            val stepPx=with(androidx.compose.ui.platform.LocalDensity.current) { step.toPx() }
            Box(Modifier.fillMaxWidth().heightIn(max=332.dp).shortcutOrderFade().verticalScroll(orderScroll)) {
                Box(Modifier.fillMaxWidth().height(step*order.size-spacing+24.dp).padding(vertical=12.dp)) {
                ChatShortcut.entries.forEach { shortcut -> key(shortcut) {
                    val picked=dragging==shortcut
                    val index=order.indexOf(shortcut)
                    val shift by androidx.compose.animation.core.animateFloatAsState(
                        if(picked) dragY else index*stepPx,
                        if(picked) androidx.compose.animation.core.snap() else tween(190),label="Shortcut position")
                    Surface(
                        modifier=Modifier.zIndex(if(picked) 1f else 0f)
                            .offset { IntOffset(0,shift.roundToInt()) },
                        shape=RoundedCornerShape(16.dp),
                        color=if(picked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                        border=BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant),
                        shadowElevation=if(picked) 5.dp else 0.dp
                    ) {
                        Row(Modifier.fillMaxWidth().height(rowHeight).padding(start=12.dp),
                            horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                            Icon(icons.getValue(shortcut),null,Modifier.size(20.dp),tint=MaterialTheme.colorScheme.primary)
                            Column(Modifier.weight(1f)) {
                                Text(shortcut.title,style=MaterialTheme.typography.labelLarge,maxLines=1,
                                    overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                if(shortcut !in enabled) Text(stringResource(LocalizedStrings.ui_hidden),style=MaterialTheme.typography.labelSmall)
                            }
                            Box(Modifier.size(48.dp).semantics {
                                contentDescription="Перетащить: ${shortcut.title}"
                                customActions=buildList {
                                    if(index>0) add(CustomAccessibilityAction("Выше") { place(shortcut,index-1) })
                                    if(index<order.lastIndex) add(CustomAccessibilityAction("Ниже") { place(shortcut,index+1) })
                                }
                            }.pointerInput(shortcut,stepPx) {
                                fun finish() { dragging=null }
                                detectDragGestures(onDragStart={dragY=position(shortcut)*stepPx; dragging=shortcut},
                                    onDragEnd=::finish,onDragCancel=::finish) { change,delta ->
                                    change.consume()
                                    dragY=(dragY+delta.y).coerceIn(-stepPx*.65f,(ChatShortcut.entries.lastIndex+.65f)*stepPx)
                                    place(shortcut,(dragY/stepPx).roundToInt().coerceIn(ChatShortcut.entries.indices))
                                }
                            },contentAlignment=Alignment.Center) { Icon(Icons.Outlined.Menu,null) }
                        }
                    }
                }
                } }
            }
        }
    },confirmButton={Button(onClick={save(draft)}) {Text(stringResource(LocalizedStrings.ui_done))}},dismissButton={TextButton(onClick=close) {Text(stringResource(LocalizedStrings.ui_cancellation))}})
}

private fun Modifier.shortcutOrderFade() = graphicsLayer {
    compositingStrategy=CompositingStrategy.Offscreen
}.drawWithCache {
    val edge=minOf(14.dp.toPx(),size.height/2)
    val top=Brush.verticalGradient(listOf(Color.Transparent,Color.Black),0f,edge)
    val bottom=Brush.verticalGradient(listOf(Color.Black,Color.Transparent),size.height-edge,size.height)
    onDrawWithContent {
        drawContent()
        if(edge>0) {
            drawRect(top,size=Size(size.width,edge),blendMode=BlendMode.DstIn)
            drawRect(bottom,topLeft=Offset(0f,size.height-edge),size=Size(size.width,edge),blendMode=BlendMode.DstIn)
        }
    }
}

@Composable fun HelmIcon() {
    val color = MaterialTheme.colorScheme.onPrimary
    Canvas(Modifier.size(32.dp).semantics { contentDescription = "Настройки" }) {
        val r = size.minDimension*.31f
        drawCircle(color,r,style = Stroke(2.dp.toPx()))
        drawCircle(color,3.dp.toPx())
        repeat(8) { val angle = it*Math.PI/4; val end = Offset(center.x+(kotlin.math.cos(angle)*size.width*.46).toFloat(),center.y+(kotlin.math.sin(angle)*size.height*.46).toFloat()); drawLine(color,center,end,2.dp.toPx(),StrokeCap.Round) }
    }
}
internal val settingsTextInset = 8.dp

@Composable internal fun ExpandableSetting(
    expanded:Boolean,
    spacing:androidx.compose.ui.unit.Dp=12.dp,
    header:@Composable ()->Unit,
    details:@Composable ColumnScope.()->Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(spacing)) { header() }
        AnimatedVisibility(expanded,
            enter=expandVertically(tween(240),expandFrom=Alignment.Top)+fadeIn(tween(180)),
            exit=shrinkVertically(tween(220),shrinkTowards=Alignment.Top)+fadeOut(tween(160))) {
            Column(Modifier.fillMaxWidth().padding(top=spacing),verticalArrangement=Arrangement.spacedBy(spacing),content=details)
        }
    }
}

internal fun settingsHintColor(scheme:ColorScheme)=lerp(scheme.onSurfaceVariant,scheme.onSurface,.12f)

@Composable internal fun SettingsHint(text:String) {
    Text(text,Modifier.padding(horizontal=settingsTextInset),style=MaterialTheme.typography.bodySmall,color=settingsHintColor(MaterialTheme.colorScheme))
}

@Composable fun SettingsHeading(title: String) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp,bottom = 8.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title,Modifier.padding(horizontal=settingsTextInset),color = MaterialTheme.colorScheme.primary,style = MaterialTheme.typography.titleMedium,fontWeight = FontWeight.Bold)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
    }
}
@Composable fun SettingsHome(open: (String)->Unit) {
    val scroll=rememberScrollState()
    val context=LocalContext.current
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(LocalizedStrings.ui_settings),style = MaterialTheme.typography.headlineLarge)
        Text(stringResource(LocalizedStrings.ui_your_part_of_the_ocean),color = MaterialTheme.colorScheme.onSurfaceVariant)
        listOf(Triple("quick",stringResource(LocalizedStrings.ui_quick_setup),stringResource(LocalizedStrings.ui_connection_and_permissions)),Triple("profile",stringResource(LocalizedStrings.ui_profile),stringResource(LocalizedStrings.ui_photo_name_and_status)),Triple("general",stringResource(LocalizedStrings.ui_general),stringResource(LocalizedStrings.ui_chats_privacy_and_storage)),Triple("appearance",stringResource(LocalizedStrings.ui_appearance),stringResource(LocalizedStrings.ui_subject_fonts_and_background)),Triple("notifications",stringResource(LocalizedStrings.ui_notifications),stringResource(LocalizedStrings.ui_messages_calls_and_work_in_the_background)),Triple("calls",stringResource(LocalizedStrings.ui_calls),stringResource(LocalizedStrings.ui_video_recording_and_incoming_calls)),Triple("network",stringResource(LocalizedStrings.ui_connection),stringResource(LocalizedStrings.ui_yandex_disk_and_the_queue_of_sending)),Triple("about",stringResource(LocalizedStrings.ui_about),stringResource(LocalizedStrings.ui_submarine_opportunities_and_authors))).forEach { (key,title,subtitle) ->
            Surface(onClick = { open(key) },shape = RoundedCornerShape(24.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(Modifier.fillMaxWidth().padding(22.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Icon(when(key) { "profile" -> Icons.Outlined.PersonOutline; "quick" -> Icons.Outlined.Checklist; "appearance" -> Icons.Outlined.Palette; "notifications" -> Icons.Outlined.Notifications; "general" -> Icons.Outlined.Tune; "calls" -> Icons.Outlined.Call; "about" -> Icons.Outlined.Info; else -> Icons.Outlined.CellTower },null,tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(6.dp)) { Text(title,style = MaterialTheme.typography.titleMedium); Text(subtitle,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Icon(Icons.Outlined.ChevronRight,null)
                }
            }
        }
        SettingsActionButton(stringResource(LocalizedStrings.app_language)) {
            val settings=if(android.os.Build.VERSION.SDK_INT>=33) {
                Intent(android.provider.Settings.ACTION_APP_LOCALE_SETTINGS,Uri.fromParts("package",context.packageName,null))
            } else Intent(android.provider.Settings.ACTION_LOCALE_SETTINGS)
            runCatching { context.startActivity(settings) }.onFailure {
                context.startActivity(Intent(android.provider.Settings.ACTION_LOCALE_SETTINGS))
            }
        }
    }
}
@Composable internal fun Toggle(label:String,value:Boolean,enabled:Boolean=true,change:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .toggleable(value=value,enabled=enabled,role=Role.Switch,onValueChange=change)
        .heightIn(min=48.dp).padding(horizontal=settingsTextInset),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(label,Modifier.weight(1f))
        Switch(checked=value,onCheckedChange=null,enabled=enabled)
    }
}

@Composable internal fun RadioSetting(label:String,selected:Boolean,enabled:Boolean=true,choose:()->Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .selectable(selected=selected,enabled=enabled,role=Role.RadioButton,onClick=choose)
        .heightIn(min=48.dp).padding(horizontal=settingsTextInset),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(label,Modifier.weight(1f),color=if(enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurface.copy(alpha=0.38f))
        RadioButton(selected=selected,onClick=null,enabled=enabled)
    }
}
@Composable fun CallSettings(repo: Repository,state: VaultState) {
    val scope=rememberCoroutineScope()
    val feedback=LocalSettingsFeedback.current
    val scroll=rememberScrollState()
    fun action(block:suspend ()->Unit) {
        scope.launch {
            try { block() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { feedback(e.message ?: "Не удалось сохранить настройку",false) }
        }
    }
    Column(Modifier.fillMaxSize().imePadding().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(stringResource(LocalizedStrings.ui_calls),style=MaterialTheme.typography.headlineLarge)
        ExpandableSetting(state.callsEnabled,header={
            Toggle(stringResource(LocalizedStrings.ui_support_for_video_and_audio_calls),state.callsEnabled) { enabled -> action { repo.setCallsEnabled(enabled) } }
            SettingsHint(stringResource(LocalizedStrings.ui_when_you_turn_off_the_call_buttons))
        }) {
            SettingsHeading(stringResource(LocalizedStrings.ui_record_of_the_conversation))
            Toggle(stringResource(LocalizedStrings.ui_recording_calls),state.callRecordingEnabled) { enabled -> action { repo.setCallRecordingEnabled(enabled) } }
            SettingsHint(stringResource(LocalizedStrings.ui_the_record_conversation_button_will_appear_during))
            SettingsHeading(stringResource(LocalizedStrings.ui_video_2))
            ExpandableSetting(state.experimentalVideo,header={
            Toggle(stringResource(LocalizedStrings.ui_video_link),state.experimentalVideo) { enabled -> action {repo.experimentalVideo(enabled)} }
            SettingsHint(stringResource(LocalizedStrings.ui_video_is_on_by_default_when_you))
            }) {
                Toggle(stringResource(LocalizedStrings.ui_turn_on_the_camera_when_responding_to),state.answerWithCamera) { action {repo.answerWithCamera(it)} }
                Toggle(stringResource(LocalizedStrings.ui_loud_communication_when_incoming_video),state.incomingVideoSpeaker) { enabled -> action { repo.incomingVideoSpeaker(enabled) } }
                SettingsHint(stringResource(LocalizedStrings.ui_with_incoming_video_the_speakerphone_only_turns))
            }
            CallNetworkNotice()
            CallAlertPreferences()
            IncomingCallSettings()
            VkTurnSettings()
        }
    }
}

@Composable fun GeneralSettings(repo: Repository,state: VaultState,appearance:Boolean=false) {
    val context = LocalContext.current; val scope = rememberCoroutineScope(); val scroll = rememberScrollState()
    val feedback=LocalSettingsFeedback.current; var busy by remember { mutableStateOf(false) }
    var targetList by rememberSaveable { mutableStateOf(true) }
    fun action(block: suspend ()->Unit) { scope.launch { busy = true; try { block() } catch(e: CancellationException) { throw e } catch(e: Exception) { feedback(e.message ?: "Не удалось сохранить настройку",false) } finally { busy = false } } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if(uri != null) action { repo.wallpaper(targetList,uri) } }
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) action { repo.importFont(uri) }
    }
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if(appearance) "Оформление" else "Основные",style = MaterialTheme.typography.headlineLarge)
        if(appearance) {
        SettingsHeading(stringResource(LocalizedStrings.ui_theme))
        val themeMode = if(state.themeMode == "legacy") { if(state.dark) "dark" else "light" } else state.themeMode
        for((mode,label) in listOf("system" to "Как в системе","light" to "Светлая","dark" to "Тёмная")) {
            RadioSetting(label,themeMode==mode) { action { repo.themeMode(mode) } }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_submarine_animation))
        RadioSetting("Упрощённая", !state.detailedSubmarine) { action { repo.detailedSubmarine(false) } }
        RadioSetting("Детализированная", state.detailedSubmarine) { action { repo.detailedSubmarine(true) } }
        app.submarine.widget.WidgetSettingsEntry()
        SettingsHeading(stringResource(LocalizedStrings.ui_holiday_decoration))
        HolidayMode.entries.forEach { mode ->
            RadioSetting(mode.title,state.holiday.mode==mode) { action { repo.holidayAppearance { it.copy(mode=mode) } } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_the_car_includes_registration_from_december_1))
        AnimatedVisibility(state.holiday.mode!=HolidayMode.OFF) {
            val preview=if(state.holiday.mode==HolidayMode.AUTO) HolidayAppearance(mode=HolidayMode.CUSTOM,style=GarlandStyle.COLOR) else state.holiday
            Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier=Modifier.fillMaxWidth().cardBackdrop(20.dp)) {
                Column(Modifier.padding(12.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                    HolidayGarland(preview)
                    Box(Modifier.padding(top=10.dp,bottom=3.dp).size(58.dp)) {
                        ConnectionSubmarine(ServiceAccess.GOOGLE,Modifier.fillMaxSize(),state.detailedSubmarine)
                        SantaSubmarineHat(preview,Modifier.align(Alignment.TopEnd).offset(x=7.dp,y=(-20).dp).size(41.dp,37.dp))
                    }
                }
            }
        }
        AnimatedVisibility(state.holiday.mode==HolidayMode.CUSTOM) {
            Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                SettingsHeading(stringResource(LocalizedStrings.ui_garland))
                GarlandStyle.entries.forEach { style ->
                    RadioSetting(style.title,state.holiday.style==style) { action { repo.holidayAppearance { it.copy(style=style) } } }
                }
                SettingsHeading(stringResource(LocalizedStrings.ui_garland_regime))
                GarlandMotion.entries.forEach { motion ->
                    RadioSetting(motion.title,state.holiday.motion==motion) { action { repo.holidayAppearance { it.copy(motion=motion) } } }
                }
                Toggle(stringResource(LocalizedStrings.ui_santa_s_cap_on_the_sub),state.holiday.hat) { hat -> action { repo.holidayAppearance { it.copy(hat=hat) } } }
            }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_interface_blurring))
        Toggle(stringResource(LocalizedStrings.ui_turn_on_the_blur),state.interfaceBlurEnabled) { enabled -> action { repo.interfaceBlurEnabled(enabled) } }
        AnimatedVisibility(state.interfaceBlurEnabled) {
            Column {
                var radius by remember(state.interfaceBlur) { mutableFloatStateOf(state.interfaceBlur) }
                Text(stringResource(LocalizedStrings.ui_strength_of_blur_1_s, radius.toInt()),style=MaterialTheme.typography.labelLarge)
                Slider(radius,{radius=it},onValueChangeFinished={ action { repo.interfaceBlur(radius) } },valueRange=0f..24f,
                    steps=23)
                Toggle(stringResource(LocalizedStrings.ui_blurring_the_background_of_message_substrates),state.blurMessageBubbles) { enabled -> action { repo.blurMessageBubbles(enabled) } }
                SettingsHint(stringResource(LocalizedStrings.ui_the_blur_works_on_screens_with_a))
            }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_cards_on_the_chat_list))
        var opacity by remember(state.chatCardOpacity) { mutableFloatStateOf(state.chatCardOpacity) }
        Text(stringResource(LocalizedStrings.ui_opacity_1_s, (opacity*100).toInt()))
        Slider(value=opacity,onValueChange={opacity=it},onValueChangeFinished={action { repo.chatCardOpacity(opacity) }},valueRange=.2f..1f)
        SettingsHeading(stringResource(LocalizedStrings.ui_the_shape_of_message_bubbles))
        for((style,label) in listOf(BubbleStyle.ROUND to "Округлые",BubbleStyle.CORNER to "С уголком",BubbleStyle.GROUPED to "По автору")) {
            RadioSetting(label,state.bubbleStyle==style) { action { repo.bubbleStyle(style) } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_in_author_s_mode_the_adjacent_messages))
        ExpandableSetting(state.mergeMinuteMessages,header={
            Toggle(stringResource(LocalizedStrings.ui_combine_messages_in_a_minute),state.mergeMinuteMessages) { enabled -> action { repo.mergeMinuteMessages(enabled) } }
        }) {
            Toggle(stringResource(LocalizedStrings.ui_show_the_time_of_each_message),state.showEachMessageTime) { enabled -> action { repo.showEachMessageTime(enabled) } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_in_a_common_plaque_one_author_s))
        SettingsHeading(stringResource(LocalizedStrings.ui_reactions))
        Toggle(stringResource(LocalizedStrings.ui_major_reactions),state.largeReactions) { enabled -> action { repo.largeReactions(enabled) } }
        SettingsHeading(stringResource(LocalizedStrings.ui_status_of_delivery_of_messages))
        Toggle(stringResource(LocalizedStrings.ui_showing_waiting_to_be_sent),state.showPendingCount) { enabled -> action { repo.showPendingCount(enabled) } }
        for(mode in listOf("Расширенный","Пузырьки","Галочки")) {
            RadioSetting(mode,state.deliveryMode==mode) { action { repo.deliveryMode(mode) } }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_font_and_readability))
        var textScale by remember(state.fontScale) { mutableFloatStateOf(state.fontScale) }
        Text(stringResource(LocalizedStrings.ui_text_size_1_s, (textScale*100).toInt()),Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleSmall)
        Slider(value = textScale,onValueChange = { textScale = it },onValueChangeFinished = { action { repo.typography(textScale,state.fontStyle,state.boldText) } },valueRange = 1f..1.6f,steps = 5)
        for(pair in listOf("system" to "Системный","sans" to "Без засечек","serif" to "С засечками","mono" to "Моноширинный").chunked(2)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { (style,label) -> FilterChip(selected = state.fontStyle == style,onClick = { action { repo.typography(state.fontScale,style,state.boldText) } },modifier = Modifier.weight(1f),label = { Text(label) }) }
            }
        }
        if (state.customFontStyle.isNotEmpty()) RadioSetting(state.customFontName, state.fontStyle == state.customFontStyle) {
            action { repo.typography(state.fontScale, state.customFontStyle, state.boldText) }
        }
        SettingsActionButton(if (state.customFontStyle.isEmpty()) "Выбрать файл шрифта" else "Заменить файл шрифта") {
            fontPicker.launch(arrayOf("*/*"))
        }
        SettingsHint(stringResource(LocalizedStrings.ui_ttf_and_otf_fonts_are_supported))
        Toggle(stringResource(LocalizedStrings.ui_more_bold_text),state.boldText) { action { repo.typography(state.fontScale,state.fontStyle,it) } }
        SubmarineTheme(resolvedDark(state),state.themePalette,textScale,state.fontStyle,state.boldText) {
            Surface(shape = RoundedCornerShape(18.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(LocalizedStrings.app_slogan),style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(LocalizedStrings.ui_12_30_disc_delivered_read),style = MaterialTheme.typography.labelSmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_size_is_applied_to_messages_statuses_and))
        TextButton(onClick = { action { repo.typography(1f,"system",false) } }) { Text(stringResource(LocalizedStrings.ui_return_the_standard_font)) }
        val dark = resolvedDark(state)
        Text(stringResource(LocalizedStrings.ui_color_palette),Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleSmall)
        for(pair in themePalettes.chunked(2)) Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            pair.forEach { palette -> FilterChip(selected = state.themePalette == palette.id,onClick = { action { repo.palette(palette.id) } },modifier = Modifier.weight(1f),
                leadingIcon = { Canvas(Modifier.size(18.dp)) { drawCircle(if(dark) palette.night else palette.day) } },label = { Text(palette.name) }) }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_each_palette_has_its_own_colors_for))
        for(list in listOf(true,false)) {
            val key = if(list) state.listWallpaper else state.chatWallpaper
            Surface(shape = RoundedCornerShape(20.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if(list) "Фон списка чатов" else "Фон переписки",style = MaterialTheme.typography.titleSmall)
                    AnimatedVisibility(key.isNotEmpty()) {
                        Box(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surface).semantics {
                                contentDescription=if(list) "Предпросмотр фона списка чатов" else "Предпросмотр фона переписки"
                            }) {
                            SceneWallpaper(repo,key,brightness=state.wallpaperBrightness[if(list) "list" else "chat"] ?: .45f)
                        }
                    }
                    if(key.isNotEmpty()) WallpaperLightSlider("Яркость",state.wallpaperBrightness[if(list) "list" else "chat"] ?: .45f) {
                        action { repo.wallpaperBrightness(if(list) "list" else "chat",it) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !busy,onClick = { targetList = list; picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text(if(key.isEmpty()) "Выбрать фото" else "Изменить") }
                        AnimatedVisibility(key.isNotEmpty()) { TextButton(enabled = !busy,onClick = { action { repo.wallpaper(list,null) } }) { Text(stringResource(LocalizedStrings.ui_put_it_away)) } }
                    }
                }
            }
        }
        Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(stringResource(LocalizedStrings.ui_background_groups),style=MaterialTheme.typography.titleSmall)
                WallpaperLightSlider("Яркость",state.wallpaperBrightness["group"] ?: .45f) {
                    action { repo.wallpaperBrightness("group",it) }
                }
            }
        }
        Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                val opacity=state.conversationPanelOpacity
                var transparency by remember(opacity) { mutableFloatStateOf(1f-opacity) }
                Text(stringResource(LocalizedStrings.ui_transparency_of_correspondence_panels_1_s, (transparency*100).roundToInt()),style=MaterialTheme.typography.titleSmall)
                Text(stringResource(LocalizedStrings.ui_status_bar_hat_input_field_and_navigation),
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(transparency,{transparency=it},onValueChangeFinished={ action { repo.conversationPanelOpacity(1f-transparency) } })
            }
        }
        AnimatedVisibility(state.secretAppearance) { Column(verticalArrangement=Arrangement.spacedBy(12.dp)) { SecretAppearanceSettings(state,repo.identity.id,
            setLogo={ mode,seconds -> action { repo.wordmark(mode,seconds) } },setNick={ rgb,mode,seconds -> action { repo.nickTint(rgb,mode,seconds) } },
            disable={action { repo.resetSecretAppearance(); feedback("Обычное оформление восстановлено",true) }}) } }
        } else {
        SettingsHeading(stringResource(LocalizedStrings.ui_chat_list))
        Toggle(stringResource(LocalizedStrings.ui_showing_contact_folders),state.showContactFolders) { action { repo.showContactFolders(it) } }
        Toggle(stringResource(LocalizedStrings.ui_showing_save),state.showSavedChat) { show -> action { repo.setShowSavedChat(show) } }
        SettingsHint(stringResource(LocalizedStrings.ui_hiding_or_returning_personal_chat_in_the))
        AnimatedVisibility(state.callsEnabled && state.experimentalVideo) {
            Toggle(stringResource(LocalizedStrings.ui_separate_video_call_button),state.videoShortcut) { enabled -> action { repo.videoShortcut(enabled) } }
        }
        Toggle(stringResource(LocalizedStrings.ui_chosen_button_in_dialogues),state.favoriteShortcut) { enabled -> action { repo.setFavoriteShortcut(enabled) } }
        Toggle(stringResource(LocalizedStrings.ui_the_anchoring_button_in_the_dialogues),state.pinShortcut) { enabled -> action { repo.setPinShortcut(enabled) } }
        SettingsHint(stringResource(LocalizedStrings.ui_the_buttons_lead_to_the_last_message))
        SettingsHeading(stringResource(LocalizedStrings.ui_location_of_the_paper_clip))
        RadioSetting("Рядом с эмодзи",!state.attachmentShortcut && !state.attachmentInsideComposer) {
            action { repo.setAttachmentShortcut(false); repo.setAttachmentInsideComposer(false) }
        }
        RadioSetting("В шапке переписки",state.attachmentShortcut) { action { repo.setAttachmentShortcut(true) } }
        RadioSetting("Внутри поля ввода",state.attachmentInsideComposer && !state.attachmentShortcut) { action { repo.setAttachmentInsideComposer(true) } }
        SettingsHint(stringResource(LocalizedStrings.ui_in_groups_the_paperclip_is_in_the))
        var reorder by rememberSaveable { mutableStateOf(false) }
        OutlinedButton(onClick={reorder=true},shape=RoundedCornerShape(18.dp)) { Text(stringResource(LocalizedStrings.ui_order_of_buttons_in_the_dialogue_cap)) }
        if(reorder) ShortcutOrderDialog(state,close={reorder=false},save={ order ->
            action { repo.setShortcutOrder(order); reorder=false }
        })
        Toggle(stringResource(LocalizedStrings.ui_additional_commands_when_touching),state.extraQuickActions) { action { repo.setExtraQuickActions(it) } }
        SettingsHint(stringResource(LocalizedStrings.ui_adds_selection_and_message_commands_to_the))
        SettingsHeading(stringResource(LocalizedStrings.ui_audioplayer))
        val originMode=AudioNotice.supportsOrigin && state.originAudioPlayer
        RadioSetting("Классическое управление Android",!originMode) {
            action { repo.originAudioPlayer(false); SharedAudio.refreshNotice() }
        }
        ExpandableSetting(originMode,header={
        RadioSetting("Пространство Origin",originMode,enabled=AudioNotice.supportsOrigin) {
            action { repo.originAudioPlayer(true); SharedAudio.refreshNotice() }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_for_compatible_phones_vivo_and_iqoo_with))
        }) {
            SettingsHeading(stringResource(LocalizedStrings.ui_on_the_right_in_a_folded_capsule))
            OriginCaption.entries.forEach { option ->
                val label = when (option) {
                    OriginCaption.APP_NAME -> "Имя приложения"
                    OriginCaption.REMAINING -> "Оставшееся время"
                    OriginCaption.NONE -> "Ничего"
                }
                RadioSetting(label, state.originCaption == option) {
                    action { repo.originCaption(option); SharedAudio.refreshNotice() }
                }
            }
        }
        Toggle(stringResource(LocalizedStrings.ui_automatically_include_the_following_audio_attachment),state.autoNextAudio) { action {repo.autoNextAudio(it)} }
        Toggle(stringResource(LocalizedStrings.ui_replaying),state.repeatAudio) { action {repo.repeatAudio(it)} }
        Toggle(stringResource(LocalizedStrings.ui_voice_communications),state.voiceMessages) { action {repo.voiceMessages(it)} }
        Toggle(stringResource(LocalizedStrings.ui_video_messages),state.videoCircles) { action { repo.videoCircles(it) } }
        AnimatedVisibility(state.voiceMessages || state.videoCircles) {
            SettingsHint(stringResource(if(state.voiceMessages && state.videoCircles && context.packageManager
                    .hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY))
                LocalizedStrings.recording_gesture_switch else LocalizedStrings.recording_gesture_hold))
        }
        AnimatedVisibility(state.videoCircles,enter=expandVertically(tween(225))+fadeIn(tween(180)),
            exit=shrinkVertically(tween(210))+fadeOut(tween(160))) {
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Toggle(stringResource(LocalizedStrings.ui_record_a_video_circle_while_holding_the),state.holdVideoCircle,enabled=state.videoCircles) {
                    action { repo.holdVideoCircle(it) }
                }
                Text(stringResource(LocalizedStrings.ui_video_circles),Modifier.padding(start=settingsTextInset),style=MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth().selectableGroup(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    VideoPortholeStyle.entries.forEach { style ->
                        val selected=state.videoPorthole==style
                        val shape=RoundedCornerShape(16.dp)
                        Surface(Modifier.weight(1f).clip(shape).selectable(selected=selected,role=Role.RadioButton,
                            onClick={action {repo.videoPorthole(style)}}),shape=shape,
                            color=if(selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            border=BorderStroke(1.dp,if(selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) {
                            Column(Modifier.padding(horizontal=4.dp,vertical=10.dp),horizontalAlignment=Alignment.CenterHorizontally,
                                verticalArrangement=Arrangement.spacedBy(5.dp)) {
                                Box(Modifier.size(48.dp).clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(Brush.linearGradient(listOf(Color(0xff285069),Color(0xff142e44))))) {
                                    VideoPorthole(style,Modifier.fillMaxSize())
                                }
                                Text(style.title,style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                Text(stringResource(LocalizedStrings.ui_video_circle_bubbles),Modifier.padding(start=settingsTextInset),style=MaterialTheme.typography.titleSmall)
                CircleBubbles.entries.forEach { mode ->
                    RadioSetting(mode.title, state.circleBubbles == mode) { action { repo.circleBubbles(mode) } }
                }
                SettingsHint(stringResource(LocalizedStrings.ui_volume_controls_the_size_and_number_of))
            }
        }
        ExpandableSetting(state.voiceMessages && state.voiceStartVibration,header={
            Toggle(stringResource(LocalizedStrings.ui_short_vibration_before_recording),state.voiceStartVibration,enabled=state.voiceMessages) { action {repo.voiceStartVibration(it)} }
        }) { VoiceHapticSettings() }
        AppLockSettings()
        SettingsHeading(stringResource(LocalizedStrings.ui_communication_and_privacy))
        Toggle(stringResource(LocalizedStrings.ui_display_activity_status),state.showActivity) { enabled -> action { repo.showActivity(enabled) } }
        SettingsHint(stringResource(LocalizedStrings.ui_messages_and_status_changes_indicate_activity_the))
        Toggle(stringResource(LocalizedStrings.ui_report_the_reading),state.sendReadReceipts) { action { repo.setReadReceipts(it) } }
        SettingsHint(stringResource(LocalizedStrings.ui_if_it_is_turned_off_the_person))

        SettingsHeading(stringResource(LocalizedStrings.ui_warehouse))
        Text(stringResource(LocalizedStrings.ui_preserving_gifs),Modifier.padding(horizontal=settingsTextInset),style=MaterialTheme.typography.titleMedium)
        RadioSetting("В файлах",!state.saveGifInCache) { action { repo.saveGifInCache(false) } }
        RadioSetting("В кэш",state.saveGifInCache) { action { repo.saveGifInCache(true) } }
        SettingsHint(stringResource(LocalizedStrings.ui_cache_gifs_are_available_for_quick_selection))
        AttachmentCacheSettings(repo)
        SharedDiskSettings(repo)
        SettingsHeading(stringResource(LocalizedStrings.ui_diagnostics))
        val debug by app.submarine.Diagnostics.enabled.collectAsState()
        ExpandableSetting(debug,header={
            Toggle(stringResource(LocalizedStrings.ui_debug_mode),debug) { app.submarine.Diagnostics.setEnabled(context,it) }
        }) {
            var logs by remember { mutableStateOf("") }
            val save=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
                if(uri!=null) action { withContext(Dispatchers.IO) { checkNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(logs) } }; feedback("Журнал сохранён",true) }
            }
            Row {
                TextButton(enabled=!busy,onClick={action {
                    logs=withContext(Dispatchers.IO) {
                        val process=ProcessBuilder("logcat","-d","-t","2000","-s","SubmarineTransport:I").start()
                        val lines=process.inputStream.bufferedReader().useLines { seq -> seq.filter { "SubmarineTransport" in it }.toList().takeLast(500) }
                        check(process.waitFor()==0)
                        lines.joinToString("\n").ifBlank { "Нет записей" }
                    }
                    feedback("Журнал снят",true)
                }}) { Text(stringResource(LocalizedStrings.ui_delete_the_logs)) }
                TextButton(enabled=logs.isNotEmpty(),onClick={save.launch("Submarine-log.txt")}) { Text(stringResource(LocalizedStrings.ui_save_the_logs)) }
            }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_when_turned_on_it_records_the_technical))
        Spacer(Modifier.height(24.dp))
        }
    }
}
@Composable fun BackgroundReceptionSettings() {
    val context = LocalContext.current
    val reception by app.submarine.BackgroundConnection.active.collectAsState()
    val receptionStatus by app.submarine.BackgroundConnection.status.collectAsState()
    val backgroundEnabled = remember(reception,receptionStatus) { app.submarine.BackgroundConnection.enabled(context) }
    Toggle(stringResource(LocalizedStrings.ui_continuous_background_link),backgroundEnabled) { app.submarine.BackgroundConnection.setEnabled(context,it) }
    Text(receptionStatus,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.primary)
    SettingsHint(stringResource(LocalizedStrings.ui_waiting_for_messages_and_calls_when_the))
}

@Composable fun NotificationSettings(repo:Repository) {
    val state by repo.state.collectAsState()
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    val scroll=rememberScrollState()
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(stringResource(LocalizedStrings.ui_notifications),style=MaterialTheme.typography.headlineLarge)
        AlertPreferences()
        SettingsHeading(stringResource(LocalizedStrings.ui_permits_and_background_work))
        BackgroundReceptionSettings()
        PermissionSettings { MessageNotifications.update(context,repo) }
        SettingsHint(stringResource(LocalizedStrings.ui_if_you_re_permanently_disabled_or_android))
        SettingsHeading(stringResource(LocalizedStrings.ui_activity_and_background_exchange))
        Toggle(stringResource(LocalizedStrings.ui_maintain_online_status_while_the_application_is),state.keepOnline) { enabled -> scope.launch { repo.keepOnline(enabled) } }
        SettingsHint(stringResource(LocalizedStrings.ui_once_every_three_minutes_the_contacts_receive))
        SettingsHeading(stringResource(LocalizedStrings.ui_intensity_of_background_exchange))
        for((seconds,label) in listOf(2 to "Часто",15 to "До 15 секунд",60 to "До минуты")) {
            RadioSetting(label,state.backgroundPollSeconds==seconds) { scope.launch { repo.backgroundPollSeconds(seconds) } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_during_downtime_the_spacing_gradually_increases_and))

    }
}

@Composable private fun WallpaperLightSlider(label:String,value:Float,save:(Float)->Unit) {
    var draft by remember(value) { mutableFloatStateOf(value) }
    Text("$label · ${(draft*100).toInt()}%",style=MaterialTheme.typography.labelLarge)
    Slider(draft,{draft=it},onValueChangeFinished={save(draft)},valueRange=.1f..1f)
}

@Composable internal fun BoxScope.WallpaperSystemBars(opacity:Float) {
    val tint=MaterialTheme.colorScheme.surface.copy(alpha=opacity)
    val insets=WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val nav=WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(insets).cardBackdrop(0.dp)
        .background(tint))
    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(nav).cardBackdrop(0.dp)
        .background(tint))
}

private val wallpaperFrames=object:android.util.LruCache<String,android.graphics.Bitmap>(28*1024*1024) {
    override fun sizeOf(key:String,value:android.graphics.Bitmap)=value.allocationByteCount
}

internal data class LoadedWallpaper(val bitmap:android.graphics.Bitmap?)

private fun CacheDrawScope.recordWallpaper(layer:GraphicsLayer,image:ImageBitmap,viewport:IntSize,effect:RenderEffect,dim:Color) {
    layer.renderEffect=effect
    layer.record(this,layoutDirection,viewport) {
        drawWallpaper(image)
        drawRect(dim)
    }
}

private fun DrawScope.drawWallpaper(image:ImageBitmap,alpha:Float=1f) {
    val scale=maxOf(size.width/image.width,size.height/image.height)
    val width=(image.width*scale).roundToInt().coerceAtLeast(1)
    val height=(image.height*scale).roundToInt().coerceAtLeast(1)
    drawImage(image,dstOffset=IntOffset(((size.width-width)/2).roundToInt(),((size.height-height)/2).roundToInt()),
        dstSize=IntSize(width,height),alpha=alpha)
}

@Composable private fun rememberLoadedWallpaper(repo:Repository,key:String,groupFile:Attachment?,owner:String):LoadedWallpaper? {
    val cacheKey=groupFile?.let { "$owner/${it.sha256}" } ?: key
    return androidx.compose.runtime.key(repo,cacheKey) {
        val cached=remember { wallpaperFrames.get(cacheKey)?.let(::LoadedWallpaper) }
        produceState(if(cacheKey.isEmpty()) LoadedWallpaper(null) else cached,cacheKey) {
            if(value==null) {
                for(attempt in 0..2) {
                    val bitmap=try {
                        val bytes=if(groupFile!=null) repo.attachmentBytes(owner,groupFile) else repo.wallpaperBytes(key)
                        withContext(Dispatchers.IO) { android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size) }
                    } catch(e:CancellationException) { throw e } catch(_:Exception) { null }
                    if(bitmap!=null) {
                        wallpaperFrames.put(cacheKey,bitmap)
                        value=LoadedWallpaper(bitmap)
                        break
                    }
                    if(attempt<2) delay(150L*(attempt+1))
                }
            }
        }.value
    }
}

@Composable internal fun PreloadConversationWallpaper(repo:Repository,key:String) {
    if(key.isNotEmpty()) rememberLoadedWallpaper(repo,key,null,"")
}

@Composable internal fun rememberListWallpaper(repo:Repository,key:String):LoadedWallpaper? {
    val loaded=rememberLoadedWallpaper(repo,key,null,"")
    var lastFrame by remember(repo) { mutableStateOf<LoadedWallpaper?>(null) }
    SideEffect { if(loaded!=null) lastFrame=loaded }
    return loaded ?: lastFrame
}

@Composable internal fun SceneWallpaper(repo:Repository,key:String,groupFile:Attachment?=null,owner:String="",brightness:Float=.45f,
    regions:WallpaperBackdrop?=null,blurRadius:Float=LocalBlurRadius.current) {
    SceneWallpaper(rememberLoadedWallpaper(repo,key,groupFile,owner),brightness,regions,blurRadius)
}

@Composable internal fun SceneWallpaper(loaded:LoadedWallpaper?,brightness:Float,regions:WallpaperBackdrop?=null,
    blurRadius:Float=LocalBlurRadius.current) {
    val blend=remember { Animatable(1f) }
    var displayed by remember { mutableStateOf(loaded?.bitmap) }
    var previous by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(loaded) {
        if(loaded!=null && loaded.bitmap!==displayed) {
            blend.snapTo(0f)
            previous=displayed
            displayed=loaded.bitmap
            blend.animateTo(1f,tween(300))
            previous=null
        }
    }
    val base=MaterialTheme.colorScheme.background
    val light=androidx.compose.animation.core.animateFloatAsState(brightness,tween(300),label="Wallpaper brightness")
    val original=remember(displayed) { displayed?.asImageBitmap() }
    val outgoing=remember(previous) { previous?.asImageBitmap() }
    val currentLayer=rememberGraphicsLayer()
    val previousLayer=rememberGraphicsLayer()
    val outgoingOpacity:()->Float=remember(original!=null,blend) { { if(original!=null) 1f else 1f-blend.value } }
    val currentBackdrop=remember(currentLayer,blend) { WallpaperLayer(currentLayer) { blend.value } }
    val previousBackdrop=remember(previousLayer,outgoingOpacity) { WallpaperLayer(previousLayer,outgoingOpacity) }
    val layers=remember(original,outgoing,regions,blurRadius,currentBackdrop,previousBackdrop) {
        if(regions==null || blurRadius<=0f) emptyList() else listOfNotNull(
            previousBackdrop.takeIf {outgoing!=null},currentBackdrop.takeIf {original!=null}
        )
    }
    SideEffect { regions?.layers=layers }
    val place=if(regions==null) Modifier else Modifier.onGloballyPositioned { regions.origin=it.localToScreen(Offset.Zero) }
    Box(Modifier.fillMaxSize().clipToBounds().then(place).drawWithCache {
        if(layers.isNotEmpty() && size.width>=1f && size.height>=1f) {
            val viewport=IntSize(size.width.roundToInt(),size.height.roundToInt())
            val effect=BlurEffect(blurRadius.dp.toPx(),blurRadius.dp.toPx(),TileMode.Clamp)
            val dim=base.copy(alpha=1f-light.value)
            outgoing?.let { recordWallpaper(previousLayer,it,viewport,effect,dim) }
            original?.let { recordWallpaper(currentLayer,it,viewport,effect,dim) }
        }
        onDrawBehind {
            drawRect(base)
            outgoing?.let { drawWallpaper(it,outgoingOpacity()) }
            original?.let { drawWallpaper(it,blend.value) }
            drawRect(base.copy(alpha=1f-light.value))
        }
    })
}
@Composable fun DeleteContactDialog(name: String,onDismiss: ()->Unit,onDelete: (Boolean)->Unit) {
    val deadline = rememberSaveable { android.os.SystemClock.elapsedRealtime()+15_000 }
    var seconds by remember { mutableIntStateOf(15) }; var history by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(deadline) { while(true) { seconds = ((deadline-android.os.SystemClock.elapsedRealtime()+999)/1000).toInt().coerceAtLeast(0); if(seconds == 0) break; delay(200) } }
    FrostedAlertDialog(onDismissRequest = onDismiss,shape = RoundedCornerShape(28.dp),title = { Text(stringResource(LocalizedStrings.ui_delete_the_contact)) },text = { Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(LocalizedStrings.ui_1_s_will_disappear_from_the_contacts, name))
        Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(history,{ history = it }); Text(stringResource(LocalizedStrings.ui_also_delete_the_history_on_this_device)) }
        if(!history) Text(stringResource(LocalizedStrings.ui_the_story_will_persist_and_reappear_after),style = MaterialTheme.typography.bodySmall)
    } },confirmButton = { TextButton(enabled = seconds == 0,onClick = { onDelete(history) }) { Text(if(seconds > 0) "Удалить через $seconds с" else "Удалить",color = if(seconds == 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) } },dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(LocalizedStrings.ui_cancellation)) } })
}

private val LocalActionWidth=compositionLocalOf { 48.dp }

@Composable internal fun SelectionHeaderExtension(count:Int,total:Int,slots:Int,close:()->Unit,delete:()->Unit,actions:@Composable RowScope.()->Unit) {
    AnimatedVisibility(count>0,
        enter=expandVertically(tween(230),expandFrom=Alignment.Top)+fadeIn(tween(160)),
        exit=shrinkVertically(tween(200),shrinkTowards=Alignment.Top)+fadeOut(tween(120))) {
        Column {
        Surface(modifier=Modifier.cardBackdrop(),color=frostedTint(MaterialTheme.colorScheme.surface)) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal=4.dp)) {
                val endGap by animateDpAsState(
                    targetValue=if(count>1) 0.dp else 4.dp,
                    animationSpec=tween(240),label="Selection action spacing")
                val slotWidth by animateDpAsState(
                    if(count==1) ((maxWidth-64.dp-endGap)/(slots+1).coerceAtLeast(1)).coerceAtLeast(48.dp) else 48.dp,
                    tween(240),label="Selection action width")
                CompositionLocalProvider(LocalActionWidth provides slotWidth) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            horizontalArrangement=Arrangement.End,verticalAlignment=Alignment.CenterVertically) {
                            actions()
                            MessageAction("Удалить",Icons.Outlined.DeleteOutline,delete,danger=true,enabled=count>0)
                        }
                        Box(Modifier.padding(start=endGap,end=4.dp).heightIn(min=48.dp).clip(RoundedCornerShape(18.dp))
                            .clickable(role=Role.Button,onClick=close)
                            .semantics { contentDescription="Отменить выделение"; stateDescription="Выбрано: $count" },
                            contentAlignment=Alignment.Center) {
                            Row(Modifier.offset(y=(-3).dp).background(MaterialTheme.colorScheme.secondaryContainer,RoundedCornerShape(50))
                                .padding(horizontal=10.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                val labelStyle=MaterialTheme.typography.labelLarge.copy(fontFeatureSettings="tnum")
                                val measurer=androidx.compose.ui.text.rememberTextMeasurer()
                                val digits=total.toString().length
                                val density=androidx.compose.ui.platform.LocalDensity.current
                                val counterWidth=remember(measurer,digits,labelStyle,density) {
                                    with(density) { measurer.measure("0".repeat(digits),labelStyle).size.width.toDp().coerceAtLeast(16.dp) }
                                }
                                Text(count.toString(),Modifier.width(counterWidth),style=labelStyle,maxLines=1,
                                    textAlign=androidx.compose.ui.text.style.TextAlign.Center,color=MaterialTheme.colorScheme.onSecondaryContainer)
                                Icon(Icons.Outlined.Close,null,Modifier.size(18.dp),tint=MaterialTheme.colorScheme.onSecondaryContainer)
                            }
                        }
                    }
                }
            }
        }
        val edge=MaterialTheme.colorScheme.surface
        Spacer(Modifier.fillMaxWidth().height(14.dp).background(Brush.verticalGradient(listOf(edge,edge.copy(alpha=0f)))))
        }
    }
}
@Composable internal fun RowScope.SelectionActionSlot(visible:Boolean, content:@Composable ()->Unit) {
    AnimatedVisibility(visible,
        enter=expandHorizontally(animationSpec=tween(240),expandFrom=Alignment.CenterHorizontally)+fadeIn(tween(200)),
        exit=shrinkHorizontally(animationSpec=tween(240),shrinkTowards=Alignment.CenterHorizontally)+fadeOut(tween(180))) { content() }
}

@Composable fun MessageAction(label: String,icon: androidx.compose.ui.graphics.vector.ImageVector,action: ()->Unit,danger: Boolean = false,enabled:Boolean=true) {
    val color = if(!enabled) MaterialTheme.colorScheme.onSurface.copy(alpha=.38f) else if(danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val slot=LocalActionWidth.current
    Column(Modifier.widthIn(min=slot).heightIn(min=48.dp).clip(RoundedCornerShape(12.dp)).clickable(enabled=enabled,onClick=action).padding(horizontal=3.dp,vertical=3.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(3.dp,Alignment.CenterVertically)) {
        Box(Modifier.size(24.dp),contentAlignment=Alignment.Center) {
            Icon(icon,null,Modifier.size((slot*.28f).coerceIn(20.dp,24.dp)),tint = color)
        }
        val labelStyle=MaterialTheme.typography.labelSmall
        Text(label,style=labelStyle.copy(fontSize=labelStyle.fontSize*.9f,letterSpacing=labelStyle.letterSpacing*.8f),color=color,maxLines=1,softWrap=false)
    }
}
@Composable fun AboutScreen(repo:Repository,checkUpdate: ()->Unit,details: ()->Unit,security: ()->Unit) {
    var taps by remember { mutableIntStateOf(0) }
    var firstTap by remember { mutableLongStateOf(0L) }
    var lastTap by remember { mutableLongStateOf(0L) }
    var secretPrompt by rememberSaveable { mutableStateOf(false) }
    val feedback=LocalSettingsFeedback.current
    if(secretPrompt) SecretWordDialog(repo) { unlocked ->
        secretPrompt=false
        if(unlocked!=null) feedback(if(unlocked) "Секретный режим включён" else "Попробуйте в другой раз",unlocked)
    }
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(LocalizedStrings.ui_about),style = MaterialTheme.typography.headlineLarge)
        Surface(shape = RoundedCornerShape(28.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(24.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PixelSubmarine(Modifier.size(140.dp,90.dp))
                Text("Submarine",style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(LocalizedStrings.app_slogan),color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.padding(vertical=8.dp)) {
                Text(stringResource(LocalizedStrings.ui_version_1_s, BuildConfig.VERSION_NAME),Modifier.pointerInput(repo) { detectTapGestures { point ->
                    if(point.x<0f || point.y<0f || point.x>=size.width || point.y>=size.height) return@detectTapGestures
                    val now=android.os.SystemClock.elapsedRealtime()
                    if(taps==0 || now-lastTap>650 || now-firstTap>3000) { taps=0; firstTap=now }
                    lastTap=now
                    if(++taps==7) {
                        taps=0
                        secretPrompt=true
                    }
                } },style = MaterialTheme.typography.labelLarge)
                Text(" · Android 10+",style=MaterialTheme.typography.labelLarge)
                }
            }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_updates))
        val settings by repo.state.collectAsState()
        val updateScope = rememberCoroutineScope()
        Toggle(stringResource(LocalizedStrings.ui_check_for_updates_at_launch), settings.checkUpdatesOnLaunch) { value ->
            updateScope.launch { repo.checkUpdatesOnLaunch(value) }
        }
        SettingsActionButton(stringResource(LocalizedStrings.ui_check_for_updates), checkUpdate)
        Text(stringResource(LocalizedStrings.ui_source_of_updates_github_releases))
        SettingsActionButton("GitHub · jabro23/Submarine") {
            runCatching { uri.openUri(UPDATE_REPOSITORY) }.onFailure { feedback("Не удалось открыть GitHub", false) }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_opportunities))
        Text(stringResource(LocalizedStrings.ui_secure_messages_via_yandex_drive_video_calls))
        FilledTonalButton(onClick = details,modifier = Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_details)); Spacer(Modifier.width(8.dp)); Icon(Icons.Outlined.ChevronRight,null) }
        SettingsHeading(stringResource(LocalizedStrings.ui_your_data))
        Text(stringResource(LocalizedStrings.ui_history_and_attachments_are_encrypted_on_the),style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = security,modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.Shield,null); Spacer(Modifier.width(8.dp)); Text(stringResource(LocalizedStrings.ui_security)) }
        SettingsHeading(stringResource(LocalizedStrings.ui_development_of_the_application))
        Text(stringResource(LocalizedStrings.ui_telegram_channel_of_the_project),style = MaterialTheme.typography.labelLarge)
        OutlinedButton(onClick = { uri.openUri("https://t.me/submarinedev") }) { Text("@submarinedev"); Spacer(Modifier.width(8.dp)); Icon(Icons.Outlined.OpenInNew,null,Modifier.size(18.dp)) }
        Text(stringResource(LocalizedStrings.ui_created_with_gpt_6_2_astra_and))
        SettingsHeading(stringResource(LocalizedStrings.ui_support_development))
        SettingsHint(stringResource(LocalizedStrings.ui_hold_the_string_to_copy_the_wallet))
        DonationAddress("BTC", "bc1qg2kp9mwuqmpslnvsctr306j2jch2n64h0665av")
        DonationAddress("ETH", "0xd1eCCa25b53b6E05724DBADB9BeD9f305d7C2890")
        DonationAddress("SOL (Solana)", "CXQLTuipwyTEzHkkqePbXzRv6hw6AQUJJRqeLABDnYUf")
        DonationAddress("USDT (TRC20)", "TAnS3YVnot6MqcCg1QrEYYLVt3PobcHULo")
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun DonationAddress(currency: String, address: String) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(20.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)
            .combinedClickable(
                onLongClickLabel = "Скопировать адрес $currency",
                onLongClick = {
                    context.getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText(currency, address))
                    if (android.os.Build.VERSION.SDK_INT < 33) {
                        android.widget.Toast.makeText(context, "Адрес $currency скопирован", android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                onClickLabel = "Как скопировать адрес",
                onClick = {
                    android.widget.Toast.makeText(context, "Для копирования удерживайте адрес", android.widget.Toast.LENGTH_SHORT).show()
                }
            ).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(currency, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Text(address, style = MaterialTheme.typography.bodyMedium, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    }
}

@Composable fun FeatureDetailsScreen() {
    val scroll = rememberScrollState()
    val features = listOf(
        "Сообщения и очередь" to "Сообщения шифруются для получателя и передаются через Яндекс Диск. Неотправленные сообщения сохраняются на устройстве и отправляются после восстановления связи. Локальная история доступна без интернета.",
        "Голосовые звонки" to "Вызов запускается кнопкой трубки в диалоге. Диск передаёт приглашение и параметры соединения, голос идёт по отдельному каналу WebRTC. Доступность звонков зависит от сети. Есть входящий и исходящий экраны, таймер разговора, задержка, индикатор качества, отключение микрофона и громкая связь. Во время ожидания звучит сонар; ответ можно ждать до 2 минут. В истории остаются входящие, исходящие и неудачные попытки с временем, результатом и длительностью разговора.",
        "Групповой разговор" to "В разговоре нажмите плюс и выберите третий контакт. Пригласить может любой из двух собеседников. Вызов отправляет тот, кто выбрал контакт. После ответа появится список участников. В группе доступен только звук. Если завершается исходная пара звонка, групповой разговор заканчивается.",
        "Видеозвонки вдвоём" to "Откройте личный диалог и нажмите трубку. Когда собеседник ответит, нажмите значок камеры. Собеседник увидит вас и сможет нажать «Включить камеру», чтобы вы тоже его увидели. Каждый может выключить свою камеру и продолжить разговор. Видеосвязь включена по умолчанию и настраивается в разделе «Звонки». Входящее видео сохраняет выбранный маршрут звука, если в настройках выключена автоматическая громкая связь. Коснитесь видео, чтобы скрыть кнопки. Своё изображение можно перетаскивать и масштабировать двумя пальцами.",
        "Звонки и белые списки" to CALL_NETWORK_LIMITATION,
        "Фото, GIF и документы" to "Кнопка скрепки открывает последние фото с групповым выбором. Кнопка «Прикрепить документ» открывает файловый выбор. Лимит одного файла — 15 МБ, до 10 вложений за отправку. Фото объединяются в альбом; текст можно отправить вместе с вложениями.",
        "Просмотр и сохранение" to "Фото открываются на весь экран с увеличением и перемещением. Для альбома можно сохранить одно фото или все. В меню «Ещё» доступны сведения о файле и открытие другим приложением. GIF воспроизводится несколько раз и запускается снова по нажатию. Видео можно смотреть в чате, развернуть или свернуть в мини-плеер.",
        "Ответы и пересылка" to "Удерживайте сообщение, чтобы выделить его. Панель действий позволяет ответить цитатой, переслать в другой диалог или в Сохранённое. Нажатие на цитату переносит к исходному сообщению, если оно есть в истории.",
        "Редактирование и удаление" to "Собственное сообщение можно отредактировать. Выделенные сообщения удаляются только у вас либо у всех. Изменения передаются собеседнику через транспорт и могут появиться с задержкой. Удаление не может отменить уже сделанные копии.",
        "Доставка и прочтение" to "Статусы различают очередь, доставку и прочтение. Настройка «Сообщать о прочтении» отключает автоматические подтверждения. При её отключении меню диалога содержит «Сообщить о прочтении» для разового подтверждения. Уже отправленные отметки не отменяются.",
        "Уведомления" to "Содержание сообщений можно скрыть. При разрешённом предпросмотре доступны чтение и ответ из шторки. Звук и вибрация настраиваются отдельно для сообщений и звонков. Уведомления также зависят от разрешений и настроек Android.",
        "Контакты и профиль" to "Контакты добавляются приглашением или QR-кодом. В профиле доступны имя, статус и аватар с кадрированием. Контакт удаляется через меню диалога после 15-секундного ожидания; удаление локальной переписки выбирается отдельно.",
        "История и Сохранённое" to "Сохранённое хранит личные заметки и пересланные сообщения на этом устройстве. Меню диалога позволяет очистить историю или экспортировать её в текстовый файл с выбором места сохранения.",
        "Оформление" to "Доступны светлая, тёмная и системная темы, шесть цветовых палитр и отдельные фотографии фона для списка чатов и переписки.",
        "Соединение и фон" to "В разделе «Связь» доступны вход в Яндекс, подготовка и проверка папки, очередь и удаление папки с подтверждением. Состояние сети показывает результаты проверок глобальной сети и API Диска. Постоянная фоновая связь поддерживает ожидание сообщений и приглашений к звонкам с тихим уведомлением. Для выключенного экрана разрешите работу без ограничений батареи и автозапуск. Если служба выключена, остаются редкие системные проверки; своевременный звонок в этом режиме не гарантируется.",
        "Хранение данных" to "История и вложения зашифрованы на телефоне. Кэш ускоряет повторное открытие вложений; его размер и очистка доступны в настройках. Удаление приложения удаляет локальные ключи и историю. Перед этим экспортируйте нужные переписки."
    )
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(LocalizedStrings.ui_details),style = MaterialTheme.typography.headlineLarge)
        Text(stringResource(LocalizedStrings.ui_submarine_s_capabilities),color = MaterialTheme.colorScheme.onSurfaceVariant)
        features.forEachIndexed { index,(title,description) ->
            Surface(shape = RoundedCornerShape(22.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(20.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("${index+1}. $title",style = MaterialTheme.typography.titleMedium,color = MaterialTheme.colorScheme.primary,fontWeight = FontWeight.Bold)
                    Text(description,style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

const val CALL_NETWORK_LIMITATION = "С VK TURN можно звонить даже «под водой», когда в мобильной сети действуют белые списки. Для этого обоим телефонам нужен доступ к Яндекс Диску и серверам VK TURN. Включите VK TURN на обоих телефонах в разделе «Звонки»."
@Composable fun CallNetworkNotice() {
    Surface(shape = RoundedCornerShape(20.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(LocalizedStrings.ui_calling_connection),style = MaterialTheme.typography.titleSmall,color = MaterialTheme.colorScheme.primary)
            Text(CALL_NETWORK_LIMITATION,style = MaterialTheme.typography.bodySmall)
        }
    }
}
@Composable fun SecurityScreen() {
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val scroll = rememberScrollState()
    val sections = listOf(
        "Сообщения и файлы" to "Телефон шифрует сообщения и обычные вложения до отправки на Диск. Исключение — «Большой файл через Диск». Его можно открыть по ссылке без ключа.",
        "Проверка контакта" to "Откройте «Информацию о контакте» и сверьте отпечаток ключа с собеседником лично или по знакомому номеру. Имя и фото легко скопировать.",
        "Что видит Яндекс" to "Яндексу видны аккаунт, IP-адрес, время и объём передачи. Оператору видно подключение к сервису. Ссылку на папку отправляйте только собеседнику.",
        "Голос и видео" to "Звонок шифруется между телефонами. При прямом соединении собеседнику может быть виден ваш IP-адрес. Если включён VK TURN, сервер VK пересылает звонок и видит адреса, время и объём трафика. Ключей от разговора у него нет.",
        "Защита телефона" to "Submarine хранит историю и ключи в зашифрованном виде. Пароль или отпечаток закрывает вход в приложение. На взломанном телефоне переписку всё равно могут прочитать.",
        "Перенос профиля" to "Файл переноса содержит контакты и ключи. Храните пароль отдельно: с файлом и паролем можно писать от вашего имени. Историю, группы и вход в Яндекс этот файл не переносит.",
        "Старая переписка" to "Если кто-то получит ваш секретный ключ и скачанные ранее сообщения, он сможет их расшифровать.",
        "Копии вне приложения" to "Текст может быть виден в уведомлениях. Экспорт чата, сохранённые вложения и записи звонков доступны как обычные файлы. Участник может сохранить разговор в Music/Submarine.",
        "Удаление сообщений" to "«Удалить у всех» отправляет команду на телефон собеседника. Снимки экрана и сохранённые копии остаются. Зашифрованные файлы могут остаться на Диске. Папку можно удалить в разделе «Связь».",
        "Проверка безопасности" to "У этой версии Submarine нет подтверждённого независимого аудита безопасности."
    )
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(LocalizedStrings.ui_security),style = MaterialTheme.typography.headlineLarge)

        sections.forEachIndexed { index,(title,body) -> Surface(shape = RoundedCornerShape(22.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(20.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${index+1}. $title",style = MaterialTheme.typography.titleMedium,fontWeight = FontWeight.Bold,color = MaterialTheme.colorScheme.primary)
                Text(body,style = MaterialTheme.typography.bodyMedium)
            }
        } }
        TextButton(onClick = { uri.openUri("https://www.rfc-editor.org/rfc/rfc9180.html#section-9.7.4") }) { Text(stringResource(LocalizedStrings.ui_hpke_limitations_on_protecting_past_messages)) }
        TextButton(onClick = { uri.openUri("https://www.rfc-editor.org/rfc/rfc8827.html") }) { Text(stringResource(LocalizedStrings.ui_webrtc_security_architecture)) }
    }
}



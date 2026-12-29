package app.submarine.ui

import androidx.activity.compose.BackHandler
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController

import android.content.res.Resources
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.animation.core.Animatable
import app.submarine.net.ServiceAccess
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.boundsInWindow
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
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import kotlin.math.roundToInt
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.submarine.*
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock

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
                                Icon(icons.getValue(shortcut),shortcut.settingLabel(),Modifier.offset(x=x).size(48.dp).padding(13.dp))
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
                    val shortcutLabel=shortcut.settingLabel()
                    val dragLabel=stringResource(LocalizedStrings.shortcut_drag,shortcutLabel)
                    val moveUp=stringResource(LocalizedStrings.move_up)
                    val moveDown=stringResource(LocalizedStrings.move_down)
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
                                Text(shortcutLabel,style=MaterialTheme.typography.labelLarge,maxLines=1,
                                    overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                if(shortcut !in enabled) Text(stringResource(LocalizedStrings.ui_hidden),style=MaterialTheme.typography.labelSmall)
                            }
                            Box(Modifier.size(48.dp).semantics {
                                contentDescription=dragLabel
                                customActions=buildList {
                                    if(index>0) add(CustomAccessibilityAction(moveUp) { place(shortcut,index-1) })
                                    if(index<order.lastIndex) add(CustomAccessibilityAction(moveDown) { place(shortcut,index+1) })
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

@Composable internal fun rememberHelmAngle(homeVisible:Boolean):()->Float {
    val view=LocalView.current
    var rotation by remember(view) { mutableIntStateOf(view.display?.rotation ?: 0) }
    DisposableEffect(view) {
        val displays=view.context.getSystemService(DisplayManager::class.java)
        val listener=object:DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId:Int)=Unit
            override fun onDisplayRemoved(displayId:Int)=Unit
            override fun onDisplayChanged(displayId:Int) {
                view.display?.takeIf { it.displayId==displayId }?.let { rotation=it.rotation }
            }
        }
        displays?.registerDisplayListener(listener,Handler(Looper.getMainLooper()))
        view.display?.let { rotation=it.rotation }
        onDispose { displays?.unregisterDisplayListener(listener) }
    }
    var previousRotation by remember(view) { mutableIntStateOf(rotation) }
    val screenTurn=remember { Animatable(0f) }
    LaunchedEffect(rotation) {
        val degrees=displayTurnDegrees(previousRotation,rotation)
        previousRotation=rotation
        if(degrees!=0) {
            val halfTurn=kotlin.math.abs(degrees)==180
            val resources=view.resources
            val name=if(halfTurn) "config_screen_rotation_total_180" else "config_screen_rotation_total_90"
            val resourceId=resources.getIdentifier(name,"integer","android")
            val duration=if(resourceId!=0) resources.getInteger(resourceId) else if(halfTurn) 433 else 333
            val scale=Settings.Global.getFloat(view.context.contentResolver,Settings.Global.TRANSITION_ANIMATION_SCALE,1f)
            delay(helmTurnStartDelayMillis(duration,scale))
            // End on an identical spoke so quick successive turns settle without a jump.
            val spoke=(screenTurn.value/45f).roundToInt()*45f
            screenTurn.animateTo(spoke+degrees,tween(400,easing=FastOutSlowInEasing))
            screenTurn.snapTo(0f)
        }
    }
    val turn=remember { Animatable(0f) }
    LaunchedEffect(homeVisible) {
        if(homeVisible) {
            turn.snapTo(0f)
            turn.animateTo(51f,tween(durationMillis=490,delayMillis=100,easing=FastOutSlowInEasing))
            turn.animateTo(45f,spring(dampingRatio=1f,stiffness=100f,visibilityThreshold=.02f))
        }
    }
    return remember(turn,screenTurn) { { turn.value+screenTurn.value } }
}

@Composable internal fun HelmIcon(angle:()->Float) {
    val color = LocalContentColor.current
    val label = stringResource(LocalizedStrings.ui_settings)
    Canvas(Modifier.size(32.dp).graphicsLayer { rotationZ=angle() }.semantics { contentDescription = label }) {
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
    var query by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun closeSearch() {
        focusManager.clearFocus()
        keyboard?.hide()
        searchOpen = false
    }
    BackHandler(enabled = searchOpen, onBack = ::closeSearch)
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(LocalizedStrings.ui_settings), Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
            FilledTonalIconButton(
                onClick = {
                    if (searchOpen) closeSearch()
                    else {
                        query = ""
                        searchOpen = true
                    }
                },
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
            ) {
                Crossfade(searchOpen, animationSpec = tween(120), label = "Settings search icon") { expanded ->
                    Icon(
                        if (expanded) Icons.Outlined.Close else Icons.Outlined.Search,
                        stringResource(if (expanded) LocalizedStrings.ui_close else LocalizedStrings.search_settings)
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = searchOpen,
            enter = expandVertically(animationSpec = tween(180), expandFrom = Alignment.Top) + fadeIn(tween(130)),
            exit = shrinkVertically(animationSpec = tween(150), shrinkTowards = Alignment.Top) + fadeOut(tween(105))
        ) {
            AppSearchField(query, { query = it }, stringResource(LocalizedStrings.search_settings),
                Modifier.padding(top = 16.dp).focusRequester(focusRequester))
            LaunchedEffect(Unit) {
                withFrameNanos { }
                focusRequester.requestFocus()
                keyboard?.show()
            }
        }
        }
        val sections = listOf(Triple("quick",stringResource(LocalizedStrings.ui_quick_setup),stringResource(LocalizedStrings.ui_connection_and_permissions)),Triple("profile",stringResource(LocalizedStrings.ui_profile),stringResource(LocalizedStrings.ui_photo_name_and_status)),Triple("general",stringResource(LocalizedStrings.ui_general),stringResource(LocalizedStrings.ui_chats_privacy_and_storage)),Triple("appearance",stringResource(LocalizedStrings.ui_appearance),stringResource(LocalizedStrings.ui_subject_fonts_and_background)),Triple("privacy",stringResource(LocalizedStrings.lock_privacy_settings),stringResource(LocalizedStrings.lock_privacy_subtitle)),Triple("notifications",stringResource(LocalizedStrings.ui_notifications),stringResource(LocalizedStrings.ui_messages_calls_and_work_in_the_background)),Triple("calls",stringResource(LocalizedStrings.ui_calls),stringResource(LocalizedStrings.ui_video_recording_and_incoming_calls)),Triple("network",stringResource(LocalizedStrings.ui_connection),stringResource(LocalizedStrings.ui_yandex_disk_and_the_queue_of_sending)),Triple("about",stringResource(LocalizedStrings.ui_about),stringResource(LocalizedStrings.ui_submarine_opportunities_and_authors)))
        val additional = listOf(
            Triple("appearance", stringResource(LocalizedStrings.message_bubble_colors), stringResource(LocalizedStrings.ui_appearance)),
            Triple("attachment-storage-search", stringResource(LocalizedStrings.attachment_storage_settings), stringResource(LocalizedStrings.attachment_cache_plaintext)),
            Triple("debug-search", stringResource(LocalizedStrings.ui_debug_mode), stringResource(LocalizedStrings.ui_diagnostics)),
            Triple("general", stringResource(LocalizedStrings.close_voice_player_on_end), stringResource(LocalizedStrings.ui_general)),
            Triple("general", stringResource(LocalizedStrings.gif_library_title), stringResource(LocalizedStrings.ui_preserving_gifs)),
            Triple("security", stringResource(LocalizedStrings.ui_security), stringResource(LocalizedStrings.lock_privacy_settings)),
            Triple("profile", stringResource(LocalizedStrings.profile_forget), stringResource(LocalizedStrings.ui_profile)),
            Triple("hosting-search", INVITATION_HOSTING_TITLE, "Сервер приглашений, API-токен и продление"),
            Triple("calls", "Диагностика WebRTC и Yggdrasil", "STUN, TURN, VK")
        )
        val results = if (!searchOpen || query.isBlank()) sections else (sections + additional).filter { (id, title, subtitle) ->
            settingsSearchMatches(query,id,title,subtitle)
        }
        AnimatedContent(results, label = "Settings search results", transitionSpec = {
            (fadeIn(tween(150)) togetherWith fadeOut(tween(100))).using(SizeTransform(clip = true) { _, _ ->
                tween(150)
            })
        }) { items ->
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (items.isEmpty()) SettingsHint(stringResource(LocalizedStrings.search_no_results))
        items.forEach { (key,title,subtitle) ->
            Surface(onClick = { open(key) },shape = RoundedCornerShape(24.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(Modifier.fillMaxWidth().padding(22.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Icon(when(key) { "profile" -> Icons.Outlined.PersonOutline; "quick" -> Icons.Outlined.Checklist; "appearance" -> Icons.Outlined.Palette; "notifications" -> Icons.Outlined.Notifications; "general" -> Icons.Outlined.Tune; "privacy" -> Icons.Outlined.Lock; "calls" -> Icons.Outlined.Call; "about" -> Icons.Outlined.Info; else -> Icons.Outlined.CellTower },null,tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(6.dp)) { Text(title,style = MaterialTheme.typography.titleMedium); Text(subtitle,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Icon(Icons.Outlined.ChevronRight,null)
                }
            }
        }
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
@Composable internal fun DirectMessagePrioritySettings(repo:Repository,state:VaultState) {
    val scope=rememberCoroutineScope()
    SettingsHeading(stringResource(LocalizedStrings.direct_message_priority_title))
    Column(Modifier.selectableGroup()) {
        RadioSetting(stringResource(LocalizedStrings.direct_message_priority_auto),
            state.directMessagePriority==DirectMessagePriority.AUTO) {
            scope.launch { repo.directMessagePriority(DirectMessagePriority.AUTO) }
        }
        RadioSetting(stringResource(LocalizedStrings.direct_message_priority_webrtc),
            state.directMessagePriority==DirectMessagePriority.WEBRTC) {
            scope.launch { repo.directMessagePriority(DirectMessagePriority.WEBRTC) }
        }
        RadioSetting(stringResource(LocalizedStrings.direct_message_priority_yggdrasil),
            state.directMessagePriority==DirectMessagePriority.YGGDRASIL) {
            scope.launch { repo.directMessagePriority(DirectMessagePriority.YGGDRASIL) }
        }
    }
    SettingsHint(stringResource(LocalizedStrings.direct_message_priority_hint))
}

@Composable private fun DirectChatIdleSettings(repo:Repository,policy:ChatIdlePolicy) {
    val scope=rememberCoroutineScope()
    var editingOpen by rememberSaveable { mutableStateOf<Boolean?>(null) }
    SettingsHeading(stringResource(LocalizedStrings.direct_chat_idle_title))
    SettingsActionButton(stringResource(LocalizedStrings.direct_chat_idle_closed_value,policy.closedMinutes)) { editingOpen=false }
    SettingsActionButton(stringResource(LocalizedStrings.direct_chat_idle_open_value,policy.openMinutes)) { editingOpen=true }
    SettingsHint(stringResource(LocalizedStrings.direct_chat_idle_hint))
    editingOpen?.let { open ->
        val selected=if(open) policy.openMinutes else policy.closedMinutes
        val minutes=(listOf(1,2,3,4,5,10,15,20,30)+selected).distinct().sorted()
        val scroll=rememberScrollState()
        FrostedAlertDialog(
            onDismissRequest={ editingOpen=null },
            title={ Text(stringResource(if(open) LocalizedStrings.direct_chat_idle_open else LocalizedStrings.direct_chat_idle_closed)) },
            text={
                Column(Modifier.selectableGroup().scrollDecoration(scroll,transparentEdges=true).verticalScroll(scroll)) {
                    for(value in minutes) {
                        RadioSetting(stringResource(LocalizedStrings.direct_chat_idle_minutes,value),selected==value,
                            enabled=if(open) value>=policy.closedMinutes else value<=policy.openMinutes) {
                            editingOpen=null
                            scope.launch {
                                repo.chatIdlePolicy(if(open) policy.copy(openMinutes=value) else policy.copy(closedMinutes=value))
                            }
                        }
                    }
                }
            },
            confirmButton={ SettingsActionButton(stringResource(LocalizedStrings.ui_done)) { editingOpen=null } }
        )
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
                Toggle(stringResource(LocalizedStrings.call_floating_video_duration),state.showFloatingVideoDuration) { enabled ->
                    action { repo.showFloatingVideoDuration(enabled) }
                }
            }
            CallNetworkNotice()
            CallAlertPreferences()
            Toggle(stringResource(LocalizedStrings.call_route_details),state.showCallRoute) { enabled -> action { repo.showCallRoute(enabled) } }
            IncomingCallSettings()
            VkTurnSettings()
            RtcServerSettings(scroll)
        }
        if(!app.submarine.BuildConfig.GROUP_BOT) YggPeerDiagnostics(repo,state.yggPeerSettings,scroll,state.yggdrasilEnabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable fun GeneralSettings(repo: Repository,state: VaultState,appearance:Boolean=false,openMacros:()->Unit={},openRadiograms:()->Unit={},focusAttachmentStorage:Boolean=false,focusDiagnostics:Boolean=false) {
    val context = LocalContext.current; val scope = rememberCoroutineScope(); val scroll = rememberScrollState()
    val feedback=LocalSettingsFeedback.current; var busy by remember { mutableStateOf(false) }
    var targetList by rememberSaveable { mutableStateOf(true) }
    var requestedSectionOffset by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(focusAttachmentStorage, focusDiagnostics) {
        if (focusAttachmentStorage || focusDiagnostics) {
            val offset = snapshotFlow { requestedSectionOffset }.filterNotNull().first()
            scroll.animateScrollTo(offset)
        }
    }
    fun action(markBusy:Boolean=true,block:suspend ()->Unit) {
        scope.launch {
            if(markBusy) busy=true
            try { block() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { feedback(e.message ?: "Не удалось сохранить настройку",false) }
            finally { if(markBusy) busy=false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if(uri != null) action { repo.wallpaper(targetList,uri) } }
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) action { repo.importFont(uri) }
    }
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if(appearance) "Оформление" else "Основные",style = MaterialTheme.typography.headlineLarge)
        if(appearance) {
        SettingsHeading(stringResource(LocalizedStrings.ui_theme))
        val themeMode = if(state.themeMode == "legacy") { if(state.dark) "dark" else "light" } else state.themeMode
        for((mode,label) in listOf("system" to stringResource(LocalizedStrings.extra_system_default),"light" to stringResource(LocalizedStrings.extra_light),"dark" to stringResource(LocalizedStrings.extra_dark))) {
            RadioSetting(label,themeMode==mode) { action { repo.themeMode(mode) } }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_submarine_animation))
        RadioSetting(stringResource(LocalizedStrings.ui_submarine_rounded),state.roundedSubmarine) {
            action { repo.roundedSubmarine(true) }
        }
        RadioSetting(stringResource(LocalizedStrings.ui_submarine_pixel),!state.roundedSubmarine) {
            action { repo.roundedSubmarine(false) }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_app_icon_style))
        var pixelIcon by remember(context) { mutableStateOf(app.submarine.LauncherIcons.usesPixel(context)) }
        fun selectIcon(pixel:Boolean) {
            if(pixel==pixelIcon) return
            action {
                app.submarine.LauncherIcons.setPixel(context,pixel)
                pixelIcon=pixel
            }
        }
        RadioSetting(stringResource(LocalizedStrings.ui_submarine_rounded),!pixelIcon) { selectIcon(false) }
        RadioSetting(stringResource(LocalizedStrings.ui_submarine_pixel),pixelIcon) { selectIcon(true) }
        app.submarine.widget.WidgetSettingsEntry()
        val holiday=state.holiday
        val festive=holiday.mode!=HolidayMode.OFF
        var lastHoliday by remember { mutableStateOf(holiday) }
        SideEffect { if(festive) lastHoliday=holiday }
        val displayedHoliday=if(festive) holiday else lastHoliday
        ExpandableSetting(festive,header={
            SettingsHeading(stringResource(LocalizedStrings.ui_holiday_decoration))
            HolidayMode.entries.forEach { mode ->
                RadioSetting(mode.settingLabel(),holiday.mode==mode) { action { repo.holidayAppearance { it.copy(mode=mode) } } }
            }
            SettingsHint(stringResource(LocalizedStrings.ui_the_car_includes_registration_from_december_1))
        }) {
            Toggle(stringResource(LocalizedStrings.ui_holiday_snow),state.holiday.snow) { snow ->
                action { repo.holidayAppearance { it.copy(snow=snow) } }
            }
            Column {
            val preview=if(displayedHoliday.mode==HolidayMode.AUTO)
                HolidayAppearance(mode=HolidayMode.CUSTOM,style=GarlandStyle.COLOR,snow=displayedHoliday.snow) else displayedHoliday
            Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier=Modifier.fillMaxWidth().cardBackdrop(20.dp)) {
                Box {
                HolidaySnow(preview,Modifier.matchParentSize())
                Column(Modifier.padding(12.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                    HolidayGarland(preview)
                    Box(Modifier.padding(top=10.dp,bottom=3.dp).size(58.dp)) {
                        ConnectionSubmarine(ServiceAccess.GOOGLE,Modifier.fillMaxSize(),rounded=state.roundedSubmarine)
                        SantaSubmarineHat(preview,Modifier.align(Alignment.TopEnd).offset(x=7.dp,y=(-20).dp).size(41.dp,37.dp))
                    }
                }
                }
            }
            AnimatedVisibility(displayedHoliday.mode==HolidayMode.CUSTOM,
                enter=expandVertically(tween(220),expandFrom=Alignment.Top)+fadeIn(tween(180)),
                exit=shrinkVertically(tween(220),shrinkTowards=Alignment.Top)+fadeOut(tween(160))) {
            Column(Modifier.padding(top=10.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                SettingsHeading(stringResource(LocalizedStrings.ui_garland))
                GarlandStyle.entries.forEach { style ->
                    RadioSetting(style.settingLabel(),state.holiday.style==style) { action { repo.holidayAppearance { it.copy(style=style) } } }
                }
                SettingsHeading(stringResource(LocalizedStrings.ui_garland_regime))
                GarlandMotion.entries.forEach { motion ->
                    RadioSetting(motion.settingLabel(),state.holiday.motion==motion) { action { repo.holidayAppearance { it.copy(motion=motion) } } }
                }
                Toggle(stringResource(LocalizedStrings.ui_santa_s_cap_on_the_sub),state.holiday.hat) { hat -> action { repo.holidayAppearance { it.copy(hat=hat) } } }
            }
            }
            }
        }
        ExpandableSetting(state.interfaceBlurEnabled,header={
            SettingsHeading(stringResource(LocalizedStrings.ui_interface_blurring))
            Toggle(stringResource(LocalizedStrings.ui_turn_on_the_blur),state.interfaceBlurEnabled) { enabled -> action { repo.interfaceBlurEnabled(enabled) } }
            SettingsHint(stringResource(LocalizedStrings.ui_the_blur_works_on_screens_with_a))
        }) {
            Column {
                val style=state.glassStyle.forDevice()
                if(supportsLiquidGlass) {
                    SettingsHeading(stringResource(LocalizedStrings.glass_style_title))
                    val labels=mapOf(
                        GlassStyle.CLASSIC to LocalizedStrings.glass_style_classic,
                        GlassStyle.SOFT to LocalizedStrings.glass_style_soft,
                        GlassStyle.MEDIUM to LocalizedStrings.glass_style_medium,
                        GlassStyle.STRONG to LocalizedStrings.glass_style_strong,
                        GlassStyle.EXTRA to LocalizedStrings.glass_style_extra
                    )
                    labels.forEach { (option,label) ->
                        RadioSetting(stringResource(label),style==option) { action { repo.glassStyle(option) } }
                    }
                    AnimatedVisibility(style!=GlassStyle.CLASSIC) {
                        Column {
                            SettingsHeading(stringResource(LocalizedStrings.popup_glass_source))
                            RadioSetting(stringResource(LocalizedStrings.popup_glass_screen),state.popupGlassSource==PopupGlassSource.SCREEN) {
                                action { repo.popupGlassSource(PopupGlassSource.SCREEN) }
                            }
                            RadioSetting(stringResource(LocalizedStrings.popup_glass_wallpaper),state.popupGlassSource==PopupGlassSource.WALLPAPER) {
                                action { repo.popupGlassSource(PopupGlassSource.WALLPAPER) }
                            }
                            SettingsHeading(stringResource(LocalizedStrings.glass_highlight_style))
                            RadioSetting(stringResource(LocalizedStrings.glass_highlight_none),!state.glassOutline) {
                                action { repo.glassOutline(false) }
                            }
                            RadioSetting(stringResource(LocalizedStrings.glass_highlight_original),
                                state.glassOutline && state.glassHighlight==GlassHighlight.ORIGINAL) {
                                action { repo.glassHighlight(GlassHighlight.ORIGINAL) }
                            }
                            RadioSetting(stringResource(LocalizedStrings.glass_highlight_volume),
                                state.glassOutline && state.glassHighlight==GlassHighlight.VOLUME) {
                                action { repo.glassHighlight(GlassHighlight.VOLUME) }
                            }
                        }
                    }
                }
                AnimatedVisibility(style==GlassStyle.CLASSIC || style==GlassStyle.SOFT) {
                    Column {
                        var radius by remember(state.interfaceBlur) { mutableFloatStateOf(state.interfaceBlur) }
                        Text(stringResource(LocalizedStrings.ui_strength_of_blur_1_s, radius.toInt()),style=MaterialTheme.typography.labelLarge)
                        Slider(radius,{radius=it},onValueChangeFinished={ action { repo.interfaceBlur(radius) } },
                            valueRange=0f..24f,steps=23)
                    }
                }
                Toggle(stringResource(LocalizedStrings.ui_blurring_the_background_of_message_substrates),state.blurMessageBubbles) { enabled -> action { repo.blurMessageBubbles(enabled) } }
            }
        }
        Column {
        AnimatedVisibility(state.videoCircles,enter=expandVertically(tween(225))+fadeIn(tween(180)),
            exit=shrinkVertically(tween(210))+fadeOut(tween(160))) {
            Column(Modifier.fillMaxWidth().padding(bottom=12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.height(6.dp))
                SettingsHeading(stringResource(LocalizedStrings.video_circle_rim_title))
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
                                    .background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.primaryContainer,MaterialTheme.colorScheme.surface)))) {
                                    VideoPorthole(style,Modifier.fillMaxSize())
                                }
                                Text(style.settingLabel(),style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                Text(stringResource(LocalizedStrings.ui_video_circle_bubbles),Modifier.padding(start=settingsTextInset),style=MaterialTheme.typography.titleSmall)
                CircleBubbles.entries.forEach { mode ->
                    RadioSetting(mode.settingLabel(), state.circleBubbles == mode) { action { repo.circleBubbles(mode) } }
                }
                SettingsHint(stringResource(LocalizedStrings.ui_volume_controls_the_size_and_number_of))
            }
        }
        AnimatedVisibility(radioSendingEnabled(),enter=expandVertically(tween(225))+fadeIn(tween(180)),
            exit=shrinkVertically(tween(210))+fadeOut(tween(160))) {
            val radiogramShape=RoundedCornerShape(20.dp)
            Surface(onClick=openRadiograms,modifier=Modifier.fillMaxWidth().padding(top=6.dp).cardBackdrop(radiogramShape),
                shape=radiogramShape,color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                ListItem(
                    headlineContent={ Text(stringResource(LocalizedStrings.radiogram_settings_title)) },
                    supportingContent={ Text(stringResource(LocalizedStrings.radiogram_settings_summary)) },
                    leadingContent={
                        Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.secondaryContainer,
                            androidx.compose.foundation.shape.CircleShape),contentAlignment=Alignment.Center) {
                            Icon(Icons.Outlined.Sensors,null,tint=MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    },
                    trailingContent={ Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight,null) },
                    colors=ListItemDefaults.colors(containerColor=Color.Transparent)
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        SettingsHeading(stringResource(LocalizedStrings.ui_cards_on_the_chat_list))
        }
        Toggle(stringResource(LocalizedStrings.compact_chat_list),state.compactChatList) { enabled -> action { repo.compactChatList(enabled) } }
        Toggle(stringResource(LocalizedStrings.contact_row_background),state.showContactRowBackground) { enabled ->
            action { repo.showContactRowBackground(enabled) }
        }
        Toggle(stringResource(LocalizedStrings.unread_card_water),state.unreadCardWater,enabled=state.showContactRowBackground) { enabled ->
            action { repo.unreadCardWater(enabled) }
        }
        Toggle(stringResource(LocalizedStrings.red_unread_badges),state.redUnreadBadges) { enabled -> action { repo.redUnreadBadges(enabled) } }
        var opacity by remember(state.chatCardOpacity) { mutableFloatStateOf(state.chatCardOpacity) }
        Text(stringResource(LocalizedStrings.ui_opacity_1_s, ((1f-opacity)*100).roundToInt()))
        Slider(value=1f-opacity,onValueChange={opacity=1f-it},onValueChangeFinished={action { repo.chatCardOpacity(opacity) }},valueRange=0f..0.8f)
        Column {
            Toggle(stringResource(LocalizedStrings.ui_submarine_porthole),state.contactSubmarineRim) { enabled ->
                action { repo.contactSubmarineRim(enabled) }
            }
            AnimatedVisibility(state.contactSubmarineRim,enter=expandVertically(expandFrom=Alignment.Top)+fadeIn(),
                exit=shrinkVertically(shrinkTowards=Alignment.Top)+fadeOut()) {
                Column(Modifier.padding(top=12.dp)) {
                    RadioSetting(stringResource(LocalizedStrings.ui_submarine_rim_thin),!state.contactSubmarinePorthole) {
                        action { repo.contactSubmarinePorthole(false) }
                    }
                    RadioSetting(stringResource(LocalizedStrings.ui_submarine_rim_porthole),state.contactSubmarinePorthole) {
                        action { repo.contactSubmarinePorthole(true) }
                    }
                }
            }
        }
        Column {
            Toggle(stringResource(LocalizedStrings.connection_bezel_toggle),state.contactSubmarineTimer) { enabled ->
                action { repo.contactSubmarineTimer(enabled) }
            }
            AnimatedVisibility(state.contactSubmarineTimer,enter=expandVertically(expandFrom=Alignment.Top)+fadeIn(),
                exit=shrinkVertically(shrinkTowards=Alignment.Top)+fadeOut()) {
                Column(Modifier.padding(top=8.dp)) {
                    Text(stringResource(LocalizedStrings.connection_bezel_range),style=MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),modifier=Modifier.selectableGroup()) {
                        ConnectionBezelRange.entries.forEach { range ->
                            val label=if(range.minutes<60) stringResource(LocalizedStrings.connection_bezel_minutes,range.minutes)
                                else stringResource(LocalizedStrings.connection_bezel_hours,range.minutes/60)
                            FilterChip(selected=state.connectionBezelRange==range,
                                onClick={ action { repo.connectionBezelRange(range) } },label={ Text(label) })
                        }
                    }
                }
            }
        }
        Toggle(stringResource(LocalizedStrings.ui_submarine_shine),state.contactSubmarineShine) { enabled -> action { repo.contactSubmarineShine(enabled) } }
        Toggle(stringResource(LocalizedStrings.submarine_porthole_relief),state.contactSubmarineRelief) { enabled ->
            action { repo.contactSubmarineRelief(enabled) }
        }
        Toggle(stringResource(LocalizedStrings.animate_compact_submarine),state.animateCompactSubmarine) { enabled ->
            action { repo.animateCompactSubmarine(enabled) }
        }
        SettingsHeading(stringResource(LocalizedStrings.conversation_chrome_title))
        RadioSetting(stringResource(LocalizedStrings.conversation_chrome_classic),state.conversationChrome==ConversationChrome.CLASSIC) {
            action { repo.conversationChrome(ConversationChrome.CLASSIC) }
        }
        RadioSetting(stringResource(LocalizedStrings.conversation_chrome_floating),state.conversationChrome==ConversationChrome.FLOATING) {
            action { repo.conversationChrome(ConversationChrome.FLOATING) }
        }
        Crossfade(state.conversationChrome,label="Conversation chrome preview") {
            ConversationChromePreview(it==ConversationChrome.FLOATING)
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_the_shape_of_message_bubbles))
        for((style,label) in listOf(BubbleStyle.ROUND to stringResource(LocalizedStrings.extra_rounded),BubbleStyle.CORNER to stringResource(LocalizedStrings.extra_with_a_corner),BubbleStyle.GROUPED to stringResource(LocalizedStrings.extra_by_author))) {
            RadioSetting(label,state.bubbleStyle==style) { action { repo.bubbleStyle(style) } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_in_author_s_mode_the_adjacent_messages))
        ExpandableSetting(state.mergeMinuteMessages,header={
            Toggle(stringResource(LocalizedStrings.ui_combine_messages_in_a_minute),state.mergeMinuteMessages) { enabled -> action { repo.mergeMinuteMessages(enabled) } }
        }) {
            Toggle(stringResource(LocalizedStrings.ui_show_the_time_of_each_message),state.showEachMessageTime) { enabled -> action { repo.showEachMessageTime(enabled) } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_in_a_common_plaque_one_author_s))
        Toggle(stringResource(LocalizedStrings.ui_show_message_action_labels),state.showMessageActionLabels) { enabled ->
            action { repo.showMessageActionLabels(enabled) }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_reactions))
        Toggle("Реакции отдельно под сообщением",state.separateReactions) { enabled -> action { repo.separateReactions(enabled) } }
        Toggle(stringResource(LocalizedStrings.ui_major_reactions),state.largeReactions) { enabled -> action { repo.largeReactions(enabled) } }
        SettingsHeading(stringResource(LocalizedStrings.ui_status_of_delivery_of_messages))
        Toggle(stringResource(LocalizedStrings.show_direct_delivery_indicator),state.showDirectDeliveryIndicator) { enabled ->
            action { repo.showDirectDeliveryIndicator(enabled) }
        }
        Toggle(stringResource(LocalizedStrings.ui_showing_waiting_to_be_sent),state.showPendingCount) { enabled -> action { repo.showPendingCount(enabled) } }
        ExpandableSetting(state.deliveryMode=="Пузырьки",header={
        for((mode,label) in listOf("Расширенный" to LocalizedStrings.delivery_text,
            "Пузырьки" to LocalizedStrings.delivery_dots,"Галочки" to LocalizedStrings.delivery_checks)) {
            RadioSetting(stringResource(label),state.deliveryMode==mode) { action { repo.deliveryMode(mode) } }
        }
        }) {
            Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                for((status,label) in listOf("в очереди" to LocalizedStrings.delivery_pending,
                    "через WebRTC" to LocalizedStrings.delivery_direct_in_transit,
                    "отправляется через Диск" to LocalizedStrings.delivery_disk_in_transit,
                    "на Диске" to LocalizedStrings.delivery_uploaded,"доставлено" to LocalizedStrings.delivery_delivered,
                    "прочитано" to LocalizedStrings.delivery_read)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        DeliveryMark(status,"Пузырьки")
                        Text(stringResource(label),style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        SettingsHeading(stringResource(LocalizedStrings.typing_placement_title))
        Toggle(stringResource(LocalizedStrings.typing_above_composer),state.typingStatusBelowComposer,enabled=state.internetMessages) { enabled ->
            action { repo.typingStatusBelowComposer(enabled) }
        }
        if(!state.internetMessages) SettingsHint(stringResource(LocalizedStrings.typing_placement_requires_direct))
        SettingsHeading(stringResource(LocalizedStrings.ui_font_and_readability))
        var textScale by remember(state.fontScale) { mutableFloatStateOf(state.fontScale) }
        Text(stringResource(LocalizedStrings.ui_text_size_1_s, (textScale*100).toInt()),Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleSmall)
        Slider(value = textScale,onValueChange = { textScale = it },onValueChangeFinished = { action { repo.typography(textScale,state.fontStyle,state.boldText) } },valueRange = 1f..1.6f,steps = 5)
        for(pair in listOf("system" to stringResource(LocalizedStrings.extra_systemic),"sans" to stringResource(LocalizedStrings.extra_no_serifs),"serif" to stringResource(LocalizedStrings.extra_with_serifs),"mono" to stringResource(LocalizedStrings.extra_mono_widthed)).chunked(2)) {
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
        val invertPattern=if(dark) state.invertDarkOceanWallpaper else state.invertLightOceanWallpaper
        for(list in listOf(true,false)) {
            val customKey = if(list) state.listWallpaper else state.chatWallpaper
            val key = if(list) state.effectiveListWallpaper else state.conversationWallpaper
            val screen = if(list) "list" else "chat"
            val brightness = state.conversationWallpaperBrightness(screen,customKey.isEmpty())
            val brightnessDraft = remember(screen) { mutableStateOf<Float?>(null) }
            Surface(shape = RoundedCornerShape(20.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if(list) "Фон списка чатов" else "Фон переписки",style = MaterialTheme.typography.titleSmall)
                    Toggle(
                        stringResource(LocalizedStrings.ocean_wallpaper_title),
                        if(list) state.listOceanWallpaperEnabled else state.oceanWallpaperEnabled,
                        enabled=!busy && customKey.isEmpty()
                    ) { enabled ->
                        action(markBusy=false) { repo.oceanWallpaperEnabled(list,enabled) }
                    }
                    SettingsHint(stringResource(LocalizedStrings.ocean_wallpaper_hint))
                    Box(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface).semantics {
                            contentDescription=if(list) "Предпросмотр фона списка чатов" else "Предпросмотр фона переписки"
                        },contentAlignment=Alignment.Center) {
                        SceneWallpaper(rememberLoadedWallpaper(repo,key,invertPattern=invertPattern),brightness,
                            liveBrightness={brightnessDraft.value ?: brightness},oceanBase=key.isOceanWallpaper)
                        androidx.compose.animation.AnimatedVisibility(key.isEmpty()) {
                            Text(stringResource(LocalizedStrings.ocean_wallpaper_off),color=MaterialTheme.colorScheme.onSurfaceVariant,
                                style=MaterialTheme.typography.bodyMedium)
                        }
                    }
                    WallpaperLightSlider(stringResource(LocalizedStrings.extra_brightness),brightness,brightnessDraft,enabled=key.isNotEmpty()) {
                        action { repo.wallpaperBrightness(screen,it) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !busy,onClick = { targetList = list; picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text(if(customKey.isEmpty()) "Выбрать фото" else "Изменить") }
                        AnimatedVisibility(customKey.isNotEmpty()) { TextButton(enabled = !busy,onClick = { action { repo.wallpaper(list,null) } }) { Text(stringResource(LocalizedStrings.ui_put_it_away)) } }
                    }
                }
            }
        }
        AnimatedVisibility(state.effectiveListWallpaper.isOceanWallpaper || state.conversationWallpaper.isOceanWallpaper) {
            val label=if(dark) LocalizedStrings.ocean_wallpaper_invert_dark else LocalizedStrings.ocean_wallpaper_invert_light
            Toggle(stringResource(label),invertPattern) { enabled ->
                action(markBusy=false) { repo.invertOceanWallpaper(dark,enabled) }
            }
        }
        Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(stringResource(LocalizedStrings.ui_background_groups),style=MaterialTheme.typography.titleSmall)
                WallpaperLightSlider(stringResource(LocalizedStrings.extra_brightness),state.conversationWallpaperBrightness("group",state.conversationWallpaper.isOceanWallpaper),
                    remember { mutableStateOf<Float?>(null) }) {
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
        Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(stringResource(LocalizedStrings.message_bubble_colors),style=MaterialTheme.typography.titleSmall)
                MessageBubbleColorSetting(true,state.outgoingBubbleTint) { rgb ->
                    action { repo.messageBubbleTint(true,rgb) }
                }
                MessageBubbleColorSetting(false,state.incomingBubbleTint) { rgb ->
                    action { repo.messageBubbleTint(false,rgb) }
                }
            }
        }
        AnimatedVisibility(state.chatWallpaper.isNotEmpty() || state.groups.any { !it.closed && it.wallpaper!=null }) {
            Toggle(stringResource(LocalizedStrings.ui_wallpaper_accent),state.conversationWallpaperAccent) { enabled ->
                action { repo.conversationWallpaperAccent(enabled) }
            }
        }
        Toggle(stringResource(LocalizedStrings.audio_header_equalizer),state.showHeaderEqualizer) {
            action { repo.showHeaderEqualizer(it) }
        }
        AnimatedVisibility(state.showHeaderEqualizer) {
            val preview=remember { floatArrayOf(.24f,.32f,.41f,.52f,.66f,.73f,.82f,.72f,.61f,.52f,.46f,.58f,
                .71f,.82f,.91f,.72f,.54f,.43f,.34f,.45f,.51f,.41f,.32f,.27f) }
            var intensity by remember(state.headerEqualizerIntensity) { mutableFloatStateOf(state.headerEqualizerIntensity) }
            var blur by remember(state.headerEqualizerBlur) { mutableFloatStateOf(state.headerEqualizerBlur) }
            var colorDialog by remember { mutableStateOf(false) }
            val colorLabel=stringResource(LocalizedStrings.audio_header_equalizer_color)
            Column {
                AudioSpectrumBars(state.headerEqualizerColor,intensity,blur,state.headerEqualizerEffect,
                    Modifier.fillMaxWidth().height(42.dp)) { preview }
                Text(stringResource(LocalizedStrings.audio_header_equalizer_intensity,(intensity*100).roundToInt()))
                Slider(intensity,{ intensity=it },onValueChangeFinished={ action { repo.headerEqualizerIntensity(intensity) } })
                if(android.os.Build.VERSION.SDK_INT>=31) {
                    Text(stringResource(LocalizedStrings.audio_header_equalizer_blur,blur.roundToInt()))
                    Slider(blur,{ blur=it },onValueChangeFinished={ action { repo.headerEqualizerBlur(blur) } },
                        valueRange=0f..MAX_HEADER_EQUALIZER_BLUR_DP,steps=MAX_HEADER_EQUALIZER_BLUR_DP.toInt()-1)
                }
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),modifier=Modifier.selectableGroup()) {
                    HeaderEqualizerEffect.entries.forEach { effect ->
                        val label=when(effect) {
                            HeaderEqualizerEffect.NONE -> LocalizedStrings.audio_header_effect_none
                            HeaderEqualizerEffect.SHIMMER -> LocalizedStrings.audio_header_effect_shimmer
                            HeaderEqualizerEffect.WAVE -> LocalizedStrings.audio_header_effect_wave
                        }
                        FilterChip(selected=state.headerEqualizerEffect==effect,
                            onClick={ action { repo.headerEqualizerEffect(effect) } },label={ Text(stringResource(label)) })
                    }
                }
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick={ colorDialog=true }) { Text(colorLabel) }
                    TextButton(onClick={ action { repo.headerEqualizerColor(-1) } },enabled=state.headerEqualizerColor>=0) {
                        Text(stringResource(LocalizedStrings.audio_header_equalizer_palette_color))
                    }
                }
                if(colorDialog) {
                    val selected=state.headerEqualizerColor.takeIf { it>=0 } ?: MaterialTheme.colorScheme.primary.toArgb()
                    AppearanceColorDialog(colorLabel,selected,close={ colorDialog=false },apply={ rgb ->
                        action { repo.headerEqualizerColor(rgb) }
                        colorDialog=false
                    }) { rgb ->
                        AudioSpectrumBars(rgb,intensity,blur,state.headerEqualizerEffect,
                            Modifier.fillMaxWidth().height(42.dp)) { preview }
                    }
                }
            }
        }
        Toggle(stringResource(LocalizedStrings.audio_header_track_details),state.showHeaderTrackDetails) {
            action { repo.showHeaderTrackDetails(it) }
        }
        AnimatedVisibility(state.showHeaderTrackDetails) {
            Toggle(stringResource(LocalizedStrings.audio_header_track_bitrate),state.showHeaderTrackBitrate) {
                action { repo.showHeaderTrackBitrate(it) }
            }
        }
        AnimatedVisibility(state.secretAppearance) { Column(verticalArrangement=Arrangement.spacedBy(12.dp)) { SecretAppearanceSettings(state,repo.identity.id,
            setLogo={ mode,seconds -> action { repo.wordmark(mode,seconds) } },setNick={ rgb,mode,seconds -> action { repo.nickTint(rgb,mode,seconds) } },
            disable={action { repo.resetSecretAppearance(); feedback("Обычное оформление восстановлено",true) }}) } }
        } else {
        SettingsHeading(stringResource(LocalizedStrings.ui_chat_list))
        Toggle(stringResource(LocalizedStrings.ui_showing_contact_folders),state.showContactFolders) { action { repo.showContactFolders(it) } }
        SettingsHint(stringResource(LocalizedStrings.ui_showing_contact_folders_hint))
        AnimatedVisibility(state.showContactFolders) {
            Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Toggle(stringResource(LocalizedStrings.show_chats_category_label),state.showChatsCategoryLabel) {
                    action { repo.showChatsCategoryLabel(it) }
                }
                Toggle(stringResource(LocalizedStrings.show_custom_category_labels),state.showCustomCategoryLabels) {
                    action { repo.showCustomCategoryLabels(it) }
                }
            }
        }
        Toggle(stringResource(LocalizedStrings.ui_showing_save),state.showSavedChat) { show -> action { repo.setShowSavedChat(show) } }
        SettingsHint(stringResource(LocalizedStrings.ui_showing_save_hint))
        SettingsHint(stringResource(LocalizedStrings.ui_hiding_or_returning_personal_chat_in_the))
        AnimatedVisibility(state.callsEnabled && state.experimentalVideo) {
            Toggle(stringResource(LocalizedStrings.ui_separate_video_call_button),state.videoShortcut) { enabled -> action { repo.videoShortcut(enabled) } }
        }
        Toggle(stringResource(LocalizedStrings.ui_chosen_button_in_dialogues),state.favoriteShortcut) { enabled -> action { repo.setFavoriteShortcut(enabled) } }
        Toggle(stringResource(LocalizedStrings.ui_the_anchoring_button_in_the_dialogues),state.pinShortcut) { enabled -> action { repo.setPinShortcut(enabled) } }
        SettingsHint(stringResource(LocalizedStrings.ui_the_buttons_lead_to_the_last_message))
        SettingsHeading(stringResource(LocalizedStrings.message_menu))
        RadioSetting(stringResource(LocalizedStrings.message_menu_classic),!state.zoomMessageMenu) { action { repo.zoomMessageMenu(false) } }
        RadioSetting(stringResource(LocalizedStrings.message_menu_focus),state.zoomMessageMenu) { action { repo.zoomMessageMenu(true) } }
        Toggle(stringResource(LocalizedStrings.open_keyboard_on_reply),state.openKeyboardOnReply) { enabled ->
            action { repo.openKeyboardOnReply(enabled) }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_location_of_the_paper_clip))
        RadioSetting(stringResource(LocalizedStrings.extra_next_to_the_emoji),!state.attachmentShortcut && !state.attachmentInsideComposer) {
            action { repo.setAttachmentShortcut(false); repo.setAttachmentInsideComposer(false) }
        }
        RadioSetting(stringResource(LocalizedStrings.extra_in_the_mailing_hat),state.attachmentShortcut) { action { repo.setAttachmentShortcut(true) } }
        RadioSetting(stringResource(LocalizedStrings.extra_inside_the_input_field),state.attachmentInsideComposer && !state.attachmentShortcut) { action { repo.setAttachmentInsideComposer(true) } }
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
        RadioSetting(stringResource(LocalizedStrings.extra_android_media_controls),!originMode) {
            action { repo.originAudioPlayer(false); SharedAudio.refreshNotice() }
        }
        ExpandableSetting(originMode,header={
        RadioSetting(stringResource(LocalizedStrings.extra_origin_space),originMode,enabled=AudioNotice.supportsOrigin) {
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
        val recordingEnabled=state.voiceMessages || state.videoCircles
        val canSwitch=state.voiceMessages || state.videoCircles &&
            context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)
        var previousSwitch by remember { mutableStateOf(canSwitch) }
        var previousVideo by remember { mutableStateOf(state.videoCircles) }
        SideEffect {
            if(recordingEnabled) {
                previousSwitch=canSwitch
                previousVideo=state.videoCircles
            }
        }
        ExpandableSetting(recordingEnabled,header={
            Toggle(stringResource(LocalizedStrings.ui_voice_communications),state.voiceMessages) { action {repo.voiceMessages(it)} }
            Toggle(stringResource(LocalizedStrings.audio_playhead_toggle),state.showAudioPlayhead) { action {repo.showAudioPlayhead(it)} }
            Toggle(stringResource(LocalizedStrings.ui_video_messages),state.videoCircles) { action { repo.videoCircles(it) } }
            Toggle(stringResource(LocalizedStrings.radiogram_settings_send),radioSendingEnabled()) { enabled ->
                setRadioSendingEnabled(context,enabled)
            }
        }) {
            val showSwitch=if(recordingEnabled) canSwitch else previousSwitch
            Column {
                AnimatedVisibility(showSwitch,
                    enter=expandVertically(tween(210),expandFrom=Alignment.Top)+fadeIn(tween(160)),
                    exit=shrinkVertically(tween(210),shrinkTowards=Alignment.Top)+fadeOut(tween(160))) {
                    Column(Modifier.padding(bottom=8.dp)) {
                    SettingsHeading(stringResource(LocalizedStrings.recording_switch_title))
                    RadioSetting(stringResource(LocalizedStrings.recording_switch_swipe),!state.tapSwitchRecordingMode) {
                        action { repo.tapSwitchRecordingMode(false) }
                    }
                    RadioSetting(stringResource(LocalizedStrings.recording_switch_tap),state.tapSwitchRecordingMode) {
                        action { repo.tapSwitchRecordingMode(true) }
                    }
                    }
                }
                val recordingHint=when {
                    !showSwitch -> LocalizedStrings.recording_gesture_hold
                    state.tapSwitchRecordingMode -> LocalizedStrings.recording_gesture_tap
                    else -> LocalizedStrings.recording_gesture_switch
                }
                AnimatedContent(targetState=recordingHint,label="Recording gesture hint",
                    transitionSpec={
                        (fadeIn(tween(160,delayMillis=50)) togetherWith fadeOut(tween(120)))
                            .using(SizeTransform { _,_ -> tween(210,easing=FastOutSlowInEasing) })
                    }) { hint ->
                    SettingsHint(stringResource(hint))
                }
                AnimatedVisibility(state.videoCircles || !recordingEnabled && previousVideo,
                    enter=expandVertically(tween(225))+fadeIn(tween(180)),
                    exit=shrinkVertically(tween(210))+fadeOut(tween(160))) {
                    Column(Modifier.fillMaxWidth().padding(top=8.dp)) {
                        val cameras=remember(context) { videoCircleCameras(context) }
                        Toggle("Запоминать последнюю камеру",state.rememberCircleCamera,enabled=state.videoCircles) {
                            action { repo.rememberCircleCamera(it) }
                        }
                        SettingsHint("Открывать видеокружок с камеры, на которую записали предыдущий.")
                        if(cameras.any { it.stabilization }) {
                            Toggle("Стабилизация видеокружков",state.circleStabilization,enabled=state.videoCircles) {
                                action { repo.circleStabilization(it) }
                            }
                            SettingsHint("Работает на всех камерах, которые поддерживают стабилизацию.")
                        }
                        if(cameras.any { it.teleZoom!=null }) {
                            Toggle("Супер-зум в видеокружках",state.circleTelephoto,enabled=state.videoCircles) {
                                action { repo.circleTelephoto(it) }
                            }
                            SettingsHint("Добавляет кнопку приближения на задней камере. Объектив выбирает устройство.")
                        }
                        Toggle(stringResource(LocalizedStrings.ui_record_a_video_circle_while_holding_the),state.holdVideoCircle,enabled=state.videoCircles) {
                            action { repo.holdVideoCircle(it) }
                        }
                    }
                }
            }
        }
        ExpandableSetting(state.voiceMessages && state.voiceStartVibration,header={
            Toggle(stringResource(LocalizedStrings.ui_short_vibration_before_recording),state.voiceStartVibration,enabled=state.voiceMessages) { action {repo.voiceStartVibration(it)} }
        }) { VoiceHapticSettings() }
        Toggle(stringResource(LocalizedStrings.close_voice_player_on_end), state.closeVoicePlayerOnEnd) { enabled ->
            action { repo.closeVoicePlayerOnEnd(enabled) }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_video_playback))
        Text(stringResource(LocalizedStrings.ui_scroll_media),Modifier.padding(horizontal=settingsTextInset),
            style=MaterialTheme.typography.titleMedium)
        val scrollMediaOptions=listOf(
            ScrollMediaMode.AUTO to LocalizedStrings.ui_scroll_media_auto,
            ScrollMediaMode.PAUSE to LocalizedStrings.ui_scroll_media_pause,
            ScrollMediaMode.PLAY to LocalizedStrings.ui_scroll_media_play
        )
        for((mode,label) in scrollMediaOptions) {
            RadioSetting(stringResource(label),state.scrollMediaMode==mode) { action { repo.scrollMediaMode(mode) } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_scroll_media_hint))
        Toggle("Повторять GIF и видеокружки в истории",state.loopHistoryMedia) { enabled ->
            action { repo.loopHistoryMedia(enabled) }
        }
        SettingsHint("GIF повторяются в видимой части истории, видеокружок — пока он в фокусе.")
        Toggle(stringResource(LocalizedStrings.ui_close_floating_video_on_end),state.closeFloatingVideoOnEnd) { enabled ->
            action { repo.closeFloatingVideoOnEnd(enabled) }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_warehouse))
        Text(stringResource(LocalizedStrings.ui_preserving_gifs),Modifier.padding(horizontal=settingsTextInset),style=MaterialTheme.typography.titleMedium)
        RadioSetting(stringResource(LocalizedStrings.extra_in_files),!state.saveGifInCache) { action { repo.saveGifInCache(false) } }
        RadioSetting(stringResource(LocalizedStrings.gif_library_title),state.saveGifInCache) { action { repo.saveGifInCache(true) } }
        SettingsHint(stringResource(LocalizedStrings.ui_cache_gifs_are_available_for_quick_selection))
        GifLibrarySettings(repo)
        val attachmentStorageModifier = if (focusAttachmentStorage) {
            Modifier.onPlaced { requestedSectionOffset = it.positionInParent().y.roundToInt() }
        } else Modifier
        AttachmentCacheSettings(repo, modifier = attachmentStorageModifier)
        SharedDiskSettings(repo)
        SettingsHeading(stringResource(LocalizedStrings.rotation_title))
        ExpandableSetting(state.autoRotateScreen,header={
            Toggle(stringResource(LocalizedStrings.rotation_auto),state.autoRotateScreen) { enabled -> action { repo.autoRotateScreen(enabled) } }
            SettingsHint(stringResource(LocalizedStrings.rotation_hint))
        }) {
            Toggle(stringResource(LocalizedStrings.rotation_force),state.forceAutoRotateScreen) { enabled -> action { repo.forceAutoRotateScreen(enabled) } }
            SettingsHint(stringResource(LocalizedStrings.rotation_force_hint))
        }
        Box(if (focusDiagnostics) Modifier.onPlaced { requestedSectionOffset = it.positionInParent().y.roundToInt() } else Modifier) {
            SettingsHeading(stringResource(LocalizedStrings.ui_diagnostics))
        }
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
        SettingsActionButton(stringResource(LocalizedStrings.macro_title),Modifier.fillMaxWidth(),onClick=openMacros)
        Spacer(Modifier.height(24.dp))
        }
    }
}
@Composable private fun BackgroundReceptionSettings(pollSeconds:Int,changePollSeconds:(Int)->Unit) {
    val context = LocalContext.current
    val receptionStatus by app.submarine.BackgroundConnection.status.collectAsState()
    var backgroundEnabled by remember(context) { mutableStateOf(app.submarine.BackgroundConnection.enabled(context)) }
    DisposableEffect(context) {
        val preferences=context.getSharedPreferences("background-connection",android.content.Context.MODE_PRIVATE)
        val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,_ ->
            backgroundEnabled=app.submarine.BackgroundConnection.enabled(context)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Column {
        Toggle(stringResource(LocalizedStrings.ui_continuous_background_link),backgroundEnabled) { app.submarine.BackgroundConnection.setEnabled(context,it) }
        AnimatedVisibility(backgroundEnabled) {
            Column(Modifier.padding(top=12.dp)) {
                Text(receptionStatus,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.primary)
                SettingsHint(stringResource(LocalizedStrings.ui_waiting_for_messages_and_calls_when_the))
                SettingsHeading(stringResource(LocalizedStrings.ui_intensity_of_background_exchange))
                val options=listOf(2 to LocalizedStrings.extra_often,15 to LocalizedStrings.extra_15_seconds,60 to LocalizedStrings.extra_just_a_minute)
                for((seconds,label) in options) {
                    RadioSetting(stringResource(label),pollSeconds==seconds) { changePollSeconds(seconds) }
                }
                SettingsHint(stringResource(LocalizedStrings.ui_during_downtime_the_spacing_gradually_increases_and))
            }
        }
    }
}

@Composable fun NotificationSettings(repo:Repository) {
    val state by repo.state.collectAsState()
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    val invitations=(context.applicationContext as app.submarine.SubmarineApp).publicGroupJoin
    var contactInvitations by remember { mutableStateOf(false) }
    var invitationHosting by remember { mutableStateOf(false) }
    if(contactInvitations) ContactInvitationsDialog(state,invitations,close={contactInvitations=false})
    if(invitationHosting) InvitationHostingDialog(repo,invitations) { invitationHosting=false }
    val scroll=rememberScrollState()
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(stringResource(LocalizedStrings.ui_notifications),style=MaterialTheme.typography.headlineLarge)
        AlertPreferences()
        VpnNoticeSetting()
        Toggle("Показывать уведомления о способе доставки",state.showTransportNotices) { enabled ->
            scope.launch { repo.showTransportNotices(enabled) }
        }
        SettingsHint("Если выключено, во время попытки прямого соединения появляется тонкое кольцо на аватаре.")
        SettingsHeading(stringResource(LocalizedStrings.ui_permits_and_background_work))
        BackgroundReceptionSettings(state.backgroundPollSeconds) { seconds -> scope.launch { repo.backgroundPollSeconds(seconds) } }
        EconomyReceptionSettings()
        app.submarine.push.PushRelaySettings()
        MenuOption(Icons.Outlined.PersonAdd,"Быстрый обмен контактами",
            "Двусторонние ссылки и заявки в контакты",
            {contactInvitations=true},true)
        InvitationHostingMenuOption(state) { invitationHosting=true }
        PermissionSettings { MessageNotifications.update(context,repo) }
        SettingsHint(stringResource(LocalizedStrings.ui_if_you_re_permanently_disabled_or_android))
        SettingsHeading(stringResource(LocalizedStrings.ui_activity_and_background_exchange))
        Toggle(stringResource(LocalizedStrings.internet_messages_title),state.internetMessages) { enabled ->
            scope.launch { repo.internetMessages(enabled) }
        }
        SettingsHint(stringResource(LocalizedStrings.internet_messages_hint))
        if(!app.submarine.BuildConfig.GROUP_BOT) {
            DirectMessagePrioritySettings(repo,state)
            DirectChatIdleSettings(repo,state.chatIdlePolicy)
        }
        AnimatedVisibility(state.internetMessages) {
            Column {
                SettingsHeading(stringResource(LocalizedStrings.direct_probe_timing))
                RadioSetting(stringResource(LocalizedStrings.direct_probe_on_open),state.directProbeOnOpen) {
                    scope.launch { repo.directProbeOnOpen(true) }
                }
                RadioSetting(stringResource(LocalizedStrings.direct_probe_after_message),!state.directProbeOnOpen) {
                    scope.launch { repo.directProbeOnOpen(false) }
                }
                SettingsHint(stringResource(LocalizedStrings.direct_probe_disk_load))
            }
        }
    }
}

@Composable internal fun EconomyReceptionSettings(showHintWhenOff:Boolean=false) {
    val context=LocalContext.current
    val economy by DiskSyncJob.economy.collectAsState()
    Column {
        Toggle(stringResource(LocalizedStrings.background_economy_title),economy!=null) {
            DiskSyncJob.setEconomy(context,if(it) DiskSyncJob.savedInterval(context) else null)
        }
        if(showHintWhenOff) SettingsHint(stringResource(LocalizedStrings.background_economy_hint))
        AnimatedVisibility(economy!=null) {
            Column(Modifier.padding(top=12.dp)) {
                if(!showHintWhenOff) SettingsHint(stringResource(LocalizedStrings.background_economy_hint))
                for(minutes in DiskSyncJob.economyMinutes) {
                    RadioSetting(stringResource(LocalizedStrings.background_economy_minutes,minutes),economy==minutes) {
                        DiskSyncJob.setEconomy(context,minutes)
                    }
                }
            }
        }
    }
}

@Composable internal fun PrivacySettings(repo: Repository, openAttachmentStorage: () -> Unit) {
    val state by repo.state.collectAsState()
    val scroll=rememberScrollState()
    val scope=rememberCoroutineScope()
    val feedback=LocalSettingsFeedback.current
    fun save(update:suspend ()->Unit) {
        scope.launch {
            try { update() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { feedback(e.message ?: "Не удалось сохранить настройку",false) }
        }
    }
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(stringResource(LocalizedStrings.lock_privacy_settings),style=MaterialTheme.typography.headlineLarge)
        AppLockSettings()
        SettingsActionButton(stringResource(LocalizedStrings.attachment_cache_plaintext), onClick = openAttachmentStorage)
        SettingsHeading(stringResource(LocalizedStrings.ui_communication_and_privacy))
        Toggle(stringResource(LocalizedStrings.ui_display_activity_status),state.showActivity) { save { repo.showActivity(it) } }
        SettingsHint(stringResource(LocalizedStrings.ui_messages_and_status_changes_indicate_activity_the))
        Toggle(stringResource(LocalizedStrings.ui_report_the_reading),state.sendReadReceipts) { save { repo.setReadReceipts(it) } }
        SettingsHint(stringResource(LocalizedStrings.ui_if_it_is_turned_off_the_person))
        Toggle(stringResource(LocalizedStrings.send_typing_status),state.sendTypingStatus) { save { repo.sendTypingStatus(it) } }
        SettingsHint(stringResource(LocalizedStrings.send_typing_status_hint))
        Toggle(stringResource(LocalizedStrings.ui_maintain_online_status_while_the_application_is),state.keepOnline) { save { repo.keepOnline(it) } }
        SettingsHint(stringResource(LocalizedStrings.ui_once_every_three_minutes_the_contacts_receive))
        NotificationPrivacyPreferences()
    }
}

@Composable private fun MessageBubbleColorSetting(outgoing:Boolean,tint:Int,save:(Int)->Unit) {
    var editing by remember { mutableStateOf(false) }
    val colors=MaterialTheme.colorScheme
    val base=if(outgoing) colors.secondaryContainer else colors.surfaceContainer
    val label=stringResource(if(outgoing) LocalizedStrings.outgoing_message_bubble_color else LocalizedStrings.incoming_message_bubble_color)
    OutlinedButton(
        onClick={ editing=true },
        modifier=Modifier.fillMaxWidth(),
        colors=ButtonDefaults.outlinedButtonColors(
            containerColor=messageBubbleColor(base,tint),
            contentColor=colors.onSurface
        )
    ) { Text(label) }
    if(tint>=0) TextButton(onClick={ save(-1) }) { Text(stringResource(LocalizedStrings.message_bubble_theme_color)) }
    if(editing) {
        val initial=tint.takeIf { it>=0 } ?: colors.primary.toArgb()
        AppearanceColorDialog(label,initial,close={ editing=false },apply={ rgb ->
            editing=false
            save(rgb)
        }) { rgb ->
            Surface(
                shape=RoundedCornerShape(18.dp),
                color=messageBubbleColor(base,rgb),
                contentColor=colors.onSurface
            ) { Text(label,Modifier.padding(horizontal=14.dp,vertical=10.dp)) }
        }
    }
}

@Composable private fun WallpaperLightSlider(label:String,value:Float,draft:MutableState<Float?>,enabled:Boolean=true,save:(Float)->Unit) {
    LaunchedEffect(value) {
        if(draft.value==value) draft.value=null
    }
    val displayed=draft.value ?: value
    Text("$label · ${(displayed*100).toInt()}%",style=MaterialTheme.typography.labelLarge)
    Slider(displayed,{draft.value=it},onValueChangeFinished={draft.value?.let(save)},enabled=enabled,valueRange=.1f..1f)
}

@Composable internal fun BoxScope.WallpaperTopFade() {
    val statusHeight=WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(statusHeight+32.dp)
        .background(androidx.compose.ui.graphics.Brush.verticalGradient(
            listOf(Color.Black.copy(alpha=.20f),Color.Transparent))))
}

private val wallpaperFrames=object:android.util.LruCache<String,android.graphics.Bitmap>(28*1024*1024) {
    override fun sizeOf(key:String,value:android.graphics.Bitmap)=value.allocationByteCount
}
private val oceanWallpaperLoads=kotlinx.coroutines.sync.Mutex()

internal data class LoadedWallpaper(val bitmap:android.graphics.Bitmap?)

private suspend fun loadOceanWallpaper(resources:Resources,resource:Int,cacheKey:String,palette:String,light:Boolean,
    invertPattern:Boolean):android.graphics.Bitmap? = oceanWallpaperLoads.withLock {
    wallpaperFrames.get(cacheKey) ?: renderOceanWallpaper(resources,resource,palette,light,invertPattern)
        ?.also { wallpaperFrames.put(cacheKey,it) }
}

private fun CacheDrawScope.recordWallpaper(layer:GraphicsLayer,image:ImageBitmap,viewport:IntSize,effect:RenderEffect?) {
    layer.renderEffect=effect
    layer.record(this,layoutDirection,viewport) {
        drawWallpaper(image)
    }
}

private fun DrawScope.drawWallpaper(image:ImageBitmap,alpha:Float=1f) {
    val scale=maxOf(size.width/image.width,size.height/image.height)
    val width=(image.width*scale).roundToInt().coerceAtLeast(1)
    val height=(image.height*scale).roundToInt().coerceAtLeast(1)
    drawImage(image,dstOffset=IntOffset(((size.width-width)/2).roundToInt(),((size.height-height)/2).roundToInt()),
        dstSize=IntSize(width,height),alpha=alpha)
}

@Composable internal fun rememberLoadedWallpaper(repo:Repository,key:String,groupFile:Attachment?=null,owner:String="",
    invertPattern:Boolean=LocalOceanWallpaperInverse.current,eagerPreview:Boolean=false):LoadedWallpaper? {
    val builtIn=groupFile==null && key.isOceanWallpaper
    val light=MaterialTheme.colorScheme.background.luminance()>=.5f
    val resources=LocalContext.current.resources
    val landscape=androidx.compose.ui.platform.LocalConfiguration.current.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val oceanResource=if(landscape) app.submarine.R.drawable.ocean_wallpaper_landscape else app.submarine.R.drawable.ocean_wallpaper_portrait
    val otherOceanResource=if(landscape) app.submarine.R.drawable.ocean_wallpaper_portrait else app.submarine.R.drawable.ocean_wallpaper_landscape
    val cacheKey=groupFile?.let { "$owner/${it.sha256}" } ?: if(builtIn) "$key/$oceanResource/$light/$invertPattern" else key
    val otherOceanKey="$key/$otherOceanResource/$light/$invertPattern"
    return androidx.compose.runtime.key(repo,cacheKey) {
        val cached=remember { wallpaperFrames.get(cacheKey)?.let(::LoadedWallpaper) }
        val fallback=remember(eagerPreview) {
            if(!builtIn || cached!=null) null else {
                val preview=if(eagerPreview) {
                    val previewKey="$cacheKey/preview"
                    wallpaperFrames.get(previewKey)
                        ?: renderOceanWallpaper(resources,oceanResource,key.substringAfter('/'),light,invertPattern,sampleSize=8)
                            ?.also { wallpaperFrames.put(previewKey,it) }
                } else null
                (preview ?: wallpaperFrames.get(otherOceanKey))?.let(::LoadedWallpaper)
            }
        }
        produceState(if(cacheKey.isEmpty()) LoadedWallpaper(null) else cached ?: fallback,cacheKey) {
            if(cacheKey.isNotEmpty() && cached==null) {
                for(attempt in 0..2) {
                    val bitmap=try {
                        withContext(Dispatchers.IO) {
                            if(builtIn) {
                                loadOceanWallpaper(resources,oceanResource,cacheKey,key.substringAfter('/'),light,invertPattern)
                            }
                            else {
                                val bytes=if(groupFile!=null) repo.attachmentBytes(owner,groupFile) else repo.wallpaperBytes(key)
                                android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size)
                            }
                        }
                    } catch(e:CancellationException) { throw e } catch(_:Exception) { null }
                    if(bitmap!=null) {
                        if(!builtIn) wallpaperFrames.put(cacheKey,bitmap)
                        value=LoadedWallpaper(bitmap)
                        break
                    }
                    if(attempt<2) delay(150L*(attempt+1))
                }
                if(value==null) value=LoadedWallpaper(null)
            }
            if(builtIn && value?.bitmap!=null && wallpaperFrames.get(otherOceanKey)==null) {
                try {
                    withContext(Dispatchers.IO) {
                        loadOceanWallpaper(resources,otherOceanResource,otherOceanKey,key.substringAfter('/'),light,invertPattern)
                    }
                } catch(e:CancellationException) { throw e } catch(_:Exception) { }
            }
        }.value
    }
}

/** Keep the outgoing screen visible briefly if the first wallpaper frame is being prepared. */
@Composable internal fun rememberWallpaperEntryReady(destination:Any?,entering:Boolean,wallpaperReady:Boolean):Boolean {
    val latestReady by rememberUpdatedState(wallpaperReady)
    var allowed by remember(destination) { mutableStateOf(false) }
    LaunchedEffect(destination,entering) {
        if(entering && !allowed) {
            withTimeoutOrNull(450L) { snapshotFlow { latestReady }.first { it } }
            allowed=true
        }
    }
    return allowed || wallpaperReady
}

@Composable internal fun SceneWallpaper(repo:Repository,key:String,groupFile:Attachment?=null,owner:String="",brightness:Float=.45f,
    regions:WallpaperBackdrop?=null,blurRadius:Float=LocalBlurRadius.current,liveBrightness:(()->Float)?=null) {
    SceneWallpaper(rememberLoadedWallpaper(repo,key,groupFile,owner),brightness,regions,blurRadius,liveBrightness,
        oceanBase=groupFile==null && key.isOceanWallpaper)
}

@Composable internal fun SceneWallpaper(loaded:LoadedWallpaper?,brightness:Float,regions:WallpaperBackdrop?=null,
    blurRadius:Float=LocalBlurRadius.current,liveBrightness:(()->Float)?=null,oceanBase:Boolean=false,revealOnEnter:Boolean=false,
    wallpaperBlur:Dp=0.dp,wallpaperTint:Color=Color.Transparent) {
    val reveal=remember(revealOnEnter) { if(revealOnEnter) Animatable(.30f) else null }
    if(reveal!=null) LaunchedEffect(reveal) { reveal.animateTo(1f,tween(280)) }
    var blend by remember { mutableStateOf(Animatable(1f)) }
    var displayed by remember { mutableStateOf(loaded?.bitmap) }
    var previous by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(loaded) {
        if(loaded!=null && loaded.bitmap!==displayed) {
            val transition=Animatable(0f)
            previous=displayed
            displayed=loaded.bitmap
            blend=transition
            transition.animateTo(1f,tween(300))
            previous=null
        }
    }
    val background=MaterialTheme.colorScheme.background
    val base=if(!oceanBase) background else if(background.luminance()>=.5f) Color.White else Color.Black
    val style=LocalGlassStyle.current
    val light=androidx.compose.animation.core.animateFloatAsState(brightness,tween(300),label="Wallpaper brightness")
    val latestBrightness=rememberUpdatedState(liveBrightness)
    val dim:()->Color=remember(base,light,reveal,wallpaperTint) {
        { wallpaperTint.compositeOver(base.copy(alpha=1f-(latestBrightness.value?.invoke() ?: light.value)*(reveal?.value ?: 1f))) }
    }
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
    SideEffect {
        regions?.layers=layers
        regions?.dim=dim
    }
    val place=if(regions==null) Modifier else Modifier.onGloballyPositioned { regions.origin=it.localToScreen(Offset.Zero) }
    val sampleBlur=if(style==GlassStyle.CLASSIC && regions!=null) maxOf(blurRadius.dp,wallpaperBlur) else wallpaperBlur
    val reuseBlurredWallpaper=wallpaperBlur>0.dp && wallpaperBlur==sampleBlur
    val displayBlur=if(reuseBlurredWallpaper) 0.dp else wallpaperBlur
    Box(Modifier.fillMaxSize().clipToBounds().then(place).blur(displayBlur).drawWithCache {
        if((layers.isNotEmpty() || reuseBlurredWallpaper) && size.width>=1f && size.height>=1f) {
            val viewport=IntSize(size.width.roundToInt(),size.height.roundToInt())
            val effect=sampleBlur.toPx().takeIf { it>0f }?.let { BlurEffect(it,it,TileMode.Clamp) }
            outgoing?.let { recordWallpaper(previousLayer,it,viewport,effect) }
            original?.let { recordWallpaper(currentLayer,it,viewport,effect) }
        }
        onDrawBehind {
            drawRect(base)
            if(reuseBlurredWallpaper) {
                if(outgoing!=null) {
                    previousLayer.alpha=outgoingOpacity()
                    drawLayer(previousLayer)
                }
                if(original!=null) {
                    currentLayer.alpha=blend.value
                    drawLayer(currentLayer)
                }
            } else {
                outgoing?.let { drawWallpaper(it,outgoingOpacity()) }
                original?.let { drawWallpaper(it,blend.value) }
            }
            drawRect(dim())
        }
    })
}
@Composable internal fun DeleteContactDialog(name:String,historyBackdrop:ScrolledBackdrop?,onDismiss:()->Unit,onDelete:(Boolean)->Unit) {
    val deadline=rememberSaveable { android.os.SystemClock.elapsedRealtime()+DESTRUCTIVE_CONFIRMATION_SECONDS*1000L }
    var seconds by remember { mutableIntStateOf(DESTRUCTIVE_CONFIRMATION_SECONDS) }
    var history by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(deadline) {
        while(true) {
            seconds=((deadline-android.os.SystemClock.elapsedRealtime()+999)/1000).toInt().coerceAtLeast(0)
            if(seconds==0) break
            delay(200)
        }
    }
    val shape=RoundedCornerShape(28.dp)
    val colors=MaterialTheme.colorScheme
    val glass=LocalBlurRadius.current>0f && (LocalCardBackdrop.current!=null || historyBackdrop!=null)
    val surface=if(glass) paletteGlassColor(colors.surfaceContainerHigh).copy(alpha=.86f) else colors.surfaceContainerHigh
    val deleteBackground by animateColorAsState(if(seconds==0) colors.error else colors.errorContainer,
        tween(220),label="Delete contact button background")
    val deleteContent by animateColorAsState(if(seconds==0) colors.onError else colors.onErrorContainer,
        tween(220),label="Delete contact button text")
    MediaDialogWithAction(close=onDismiss,blurBehind=false) { active,dismiss ->
        val backdrop=if(glass) Modifier.popupBackdrop(shape,historyBackdrop,minimumBlur=10.dp) else Modifier
        Surface(Modifier.safeDrawingPadding().padding(horizontal=24.dp,vertical=12.dp)
            .widthIn(max=400.dp).fillMaxWidth().then(backdrop),shape=shape,color=surface) {
            Column(Modifier.padding(22.dp),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                val scroll=rememberScrollState()
                Column(Modifier.weight(1f,fill=false).fillMaxWidth().verticalEdgeFade(scroll).verticalScroll(scroll),
                    verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(stringResource(LocalizedStrings.ui_delete_the_contact),style=MaterialTheme.typography.headlineSmall)
                Text(stringResource(LocalizedStrings.ui_1_s_will_disappear_from_the_contacts,name))
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(history,{ history=it },enabled=active)
                    Text(stringResource(LocalizedStrings.ui_also_delete_the_history_on_this_device))
                }
                AnimatedVisibility(!history,enter=fadeIn()+expandVertically(),exit=fadeOut()+shrinkVertically()) {
                    Text(stringResource(LocalizedStrings.ui_the_story_will_persist_and_reappear_after),
                        style=MaterialTheme.typography.bodySmall)
                }
                }
                Button(onClick={ dismiss { onDelete(history) } },enabled=active && seconds==0,
                    modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),shape=RoundedCornerShape(16.dp),
                    colors=ButtonDefaults.buttonColors(containerColor=deleteBackground,contentColor=deleteContent,
                        disabledContainerColor=deleteBackground,disabledContentColor=deleteContent)) {
                    AnimatedContent(seconds,transitionSpec={ fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                        contentAlignment=Alignment.Center,label="Delete contact countdown") { remaining ->
                        Text(if(remaining==0) stringResource(LocalizedStrings.ui_delete_2)
                            else stringResource(LocalizedStrings.delete_confirmation_countdown,remaining))
                    }
                }
                FilledTonalButton(onClick={ dismiss(null) },enabled=active,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),
                    shape=RoundedCornerShape(16.dp),colors=popupButtonColors(surface)) { Text(stringResource(LocalizedStrings.ui_cancellation)) }
            }
        }
    }
}

private val LocalActionWidth=compositionLocalOf { 48.dp }
private val LocalSelectionActionsEnabled=compositionLocalOf { true }
private val LocalSelectionActionLabels=compositionLocalOf { true }

@Composable internal fun SelectionHeaderExtension(count:Int,total:Int,close:()->Unit,delete:()->Unit,showLabels:Boolean=true,actions:@Composable RowScope.()->Unit) {
    var previousCount by remember { mutableIntStateOf(count) }
    val previousActions=remember { arrayOf(actions) }
    SideEffect {
        if(count>0) {
            previousCount=count
            previousActions[0]=actions
        }
    }
    val visibleCount=if(count>0) count else previousCount
    AnimatedVisibility(count>0,
        enter=slideInVertically(tween(260,easing=FastOutSlowInEasing)) { -it/3 }+
            scaleIn(tween(260),initialScale=.965f,transformOrigin=TransformOrigin(.5f,0f))+fadeIn(tween(190))+
            expandVertically(tween(260),expandFrom=Alignment.Top,clip=false),
        exit=slideOutVertically(tween(210,easing=FastOutSlowInEasing)) { -it/4 }+
            scaleOut(tween(210),targetScale=.975f,transformOrigin=TransformOrigin(.5f,0f))+fadeOut(tween(175))+
            shrinkVertically(tween(210),shrinkTowards=Alignment.Top,clip=false)) {
        Column {
        val panelShape=RoundedCornerShape(22.dp)
        val panelColor=MaterialTheme.colorScheme.surface
        val panelShadow=if(panelColor.luminance()>.5f) 5.dp else 3.dp
        val actionScroll=rememberScrollState()
        val obstacles=LocalPlayerObstacles.current
        DisposableEffect(obstacles) { onDispose { obstacles?.selectionBounds=null } }
        Spacer(Modifier.height(6.dp))
        Surface(modifier=Modifier.padding(horizontal=4.dp).onGloballyPositioned {
            obstacles?.selectionBounds=it.boundsInWindow()
        }.shadow(panelShadow,panelShape,clip=false).cardBackdrop(panelShape),shape=panelShape,
            color=frostedTint(panelColor).copy(alpha=(frostedTint(panelColor).alpha+.24f).coerceAtMost(1f))) {
            Box(Modifier.padding(horizontal=4.dp)) {
                val endGap by animateDpAsState(
                    targetValue=if(visibleCount>1) 0.dp else 4.dp,
                    animationSpec=tween(240),label="Selection action spacing")
                val slotWidth=if(showLabels) 60.dp else 48.dp
                CompositionLocalProvider(LocalActionWidth provides slotWidth,LocalSelectionActionsEnabled provides (count>0),
                    LocalSelectionActionLabels provides showLabels) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Row(Modifier.weight(1f,fill=false).horizontalEdgeFade(actionScroll).horizontalScroll(actionScroll),
                            horizontalArrangement=Arrangement.End,verticalAlignment=Alignment.CenterVertically) {
                            val displayedActions=if(count>0) actions else previousActions[0]
                            displayedActions()
                            MessageAction(stringResource(LocalizedStrings.extra_delete),Icons.Outlined.DeleteOutline,delete,danger=true)
                        }
                        Box(Modifier.padding(start=endGap,end=4.dp).heightIn(min=48.dp).clip(RoundedCornerShape(18.dp))
                            .clickable(enabled=count>0,role=Role.Button,onClick=close)
                            .semantics { contentDescription="Отменить выделение"; stateDescription="Выбрано: $visibleCount" },
                            contentAlignment=Alignment.Center) {
                            val colors=MaterialTheme.colorScheme
                            val counterFill=popupControlFill(panelColor,colors.onSurface)
                                .copy(alpha=if(useLightControlTransparency()) .90f else 1f)
                            Row(Modifier.background(counterFill,RoundedCornerShape(50))
                                .padding(horizontal=10.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                val labelStyle=MaterialTheme.typography.labelLarge.copy(fontFeatureSettings="tnum")
                                val measurer=androidx.compose.ui.text.rememberTextMeasurer()
                                val digits=total.toString().length
                                val density=androidx.compose.ui.platform.LocalDensity.current
                                val counterWidth=remember(measurer,digits,labelStyle,density) {
                                    with(density) { measurer.measure("0".repeat(digits),labelStyle).size.width.toDp().coerceAtLeast(16.dp) }
                                }
                                Text(visibleCount.toString(),Modifier.width(counterWidth),style=labelStyle,maxLines=1,
                                    textAlign=androidx.compose.ui.text.style.TextAlign.Center,color=colors.onSurface)
                                Icon(Icons.Outlined.Close,null,Modifier.size(18.dp),tint=colors.onSurface)
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        }
    }
}
@Composable internal fun RowScope.SelectionActionSlot(visible:Boolean, content:@Composable ()->Unit) {
    AnimatedVisibility(visible,
        enter=expandHorizontally(animationSpec=tween(240),expandFrom=Alignment.CenterHorizontally)+fadeIn(tween(200)),
        exit=shrinkHorizontally(animationSpec=tween(240),shrinkTowards=Alignment.CenterHorizontally)+fadeOut(tween(180))) { content() }
}

internal fun selectedMessageText(messages:Sequence<String>):String = messages.filter { it.isNotBlank() }.map { text ->
    if(app.submarine.core.contactCard(text)!=null || app.submarine.core.groupInvitationPreview(text)!=null)
        text.substringBeforeLast('\n') else app.submarine.core.radiogramPreview(text)
}.joinToString("\n\n")

@Composable internal fun RowScope.SelectionCopyAction(text:String,onCopied:()->Unit) {
    val context=LocalContext.current
    val label=stringResource(LocalizedStrings.ui_copy)
    SelectionActionSlot(text.isNotEmpty()) {
        MessageAction(label,Icons.Outlined.ContentCopy,{
            context.getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText(label,text))
            onCopied()
        })
    }
}

@Composable fun MessageAction(label: String,icon: androidx.compose.ui.graphics.vector.ImageVector,action: ()->Unit,danger: Boolean = false,enabled:Boolean=true) {
    val color = if(!enabled) MaterialTheme.colorScheme.onSurface.copy(alpha=.38f) else if(danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val slot=LocalActionWidth.current
    val showLabel=LocalSelectionActionLabels.current
    Column(Modifier.widthIn(min=slot).heightIn(min=48.dp).clip(RoundedCornerShape(12.dp)).clickable(enabled=enabled && LocalSelectionActionsEnabled.current,role=Role.Button,onClick=action)
        .then(if(showLabel) Modifier else Modifier.semantics { contentDescription=label })
        .padding(horizontal=3.dp,vertical=3.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(3.dp,Alignment.CenterVertically)) {
        Box(Modifier.size(24.dp),contentAlignment=Alignment.Center) {
            Icon(icon,null,Modifier.size((slot*.28f).coerceIn(20.dp,24.dp)),tint = color)
        }
        if(showLabel) {
            val labelStyle=MaterialTheme.typography.labelSmall
            Text(label,style=labelStyle.copy(fontSize=labelStyle.fontSize*.9f,letterSpacing=labelStyle.letterSpacing*.8f),color=color,maxLines=1,softWrap=false)
        }
    }
}
@Composable internal fun rememberLauncherIcon(size:Dp):ImageBitmap {
    val context=LocalContext.current
    val iconSize=with(androidx.compose.ui.platform.LocalDensity.current) { size.roundToPx() }
    val pixelIcon by produceState(LauncherIcons.usesPixel(context),context) {
        LauncherIcons.changes.collect { value=LauncherIcons.usesPixel(context) }
    }
    return remember(context,pixelIcon,iconSize) {
        val resource=if(pixelIcon) app.submarine.R.mipmap.ic_launcher_pixel else app.submarine.R.mipmap.ic_launcher
        checkNotNull(context.getDrawable(resource)).toBitmap(iconSize,iconSize).asImageBitmap()
    }
}

@Composable fun AboutScreen(repo:Repository,checkUpdate: ()->Unit,details: ()->Unit,security: ()->Unit) {
    val context=LocalContext.current
    val icon=rememberLauncherIcon(96.dp)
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
                Image(icon,contentDescription=null,modifier=Modifier.size(96.dp))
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
        SettingsActionButton(stringResource(LocalizedStrings.ui_check_for_updates), onClick=checkUpdate)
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
        val telegramError=stringResource(LocalizedStrings.ui_open_project_telegram_error)
        for((label,link) in listOf(
            LocalizedStrings.ui_telegram_channel_of_the_project to "https://t.me/submarinedev",
            LocalizedStrings.ui_project_telegram_group to "https://t.me/+ymdPGzUgqTo5ODYy"
        )) {
            SettingsActionButton(stringResource(label),Modifier.fillMaxWidth()) {
                runCatching { uri.openUri(link) }.onFailure { feedback(telegramError,false) }
            }
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_development_ai_models))
        Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                for(model in listOf("GPT-6.3 Astra","GPT-6.2 Astra","GPT-6.2 Sol","DeepSeek V4.1 Flash")) {
                    Text(model,style=MaterialTheme.typography.bodyMedium)
                }
            }
        }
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
        stringResource(LocalizedStrings.extra_messages_and_queue) to stringResource(LocalizedStrings.extra_messages_are_encrypted_for_the_recipient),
        stringResource(LocalizedStrings.extra_voice_calls) to stringResource(LocalizedStrings.extra_the_call_is_triggered_by_the),
        stringResource(LocalizedStrings.extra_group_conversation) to stringResource(LocalizedStrings.extra_in_a_conversation_click_plus_and),
        stringResource(LocalizedStrings.extra_video_calls_together) to stringResource(LocalizedStrings.extra_open_a_personal_dialogue_and_press),
        stringResource(LocalizedStrings.extra_calls_and_whitelists) to stringResource(LocalizedStrings.extra_vk_turn_may_let_calls_work),
        stringResource(LocalizedStrings.extra_photos_gifs_and_documents) to stringResource(LocalizedStrings.extra_the_clip_button_opens_the_latest,MAX_ATTACHMENT_MIB),
        stringResource(LocalizedStrings.extra_review_and_preservation) to stringResource(LocalizedStrings.extra_photos_open_to_the_full_screen),
        stringResource(LocalizedStrings.extra_replies_and_forwarding) to stringResource(LocalizedStrings.extra_hold_the_message_to_highlight_it),
        stringResource(LocalizedStrings.extra_editing_and_deletion) to stringResource(LocalizedStrings.extra_your_own_message_can_be_edited),
        stringResource(LocalizedStrings.extra_delivery_and_reading) to stringResource(LocalizedStrings.extra_statuses_distinguish_between_queue_delivery_and),
        stringResource(LocalizedStrings.extra_notifications) to stringResource(LocalizedStrings.extra_message_content_can_be_concealed_with),
        stringResource(LocalizedStrings.extra_contacts_and_profile) to stringResource(LocalizedStrings.extra_contacts_are_added_with_an_invitation),
        stringResource(LocalizedStrings.extra_history_and_preserved) to stringResource(LocalizedStrings.extra_the_saved_one_stores_personal_notes),
        stringResource(LocalizedStrings.extra_appearance) to stringResource(LocalizedStrings.extra_light_dark_and_system_themes_are),
        stringResource(LocalizedStrings.extra_connection_and_background) to stringResource(LocalizedStrings.extra_in_the_connection_section_you_can),
        stringResource(LocalizedStrings.extra_data_storage) to stringResource(LocalizedStrings.extra_history_and_attachments_are_encrypted_on)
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

@Composable fun CallNetworkNotice() {
    Surface(shape = RoundedCornerShape(20.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(LocalizedStrings.ui_calling_connection),style = MaterialTheme.typography.titleSmall,color = MaterialTheme.colorScheme.primary)
            Text(stringResource(LocalizedStrings.extra_vk_turn_may_let_calls_work),style = MaterialTheme.typography.bodySmall)
        }
    }
}
@Composable fun SecurityScreen(openAttachmentStorage: () -> Unit) {
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val scroll = rememberScrollState()
    val sections = listOf(
        stringResource(LocalizedStrings.extra_messages_and_files) to stringResource(LocalizedStrings.extra_the_phone_encrypts_messages_and_normal),
        stringResource(LocalizedStrings.extra_contact_check) to stringResource(LocalizedStrings.extra_open_contact_information_and_check_the),
        stringResource(LocalizedStrings.extra_what_yandex_sees) to stringResource(LocalizedStrings.extra_yandex_can_see_the_account_the),
        stringResource(LocalizedStrings.extra_voice_and_video) to stringResource(LocalizedStrings.extra_the_call_is_encrypted_between_the),
        stringResource(LocalizedStrings.extra_phone_protection) to stringResource(LocalizedStrings.extra_submarine_stores_its_history_and_keys),
        stringResource(LocalizedStrings.extra_profile_transfer) to stringResource(LocalizedStrings.extra_the_transfer_file_contains_contacts_and),
        stringResource(LocalizedStrings.extra_old_correspondence) to stringResource(LocalizedStrings.extra_if_someone_receives_your_private_key),
        stringResource(LocalizedStrings.extra_off_app_copies) to stringResource(LocalizedStrings.extra_text_can_be_seen_in_notifications),
        stringResource(LocalizedStrings.extra_deletion_of_communications) to stringResource(LocalizedStrings.extra_delete_from_everyone_sends_a_command),
        stringResource(LocalizedStrings.extra_security_checks) to stringResource(LocalizedStrings.extra_this_version_of_submarine_does_not)
    )
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(LocalizedStrings.ui_security),style = MaterialTheme.typography.headlineLarge)
        SettingsActionButton(stringResource(LocalizedStrings.attachment_storage_settings), onClick = openAttachmentStorage)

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



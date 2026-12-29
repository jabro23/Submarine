package app.submarine

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun MessageComposer(chat:String,draft:String,onDraft:(String)->Unit,editing:Boolean,quote:String,files:List<Attachment>,busy:Boolean,cancel:()->Unit,attach:()->Unit,send:(Boolean)->Unit,limit:Int=16_000,repo:Repository?=null,onGif:((Attachment)->Unit)?=null,discardAttachment:(Attachment)->Unit={cancel()},attachmentPickerOpen:Boolean=false,clearAttachments:()->Unit={files.forEach(discardAttachment)},attachmentInHeader:Boolean=false,onRecordingChanged:(Boolean)->Unit={},showDraftOverlay:Boolean=true,preparing:Boolean=false,sendCircle:(suspend (Attachment)->Unit)?=null,panelOpacity:Float=0f,cancelReply:()->Unit=cancel,showReplyOverlay:Boolean=true,attachmentInside:Boolean=false,scrolledBackdrop:ScrolledBackdrop?=null,onVideoRecordingChanged:(Boolean)->Unit={},groupMacros:Boolean=false,replyId:String?=null,navigationInset:Dp=0.dp,conversationWallpaper:Boolean=false) {
    var editorValue by remember(chat) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(draft)) }
    // Keep fast sends visually stable while synchronously blocking another action.
    var showBusy by remember(chat,busy) { mutableStateOf(false) }
    LaunchedEffect(chat,busy) {
        if(busy) {
            delay(200)
            showBusy=true
        }
    }
    val editorFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(draft,editing) {
        if(editorValue.text != draft) editorValue = androidx.compose.ui.text.input.TextFieldValue(draft,androidx.compose.ui.text.TextRange(draft.length))
    }
    LaunchedEffect(editing) {
        if(editing) { editorValue = editorValue.copy(selection = androidx.compose.ui.text.TextRange(draft.length)); editorFocus.requestFocus() }
    }
    var emojiOpen by remember(chat) { mutableStateOf(false) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val imeHeight = composerImeHeight()
    val imeVisible = WindowInsets.isImeVisible
    val insetDensity = androidx.compose.ui.platform.LocalDensity.current
    val dockedHeight = with(insetDensity) {
        (WindowInsets.imeAnimationTarget.getBottom(this)-WindowInsets.navigationBars.getBottom(this))
            .coerceAtLeast(0).toDp()
    }
    var lastKeyboardHeight by remember { mutableStateOf(310.dp) }
    var keyboardHandoff by remember(chat) { mutableStateOf(false) }
    var emojiFromKeyboard by remember(chat) { mutableStateOf(false) }
    var handoffHeight by remember(chat) { mutableStateOf(310.dp) }
    LaunchedEffect(imeHeight,emojiOpen) {
        if(!emojiOpen && imeHeight>150.dp) {
            delay(220)
            lastKeyboardHeight=imeHeight
        }
    }
    // Floating keyboards can be visible without reserving any space at the bottom.
    val floatingImeVisible=imeVisible && dockedHeight==0.dp
    LaunchedEffect(keyboardHandoff,floatingImeVisible) {
        if(keyboardHandoff) {
            if(!floatingImeVisible) delay(300)
            keyboardHandoff=false
        }
    }
    val panelHeight by androidx.compose.animation.core.animateDpAsState(if(emojiOpen) lastKeyboardHeight else 0.dp,tween(240),label = "composerPanelHeight")
    val focusManager=androidx.compose.ui.platform.LocalFocusManager.current
    val pickerSpace=remember(chat) { Animatable(0f) }
    var heldHeight by remember(chat) {mutableStateOf(0.dp)}
    LaunchedEffect(attachmentPickerOpen) {
        if(attachmentPickerOpen) {
            if(attachmentInHeader) {
                heldHeight=maxOf(imeHeight,panelHeight,if(keyboardHandoff) handoffHeight else 0.dp)
                emojiOpen=false; keyboardHandoff=false
                focusManager.clearFocus(); keyboard?.hide()
            }
            pickerSpace.snapTo(heldHeight.value)
        }
        else if(heldHeight>0.dp) {
            pickerSpace.snapTo(heldHeight.value)
            heldHeight=0.dp
            pickerSpace.animateTo(0f,tween(220))
        }
    }
    val occupiedInputHeight = maxOf(heldHeight,pickerSpace.value.dp,when {
        keyboardHandoff -> maxOf(imeHeight,handoffHeight)
        emojiOpen && emojiFromKeyboard -> lastKeyboardHeight
        else -> maxOf(imeHeight,panelHeight)
    })
    val emojiHeight=minOf(occupiedInputHeight,if(emojiOpen && emojiFromKeyboard) lastKeyboardHeight else panelHeight)
    val keyboardSpace=occupiedInputHeight-emojiHeight
    val recordingSettings=repo?.state?.collectAsState()?.value
    val windowInfo=androidx.compose.ui.platform.LocalWindowInfo.current
    LaunchedEffect(chat,replyId) {
        if(replyId==null || editing || recordingSettings?.openKeyboardOnReply==false) return@LaunchedEffect
        if(emojiOpen) {
            handoffHeight=occupiedInputHeight
            keyboardHandoff=emojiFromKeyboard
            emojiOpen=false
        }
        snapshotFlow { windowInfo.isWindowFocused }.first { it }
        withFrameNanos { }
        if(editorFocus.requestFocus()) keyboard?.show()
    }
    val trainReminders by TrainReminders.active.collectAsState()
    val trainCountdownActive=trainReminders.any { it.profile==repo?.identity?.id }
    var trainLaunch by remember(chat) { mutableStateOf<TrainCommand?>(null) }
    var sendRadio by remember(chat) { mutableStateOf(false) }
    val radioEnabled=radioSendingEnabled()
    val radioAvailable=radioEnabled && repo!=null && !editing && files.isEmpty() && !preparing
    val radioMacroAvailable=radioMacroEnabled() && radioAvailable
    LaunchedEffect(radioAvailable) { if(!radioAvailable) sendRadio=false }
    var weatherOpen by remember(chat) { mutableStateOf(false) }
    fun openTrains(command:TrainCommand) {
        focusManager.clearFocus()
        keyboard?.hide()
        emojiOpen=false
        keyboardHandoff=false
        trainLaunch=command
    }
    fun sendOrOpenMacro() {
        if(busy || preparing) return
        if(sendRadio && radioAvailable) { send(true); sendRadio=false; return }
        val settings=recordingSettings
        val train=settings?.trainMacro?.takeIf { option ->
            settings.chatMacros.none { it.enabled && it.definition.command==option.command }
        }
        val command=train?.match(draft).takeIf { !editing && files.isEmpty() }
        if(command==null) send(false) else {
            onDraft("")
            openTrains(command)
        }
    }
    trainLaunch?.let { command -> if(repo!=null && recordingSettings!=null) {
        TrainMacroDialog(repo,recordingSettings.trainMacro,command,close={trainLaunch=null},screenBackdrop=scrolledBackdrop,sendToChat={ text ->
            if(groupMacros) repo.sendGroup(chat,text,emptyList()) else repo.send(chat,text)
        })
    } }
    if(weatherOpen && repo!=null) WeatherMacroDialog(repo.identity.id,close={weatherOpen=false},screenBackdrop=scrolledBackdrop)
    val floating=recordingSettings?.conversationChrome==ConversationChrome.FLOATING
    val editorPresses=remember(chat) { MutableSharedFlow<Unit>(extraBufferCapacity=1) }
    val navigationInPanel=if(!floating && keyboardSpace==0.dp) navigationInset else 0.dp
    BackHandler(emojiOpen || keyboardHandoff) { emojiOpen = false; keyboardHandoff = false; keyboard?.hide() }
        var recording by remember(chat) {mutableStateOf(false)}
        val recordingFraction by androidx.compose.animation.core.animateFloatAsState(if(recording) 1f else 0f,tween(180),label="recordingControls")
        val voice=files.firstOrNull { it.mime=="audio/x-submarine-voice" }
        if(showReplyOverlay) CompositionLocalProvider(LocalScrolledBackdrop provides scrolledBackdrop) {
            ReplyDraftOverlay(quote,visible=quote.isNotEmpty() && !editing,cancel=cancelReply)
        }
        val panelHorizontalPadding=8.dp
        val panelRadius=panelHorizontalPadding+ComposerActionTargetSize/2
        val panel=if(floating) Modifier.padding(start=8.dp,end=8.dp,bottom=navigationInPanel+6.dp)
            .floatingConversationPanel(RoundedCornerShape(panelRadius),scrolledBackdrop,panelOpacity,presses=editorPresses)
        else Modifier.glassConversationPanel(GlassPanelEdge.TOP,scrolledBackdrop,boundaryShade=true)
            .background(conversationPanelColor(panelOpacity)).padding(bottom=navigationInPanel)
        var modeChange by remember(chat) { mutableStateOf<RecordingModeChange?>(null) }
        Box(Modifier.fillMaxWidth().zIndex(if(scrolledBackdrop==null) 0f else 1f)) {
        Column(Modifier.fillMaxWidth()) {
        RecordingModeNotice(modeChange,sendRadio && radioAvailable,scrolledBackdrop,
            Modifier.align(Alignment.End).padding(end=14.dp),cancelRadio={sendRadio=false})
        Column(Modifier.fillMaxWidth().then(panel)) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal=panelHorizontalPadding,vertical=ComposerActionBottomInset)) {
            val density=androidx.compose.ui.platform.LocalDensity.current
            val bodyStyle=MaterialTheme.typography.bodyLarge
            val textStyle=bodyStyle.copy(lineHeight=bodyStyle.fontSize*1.2f)
            val separateAttachment=!attachmentInHeader && !attachmentInside
            fun pickAttachment() {
                if(busy) return
                heldHeight=occupiedInputHeight
                emojiOpen=false; keyboardHandoff=false
                focusManager.clearFocus(); keyboard?.hide()
                attach()
            }
            val macrosEnabled=recordingSettings?.showComposerMacros==true
            val serviceMacros=recordingSettings?.takeIf { macrosEnabled && it.showComposerServiceCommands }
            val selfChat=chat==repo?.identity?.id
            val commands=remember(serviceMacros?.chatMacros,groupMacros,selfChat) {
                if(selfChat) emptyList() else serviceMacros?.chatMacros.orEmpty().asSequence()
                    .filter { it.enabled && it.showCommandInComposer }
                    .map { it.definition }
                    .filter { it.command.isNotEmpty() && if(groupMacros) it.groups else it.direct }
                    .sortedBy { it.command }
                    .toList()
            }
            val enableTrains=recordingSettings?.trainMacro?.enabled==true || trainCountdownActive
            val enableWeather=recordingSettings?.weatherMacroEnabled==true
            val pixelPet=LocalPixelPetMacro.current.takeIf { macrosEnabled }
            val showMacros=macrosEnabled && (radioMacroAvailable || enableTrains || enableWeather || pixelPet!=null ||
                commands.isNotEmpty() || !serviceMacros?.localMacroValues().isNullOrEmpty())
            val toolsCount=1+(if(separateAttachment) 1 else 0)+(if(showMacros) 1 else 0)
            // Decide against the compact layout, then measure the editor only at its final width.
            val measurer=androidx.compose.ui.text.rememberTextMeasurer()
            val compactWidth=with(density) {
                val actions=48.dp.roundToPx()*toolsCount
                val sendWidth=6.dp.roundToPx()+ComposerActionTargetSize.roundToPx()
                (constraints.maxWidth-actions-sendWidth-2*16.dp.roundToPx()).coerceAtLeast(1)
            }
            val text=editorValue.text
            val stacked=remember(text,compactWidth,textStyle,measurer,toolsCount) {
                toolsCount>1 && text.isNotEmpty() && measurer.measure(
                    text,style=textStyle,maxLines=toolsCount,
                    constraints=androidx.compose.ui.unit.Constraints(maxWidth=compactWidth)
                ).lineCount>=toolsCount
            }
            val toolsWidth=48.dp*(if(stacked) 1 else toolsCount)
            // Only the icons travel. The editor uses the destination width on the first frame.
            val stackProgress=androidx.compose.animation.core.animateFloatAsState(
                if(stacked) 1f else 0f,tween(180),label="Composer tools"
            )
            fun toolOffset(index:Int)=composerToolOffset(index,toolsCount,stackProgress)
            val extraWidth=minOf(60.dp,toolsWidth)*recordingFraction
            if(repo!=null && showDraftOverlay) DraftAttachmentsOverlay(repo,files,preparing=preparing,clearAll={ if(!busy) clearAttachments() },busy=busy) {if(!busy) discardAttachment(it)}
            var inputPixels by remember {mutableIntStateOf(0)}
            val minInputHeight=if(stacked) 48.dp*toolsCount else 56.dp
            val inputHeight=maxOf(56.dp,with(density) {inputPixels.toDp()})
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.Bottom) {
                Box(Modifier.width(toolsWidth-extraWidth).height(inputHeight)
                    .graphicsLayer { alpha=1f-recordingFraction; clip=recordingFraction>0f }
                    .zIndex(1f)) {
                    if(separateAttachment) IconButton(modifier=Modifier.align(Alignment.BottomStart).then(toolOffset(0)).size(48.dp),
                        onClick=::pickAttachment,enabled=!showBusy && !recording) {
                        Icon(Icons.Outlined.AttachFile,stringResource(LocalizedStrings.ui_attach_a_photo_gif_or_file))
                    }
                    IconButton(modifier=Modifier.align(Alignment.BottomStart).then(toolOffset(if(separateAttachment) 1 else 0)).size(48.dp),
                        enabled=!showBusy && !recording,onClick=toggleEmoji@{
                if(busy) return@toggleEmoji
                if(emojiOpen) {
                    handoffHeight = occupiedInputHeight
                    keyboardHandoff = emojiFromKeyboard; emojiOpen = false; editorFocus.requestFocus(); keyboard?.show()
                } else {
                    emojiFromKeyboard = imeVisible && dockedHeight > 0.dp
                    if(emojiFromKeyboard) lastKeyboardHeight = dockedHeight
                    keyboardHandoff = false; emojiOpen = true; keyboard?.hide()
                }
            }) { Icon(if(emojiOpen) Icons.Outlined.Keyboard else Icons.Outlined.SentimentSatisfied,if(emojiOpen) stringResource(LocalizedStrings.ui_open_the_keyboard) else stringResource(LocalizedStrings.ui_choose_an_emoji)) }
                if(showMacros) MacroVariablePicker(serviceMacros,enabled=!showBusy && !recording,blockOpen=busy,compact=true,
                    modifier=Modifier.align(Alignment.BottomStart).then(toolOffset(toolsCount-1)).size(48.dp),
                    commands=commands,scrolledBackdrop=scrolledBackdrop,activeIndicator=trainCountdownActive,
                    radioAction=if(radioMacroAvailable) ({modeChange=null; sendRadio=!sendRadio}) else null,radioSelected=sendRadio,
                    preserveKeyboard=imeVisible,
                    pixelPet=pixelPet,
                    openTrains=if(macrosEnabled && enableTrains) ({openTrains(TrainCommand.OPEN)}) else null,
                    openWeather=if(macrosEnabled && enableWeather) ({
                        focusManager.clearFocus()
                        keyboard?.hide()
                        emojiOpen=false
                        keyboardHandoff=false
                        weatherOpen=true
                    }) else null) { token ->
                    val start=editorValue.selection.min
                    val end=editorValue.selection.max
                    val updated=editorValue.text.replaceRange(start,end,token)
                    if(!busy && updated.length<=limit) {
                        editorValue=androidx.compose.ui.text.input.TextFieldValue(updated,androidx.compose.ui.text.TextRange(start+token.length))
                        onDraft(updated)
                    }
                }
                }
                Box(Modifier.weight(1f)) {
                    val transparent=androidx.compose.ui.graphics.Color.Transparent
                    OutlinedTextField(editorValue,{ if(!busy && it.text.length<=limit) {editorValue=it;onDraft(it.text)} },
                        placeholder={Text(stringResource(LocalizedStrings.ui_message),style=textStyle,maxLines=1,overflow=TextOverflow.Ellipsis)},
                        modifier=Modifier.fillMaxWidth().onSizeChanged {inputPixels=it.height}
                            .animateContentSize(tween(180),alignment=Alignment.TopStart).heightIn(min=minInputHeight).focusRequester(editorFocus)
                            .pointerInput(editorPresses,floating) {
                                if(floating) awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                                    editorPresses.tryEmit(Unit)
                                }
                            },
                        textStyle=textStyle,shape=RoundedCornerShape(30.dp),maxLines=5,
                        colors=if(floating) OutlinedTextFieldDefaults.colors(
                            focusedBorderColor=transparent,unfocusedBorderColor=transparent,
                            focusedContainerColor=transparent,unfocusedContainerColor=transparent
                        ) else OutlinedTextFieldDefaults.colors(),
                        keyboardOptions=KeyboardOptions(capitalization=KeyboardCapitalization.Sentences))
                    androidx.compose.animation.AnimatedVisibility(attachmentInside && !attachmentInHeader && editorValue.text.isEmpty() && !recording,
                        modifier=Modifier.matchParentSize(),enter=fadeIn(tween(160)),exit=fadeOut(tween(120))) {
                        Box(Modifier.fillMaxSize().padding(end=3.dp,bottom=4.dp),contentAlignment=Alignment.BottomEnd) {
                        IconButton(onClick=::pickAttachment,enabled=!showBusy && editorValue.text.isEmpty()) {
                            Icon(Icons.Outlined.AttachFile,stringResource(LocalizedStrings.ui_attach_the_file_in_the_input_field))
                        }
                        }
                    }
                }
                val allowVoice=recordingSettings?.voiceMessages==true
                val allowCircle=recordingSettings?.videoCircles==true && LocalContext.current.packageManager
                    .hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)
                val canSend=(draft.isNotBlank() || files.isNotEmpty()) &&
                    (!sendRadio || draft.length<=limit-RADIOGRAM_PREFIX.length)
                val canRecord=!preparing && !editing && voice==null && files.none { it.isVideoCircle } && files.size<10
                ConversationPanelIndication(floating) {
                if(editing) {
                    val colors=MaterialTheme.colorScheme
                    Box(Modifier.padding(start=6.dp).width(ComposerActionTargetSize+extraWidth).height(inputHeight)
                        .padding(end=2.dp,bottom=ComposerActionBottomInset+2.dp),
                        contentAlignment=Alignment.BottomEnd) {
                        FilledIconButton(
                            onClick=::sendOrOpenMacro,enabled=!showBusy && canSend && !preparing,
                            modifier=Modifier.size(44.dp),
                            colors=IconButtonDefaults.filledIconButtonColors(
                                containerColor=colors.primary,contentColor=colors.onPrimary,
                                disabledContainerColor=popupControlFill(colors.surfaceContainerHigh,colors.onSurface),
                                disabledContentColor=colors.onSurface.copy(alpha=.65f)
                            )
                        ) {
                            if(showBusy) CircularProgressIndicator(Modifier.size(22.dp),color=LocalContentColor.current)
                            else Icon(Icons.Outlined.Check,stringResource(LocalizedStrings.ui_save))
                        }
                    }
                } else if(repo!=null && (allowVoice || allowCircle) && onGif!=null)
                    key(chat) { VoiceRecordButton(repo,allowVoice,allowCircle,canSend || preparing,::sendOrOpenMacro,onGif,extraWidth,inputHeight,
                        sendCircle=sendCircle,onVideoRecording=onVideoRecordingChanged,
                        enabled=!busy && !preparing && (canSend || canRecord),visualEnabled=!showBusy && !preparing && (canSend || canRecord),
                        canRecord=canRecord,floating=floating,
                        allowRadio=radioAvailable,radioSelected=sendRadio && radioAvailable,
                        focusText={editorFocus.requestFocus(); keyboard?.show()},
                        onModeChanged={ mode ->
                            sendRadio=mode==ComposerMode.RADIO
                            modeChange=mode.takeUnless { sendRadio }?.let(::RecordingModeChange)
                        }) {
                        recording=it; onRecordingChanged(it)
                    } }
                else Box(Modifier.padding(start=6.dp).width(ComposerActionTargetSize+extraWidth).height(inputHeight)
                    .padding(bottom=ComposerActionBottomInset),contentAlignment=Alignment.BottomEnd) {
                    val enabled=!showBusy && canSend && !preparing
                    val interaction=remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    IconButton(onClick=::sendOrOpenMacro,enabled=enabled,modifier=Modifier.size(ComposerActionTargetSize),
                        interactionSource=interaction) {
                        ComposerActionFace(
                            if(sendRadio && radioAvailable) ComposerActionGlyph.RADIO else ComposerActionGlyph.SEND,
                            pressed,enabled,loading=showBusy && !preparing,
                            description=if(sendRadio && radioAvailable) "Отправить радиограмму" else stringResource(LocalizedStrings.ui_send)
                        )
                    }
                }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(emojiHeight).clipToBounds()) {
        androidx.compose.animation.AnimatedVisibility(visible = emojiOpen,modifier = Modifier.align(Alignment.BottomCenter),
            enter = androidx.compose.animation.slideInVertically(tween(240)) { it/3 } + fadeIn(tween(180)),
            exit = androidx.compose.animation.slideOutVertically(tween(180)) { it/3 } + fadeOut(tween(140))) {
        EmojiPicker(modifier = Modifier.fillMaxWidth().requiredHeight(lastKeyboardHeight),repo=repo,
            sharedPanel=true,onGif=if(!editing && files.size<10 && onGif!=null) { file ->
                if(!busy) { onGif(file); emojiOpen=false }
            } else null) { emoji ->
            val start = editorValue.selection.min
            val end = editorValue.selection.max
            val updated = editorValue.text.replaceRange(start,end,emoji)
            if(updated.length <= limit && !busy) {
                editorValue = androidx.compose.ui.text.input.TextFieldValue(updated,androidx.compose.ui.text.TextRange(start+emoji.length))
                onDraft(updated); true
            } else false
        }
        }
        }
        }
        }
        }
        Spacer(Modifier.height(keyboardSpace+navigationInset-navigationInPanel))
}

private fun composerToolOffset(index:Int,count:Int,stack:State<Float>):Modifier = Modifier.graphicsLayer {
    val progress=stack.value
    translationX=48.dp.toPx()*index*(1f-progress)
    translationY=48.dp.toPx()*(index-count+1)*progress-4.dp.toPx()*(1f-progress)
}

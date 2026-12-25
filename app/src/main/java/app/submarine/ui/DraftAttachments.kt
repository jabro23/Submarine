package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import app.submarine.core.Attachment
import app.submarine.data.Repository
import app.submarine.openAttachmentExternally
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class ReplyDraftPhoto(val repo:Repository,val author:String,val file:Attachment)

@Composable internal fun ReplyDraftOverlay(text:String,visible:Boolean,inline:Boolean=false,modifier:Modifier=Modifier,
    onOpen:(()->Unit)?=null,photo:ReplyDraftPhoto?=null,cancel:()->Unit) {
    val reveal=remember { androidx.compose.animation.core.MutableTransitionState(false) }
    var lastText by remember { mutableStateOf("") }
    var lastPhoto by remember { mutableStateOf<ReplyDraftPhoto?>(null) }
    var lastHadPhoto by remember { mutableStateOf(false) }
    SideEffect {
        if(visible) {
            lastText=text
            lastHadPhoto=photo!=null
            if(photo!=null) lastPhoto=photo
        }
        reveal.targetState=visible
    }
    if(!visible && !reveal.currentState && reveal.isIdle) return
    val obstacles=LocalPlayerObstacles.current
    val gap=with(androidx.compose.ui.platform.LocalDensity.current) { 7.dp.roundToPx() }
    DisposableEffect(obstacles) { onDispose { obstacles?.reply=null } }
    val position=remember(gap,obstacles) { object:PopupPositionProvider {
        override fun calculatePosition(anchorBounds:IntRect,windowSize:IntSize,layoutDirection:LayoutDirection,popupContentSize:IntSize):IntOffset {
            val x=(anchorBounds.center.x-popupContentSize.width/2).coerceIn(0,(windowSize.width-popupContentSize.width).coerceAtLeast(0))
            val bottom=minOf(anchorBounds.top,obstacles?.draft?.top?.toInt() ?: anchorBounds.top)
            val y=(bottom-gap-popupContentSize.height).coerceAtLeast(0)
            obstacles?.reply=androidx.compose.ui.geometry.Rect(x.toFloat(),y.toFloat(),
                (x+popupContentSize.width).toFloat(),(y+popupContentSize.height).toFloat())
            return IntOffset(x,y)
        }
    } }
    val chip:@Composable (Modifier)->Unit = { width ->
            AnimatedVisibility(visibleState=reveal,
                enter=fadeIn(androidx.compose.animation.core.tween(180))+
                    slideInVertically(androidx.compose.animation.core.tween(200)) { it/3 },
                exit=fadeOut()+scaleOut(targetScale=.93f)+slideOutVertically { it/3 }) {
                val shape=RoundedCornerShape(22.dp)
                Surface(width.fillMaxWidth().draftChipBackdrop(shape),shape=shape,
                    color=frostedTint(MaterialTheme.colorScheme.floatingSurface)) {
                    Row(Modifier.padding(start=13.dp,end=3.dp),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                        Row(Modifier.weight(1f).then(if(onOpen!=null && visible) Modifier.clickable(onClick=onOpen) else Modifier)
                            .heightIn(min=42.dp),verticalAlignment=Alignment.CenterVertically) {
                            Icon(Icons.AutoMirrored.Outlined.Reply,null,Modifier.padding(end=9.dp).size(20.dp),tint=MaterialTheme.colorScheme.primary)
                            AnimatedVisibility(if(visible) photo!=null else lastHadPhoto,
                                enter=expandHorizontally(animationSpec=androidx.compose.animation.core.tween(190),expandFrom=Alignment.Start)+fadeIn(androidx.compose.animation.core.tween(160)),
                                exit=shrinkHorizontally(animationSpec=androidx.compose.animation.core.tween(190))+fadeOut()) {
                                Box(Modifier.padding(end=9.dp)) {
                                    (photo ?: lastPhoto)?.let { ReplyAttachmentThumbnail(it.repo,it.author,it.file,size=32.dp) }
                                }
                            }
                            Text(stringResource(LocalizedStrings.ui_answer)+text.ifEmpty { lastText },maxLines=1,
                                overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelLarge)
                        }
                        IconButton(onClick=cancel,modifier=Modifier.size(42.dp)) {
                            Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_cancel_reply),Modifier.size(18.dp))
                        }
                    }
                }
            }
    }
    if(inline) {
        Box(modifier.widthIn(max=440.dp).onGloballyPositioned { obstacles?.reply=it.boundsInWindow() },
            contentAlignment=Alignment.Center) { chip(Modifier.fillMaxWidth()) }
    } else BoxWithConstraints(Modifier.fillMaxWidth().height(0.dp)) {
        val width=(maxWidth-26.dp).coerceIn(120.dp,440.dp)
        Popup(popupPositionProvider=position,properties=PopupProperties(focusable=false,
            dismissOnClickOutside=false,dismissOnBackPress=false)) {
            chip(Modifier.width(width))
        }
    }
}

@Composable internal fun rememberChatDraft(repo:Repository,chat:String?):MutableState<String> {
    val profile=repo.identity.id
    val key=remember(profile,chat) { chat?.let { "draft-"+app.submarine.net.digest("$profile/$it".toByteArray()) } }
    val state=remember(repo,key) { mutableStateOf(key?.let(repo::cachedDraft).orEmpty()) }
    var changed by remember(repo,key) { mutableStateOf(false) }
    LaunchedEffect(repo,key) {
        if(key!=null) {
            try {
                val restored=repo.draft(key)
                if(!changed) state.value=restored
            } catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(_:Exception) { /* An unreadable draft must not prevent opening the chat. */ }
        }
    }
    return remember(repo,key) {
        object:MutableState<String> by state {
            override var value:String
                get()=state.value
                set(text) { changed=true; state.value=text; if(key!=null) repo.saveDraft(key,text) }
        }
    }
}

@Composable internal fun DraftAttachmentsOverlay(repo:Repository,files:List<Attachment>,clearAll:()->Unit,busy:Boolean,inline:Boolean=false,preparing:Boolean=false,modifier:Modifier=Modifier,discard:(Attachment)->Unit) {
    val visible=remember { androidx.compose.animation.core.MutableTransitionState(false) }
    var last by remember {mutableStateOf(emptyList<Attachment>())}
    var reviewing by remember {mutableStateOf(false)}
    SideEffect {
        if(files.isNotEmpty()) last=files
        visible.targetState=preparing || files.isNotEmpty() || (reviewing && last.isNotEmpty())
    }
    val preview=files.ifEmpty {last}
    var lastPreparing by remember { mutableStateOf(false) }
    SideEffect { if(preparing || files.isNotEmpty()) lastPreparing=preparing }
    val loading=preparing || (files.isEmpty() && lastPreparing)
    if(reviewing) DraftAttachmentsSheet(repo,files,discard,clearAll,busy) {reviewing=false}
    if(!visible.targetState && !visible.currentState && visible.isIdle) return
    val gap=with(androidx.compose.ui.platform.LocalDensity.current) {4.dp.roundToPx()}
    val obstacles=LocalPlayerObstacles.current
    DisposableEffect(obstacles) { onDispose { obstacles?.draft=null } }
    val position=remember(gap,obstacles) { object:PopupPositionProvider {
        override fun calculatePosition(anchorBounds:IntRect,windowSize:IntSize,layoutDirection:LayoutDirection,popupContentSize:IntSize):IntOffset {
            val x=anchorBounds.center.x-popupContentSize.width/2
            val offset=IntOffset(x.coerceIn(0,(windowSize.width-popupContentSize.width).coerceAtLeast(0)),(anchorBounds.top-gap-popupContentSize.height).coerceAtLeast(0))
            obstacles?.draft=androidx.compose.ui.geometry.Rect(offset.x.toFloat(),offset.y.toFloat(),(offset.x+popupContentSize.width).toFloat(),(offset.y+popupContentSize.height).toFloat())
            return offset
        }
    } }
    val chip:@Composable ()->Unit = {
            AnimatedVisibility(visibleState=visible,enter=fadeIn()+scaleIn(initialScale=.96f),exit=fadeOut()+scaleOut(targetScale=.96f)) {
                val voice=preview.singleOrNull()?.takeIf {it.mime=="audio/x-submarine-voice"}
                if(voice!=null && !loading) AudioAttachment(repo,repo.identity.id,voice,onDiscard={discard(voice)},modifier=Modifier.padding(horizontal=16.dp))
                else Surface(modifier=Modifier.heightIn(min=48.dp).draftChipBackdrop(CircleShape)
                    .clickable(enabled=!loading && files.isNotEmpty(),role=Role.Button) { reviewing=true },
                    shape=CircleShape,color=frostedTint(MaterialTheme.colorScheme.floatingSurface),contentColor=MaterialTheme.colorScheme.onSurface) {
                    Row(Modifier.padding(horizontal=14.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        if(loading) CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                        else Icon(Icons.Outlined.AttachFile,null,Modifier.size(18.dp))
                        val style=MaterialTheme.typography.labelLarge
                        val measurer=androidx.compose.ui.text.rememberTextMeasurer()
                        val width=with(androidx.compose.ui.platform.LocalDensity.current) {
                            remember(measurer,style) { maxOf(measurer.measure("Подготовка",style).size.width,
                                measurer.measure("Вложения · 10",style).size.width) }.toDp()
                        }
                        Box(Modifier.width(width),contentAlignment=Alignment.Center) {
                            Text(if(loading) stringResource(LocalizedStrings.ui_preparation) else stringResource(LocalizedStrings.ui_investments_1_s, preview.size),style=style,maxLines=1)
                        }
                        if(loading) Spacer(Modifier.size(18.dp))
                        else Icon(Icons.Outlined.ExpandLess,stringResource(LocalizedStrings.ui_preview_of_investments),Modifier.size(18.dp))
                    }
                }
            }
    }
    if(inline) Box(modifier.onGloballyPositioned { obstacles?.draft=it.boundsInWindow() },contentAlignment=Alignment.Center) { chip() }
    else Box(Modifier.fillMaxWidth().height(0.dp)) {
        Popup(popupPositionProvider=position,properties=PopupProperties(focusable=false,dismissOnClickOutside=false,dismissOnBackPress=false)) { chip() }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun DraftAttachmentsSheet(repo:Repository,files:List<Attachment>,remove:(Attachment)->Unit,clearAll:()->Unit,busy:Boolean,close:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var photo by remember {mutableStateOf<Attachment?>(null)}
    var error by remember {mutableStateOf("")}
    fun open(file:Attachment) {
        if(file.mime.startsWith("image/")) photo=file
        else scope.launch {
            try {openAttachmentExternally(context,repo,repo.identity.id,file)}
            catch(e:CancellationException){throw e}
            catch(_:Exception){error="Не удалось открыть файл"}
        }
    }
    val sheet=rememberModalBottomSheetState(skipPartiallyExpanded=true)
    val frost by androidx.compose.animation.core.animateFloatAsState(
        if(sheet.targetValue==SheetValue.Hidden) 0f else 1f,
        androidx.compose.animation.core.tween(220),label="Attachment sheet backdrop"
    )
    var closingFiles by remember { mutableStateOf<List<Attachment>?>(null) }
    val displayedFiles=closingFiles ?: files
    val list=rememberLazyListState()
    val rows=remember { mutableStateListOf<Attachment>().apply {addAll(files)} }
    LaunchedEffect(displayedFiles) {
        rows.addAll(displayedFiles.filter { addition -> rows.none {it.id==addition.id} })
        snapshotFlow {list.layoutInfo.visibleItemsInfo.map {it.key}.toSet()}.collect { visible ->
            rows.removeAll {row -> row !in displayedFiles && row.id !in visible}
        }
    }
    val shouldClose=closingFiles!=null || (rows.isEmpty() && files.isEmpty())
    LaunchedEffect(shouldClose) {
        if(shouldClose) { sheet.hide(); close() }
    }
    ModalBottomSheet(onDismissRequest=close,sheetState=sheet,containerColor=frostedTint(BottomSheetDefaults.ContainerColor)) {
        DialogWindowFrost((androidx.compose.ui.platform.LocalView.current.parent as? DialogWindowProvider)?.window) { frost }
        Column(Modifier.fillMaxWidth().padding(horizontal=20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text(stringResource(LocalizedStrings.ui_investments_1_s, displayedFiles.size),Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                IconButton(onClick={scope.launch {sheet.hide();close()}}) {Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close_the_preview))}
            }
            FilledTonalButton(enabled=displayedFiles.isNotEmpty() && !busy,onClick={
                if(closingFiles==null) {
                    closingFiles=files.toList()
                    clearAll()
                }
            },modifier=Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.ClearAll,null); Spacer(Modifier.width(8.dp)); Text(stringResource(LocalizedStrings.ui_remove_all_investments))
            }
            if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=460.dp),state=list,contentPadding=PaddingValues(bottom=12.dp)) {
                items(rows,key={it.id}) { file ->
                    val present=file in displayedFiles
                    val item=remember(file.id) {androidx.compose.animation.core.MutableTransitionState(true)}
                    SideEffect {item.targetState=present}
                    LaunchedEffect(present,item.isIdle,item.currentState) {
                        if(!present && item.isIdle && !item.currentState) rows.remove(file)
                    }
                    androidx.compose.animation.AnimatedVisibility(visibleState=item,exit=fadeOut()+shrinkVertically(shrinkTowards=Alignment.Top,animationSpec=androidx.compose.animation.core.tween(200))) {
                    Surface(modifier=Modifier.padding(bottom=8.dp),shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().padding(8.dp),verticalAlignment=Alignment.CenterVertically) {
                            Box(Modifier.weight(1f),contentAlignment=Alignment.CenterStart) {
                                when {
                                    file.mime.startsWith("image/") -> AttachmentPreview(repo,repo.identity.id,file) {open(file)}
                                    file.mime.startsWith("audio/") -> AudioAttachment(repo,repo.identity.id,file)
                                    else -> TextButton(onClick={open(file)}) {
                                        Icon(if(file.mime.startsWith("video/")) Icons.Outlined.PlayCircle else Icons.Outlined.Description,null)
                                        Spacer(Modifier.width(10.dp))
                                        Column {
                                            Text(file.name,maxLines=2,overflow=TextOverflow.Ellipsis)
                                            Text(android.text.format.Formatter.formatFileSize(context,file.size.toLong()),style=MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                            val colors=MaterialTheme.colorScheme
                            FilledTonalIconButton(
                                enabled=present,
                                onClick={if(closingFiles==null) remove(file)},
                                shape=CircleShape,
                                colors=IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor=popupControlFill(colors.surfaceContainerHigh,colors.onSurface),
                                    contentColor=colors.onSurface
                                )
                            ) {
                                Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_remove_1_s,file.name),Modifier.size(18.dp))
                            }
                        }
                    }
                    }
                }
            }
        }
    }
    photo?.let { file ->
        val images=displayedFiles.filter { it.mime.startsWith("image/") }
        ImageViewer(images,images.indexOf(file),{it.id},{photo=null},title={it.name},subtitle={""},
            actions={ image,showInfo -> buildList {
                add(ImageViewerAction(LocalizedStrings.ui_information,Icons.Outlined.Info,showInfo))
                if(!busy) add(ImageViewerAction(LocalizedStrings.share_remove,Icons.Outlined.Close,{remove(image)},true))
            } },info={image ->
                Text(android.text.format.Formatter.formatFileSize(context,image.size.toLong()))
            }) { image,visible,drag,swipe,tap ->
            AttachmentPreview(repo,repo.identity.id,image,large=true,visible=visible,modifier=Modifier.fillMaxSize(),
                drag=drag,swipe=swipe,open=tap)
        }
    }
}

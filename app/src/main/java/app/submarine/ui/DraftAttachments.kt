package app.submarine.ui

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import app.submarine.core.Attachment
import app.submarine.data.Repository
import app.submarine.openAttachmentExternally
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable internal fun DraftAttachmentsOverlay(repo:Repository,files:List<Attachment>,discard:(Attachment)->Unit) {
    val visible=remember { androidx.compose.animation.core.MutableTransitionState(false) }
    var last by remember {mutableStateOf(emptyList<Attachment>())}
    var reviewing by remember {mutableStateOf(false)}
    SideEffect {
        if(files.isNotEmpty()) last=files
        visible.targetState=files.isNotEmpty()
    }
    val preview=files.ifEmpty {last}
    if(reviewing) DraftAttachmentsSheet(repo,files,discard) {reviewing=false}
    if(!visible.targetState && !visible.currentState && visible.isIdle) return
    val gap=with(androidx.compose.ui.platform.LocalDensity.current) {4.dp.roundToPx()}
    val position=remember(gap) { object:PopupPositionProvider {
        override fun calculatePosition(anchorBounds:IntRect,windowSize:IntSize,layoutDirection:LayoutDirection,popupContentSize:IntSize):IntOffset {
            val x=anchorBounds.center.x-popupContentSize.width/2
            return IntOffset(x.coerceIn(0,(windowSize.width-popupContentSize.width).coerceAtLeast(0)),(anchorBounds.top-gap-popupContentSize.height).coerceAtLeast(0))
        }
    } }
    Box(Modifier.fillMaxWidth().height(0.dp)) {
        Popup(popupPositionProvider=position,properties=PopupProperties(focusable=false,dismissOnClickOutside=false,dismissOnBackPress=false)) {
            AnimatedVisibility(visibleState=visible,enter=fadeIn()+scaleIn(initialScale=.96f),exit=fadeOut()+scaleOut(targetScale=.96f)) {
                val voice=preview.singleOrNull()?.takeIf {it.mime=="audio/x-submarine-voice"}
                if(voice!=null) AudioAttachment(repo,repo.identity.id,voice,onDiscard={discard(voice)},modifier=Modifier.padding(horizontal=16.dp))
                else Surface(onClick={reviewing=true},shape=CircleShape,color=MaterialTheme.colorScheme.surfaceContainerHigh,
                    border=BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
                    Row(Modifier.padding(horizontal=14.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.AttachFile,null,Modifier.size(18.dp),tint=MaterialTheme.colorScheme.primary)
                        Text("Вложения · ${preview.size}",style=MaterialTheme.typography.labelLarge)
                        Icon(Icons.Outlined.ExpandLess,"Предпросмотр вложений",Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun DraftAttachmentsSheet(repo:Repository,files:List<Attachment>,remove:(Attachment)->Unit,close:()->Unit) {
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
    val list=rememberLazyListState()
    val rows=remember { mutableStateListOf<Attachment>().apply {addAll(files)} }
    LaunchedEffect(files) {
        rows.addAll(files.filter { addition -> rows.none {it.id==addition.id} })
        snapshotFlow {list.layoutInfo.visibleItemsInfo.map {it.key}.toSet()}.collect { visible ->
            rows.removeAll {row -> row !in files && row.id !in visible}
        }
    }
    LaunchedEffect(rows.isEmpty(),files.isEmpty()) {
        if(rows.isEmpty() && files.isEmpty()) {sheet.hide();close()}
    }
    ModalBottomSheet(onDismissRequest=close,sheetState=sheet) {
        Column(Modifier.fillMaxWidth().padding(horizontal=20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Вложения · ${files.size}",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                IconButton(onClick=close) {Icon(Icons.Outlined.Close,"Закрыть предпросмотр")}
            }
            if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=460.dp),state=list,contentPadding=PaddingValues(bottom=12.dp)) {
                items(rows,key={it.id}) { file ->
                    val present=file in files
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
                            IconButton(enabled=present,onClick={remove(file)}) {Icon(Icons.Outlined.Close,"Убрать ${file.name}",Modifier.size(18.dp))}
                        }
                    }
                    }
                }
            }
        }
    }
    photo?.let { file ->
        Dialog(onDismissRequest={photo=null},properties=DialogProperties(usePlatformDefaultWidth=false)) {
            Surface(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().systemBarsPadding()) {
                    AttachmentPreview(repo,repo.identity.id,file,large=true,modifier=Modifier.fillMaxSize()) {}
                    FilledTonalIconButton(onClick={photo=null},modifier=Modifier.align(Alignment.TopEnd).padding(10.dp)) {Icon(Icons.Outlined.Close,"Закрыть фото")}
                }
            }
        }
    }
}

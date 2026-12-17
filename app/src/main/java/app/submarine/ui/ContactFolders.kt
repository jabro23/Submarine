package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.submarine.core.ContactFolder
import app.submarine.core.GlassHighlight
import app.submarine.core.GlassStyle
import app.submarine.core.Peer
import app.submarine.core.newId
import app.submarine.UnreadBadge

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun ContactFolderBar(
    folders:List<ContactFolder>,selected:String?,unread:Map<String?,Int>,redUnread:Boolean,
    showChatsLabel:Boolean,showCustomLabels:Boolean,swipeHighlight:Long,
    select:(String?)->Unit,create:()->Unit,edit:(ContactFolder)->Unit
) {
    val scroll=androidx.compose.foundation.lazy.rememberLazyListState()
    val active=folders.firstOrNull { it.id==selected }
    val selectedIndex=folders.indexOfFirst { it.id==selected }+1
    val pulse=remember { Animatable(0f) }
    LaunchedEffect(selectedIndex,swipeHighlight) {
        pulse.snapTo(0f)
        val layout=scroll.layoutInfo
        if(layout.visibleItemsInfo.none { it.index==selectedIndex && it.offset>=layout.viewportStartOffset &&
                it.offset+it.size<=layout.viewportEndOffset-layout.afterContentPadding }) {
            scroll.animateScrollToItem(selectedIndex)
        }
        if(swipeHighlight!=0L) {
            pulse.animateTo(1f,tween(110))
            pulse.animateTo(0f,tween(460))
        }
    }
    var expanded by remember { mutableStateOf(false) }
    var optionsWidth by remember { mutableIntStateOf(0) }
    val optionsInset=with(LocalDensity.current) { (optionsWidth.toDp()-48.dp).coerceAtLeast(0.dp) }
    val compact=!expanded && optionsInset==0.dp
    val scrolledBackdrop=rememberScrolledBackdrop()
    Box(Modifier.fillMaxWidth().padding(start=15.dp,end=12.dp),contentAlignment=Alignment.CenterStart) {
        LazyRow(Modifier.fillMaxWidth().captureScrolledBackdrop(scrolledBackdrop)
            .graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithCache {
            val rtl=layoutDirection==androidx.compose.ui.unit.LayoutDirection.Rtl
            val edge=minOf(14.dp.toPx(),size.width/2f)
            val start=Brush.horizontalGradient(listOf(Color.Transparent,Color.Black),0f,edge)
            val end=Brush.horizontalGradient(listOf(Color.Black,Color.Transparent),size.width-edge,size.width)
            onDrawWithContent {
                drawContent()
                if(edge>0 && (if(rtl) scroll.canScrollForward else scroll.canScrollBackward))
                    drawRect(start,size=Size(edge,size.height),blendMode=BlendMode.DstIn)
                if(edge>0 && (if(rtl) scroll.canScrollBackward else scroll.canScrollForward))
                    drawRect(end,topLeft=Offset(size.width-edge,0f),size=Size(edge,size.height),blendMode=BlendMode.DstIn)
            }
        },state=scroll,contentPadding=PaddingValues(start=5.dp,end=53.dp+optionsInset,top=5.dp,bottom=5.dp),
            horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            item("all") {
                FolderTile(stringResource(LocalizedStrings.contact_category_uncategorized),
                    null,selected==null,unread[null] ?: 0,redUnread,onClick={ select(null) },
                    showLabel=showChatsLabel,highlight=if(selected==null) pulse.value else 0f)
            }
            items(folders,key={it.id}) { folder ->
                FolderTile(folder.name,folder.emoji,selected==folder.id,unread[folder.id] ?: 0,redUnread,
                    onClick={ select(folder.id) },onEdit={ edit(folder) },modifier=Modifier.animateItem(placementSpec=tween(220)),
                    showLabel=showCustomLabels,highlight=if(selected==folder.id) pulse.value else 0f)
            }
        }
        val shape=CircleShape
        Surface(modifier=Modifier.align(Alignment.CenterEnd).onSizeChanged { optionsWidth=it.width }
            .clip(shape).cardBackdrop(shape,scrolledBackdrop.takeUnless { compact }),
            shape=shape,color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                AnimatedVisibility(expanded,enter=expandHorizontally(tween(190),expandFrom=Alignment.End)+fadeIn(),
                    exit=shrinkHorizontally(tween(175),shrinkTowards=Alignment.End)+fadeOut()) {
                    Row {
                        if(active!=null) IconButton(onClick={expanded=false; edit(active)}) { Icon(Icons.Outlined.Edit,stringResource(LocalizedStrings.ui_set_up_a_folder)) }
                        IconButton(onClick={expanded=false; create()}) { Icon(Icons.Outlined.Add,stringResource(LocalizedStrings.ui_create_a_folder)) }
                    }
                }
                IconButton(onClick={expanded=!expanded}) { FolderOptionsIcon(expanded) }
            }
        }
    }
}

@Composable private fun FolderOptionsIcon(expanded:Boolean) {
    val progress by animateFloatAsState(if(expanded) 1f else 0f,tween(190),label="folderOptionsIcon")
    val color=LocalContentColor.current
    val description=stringResource(if(expanded) LocalizedStrings.ui_collapse_contact_categories else LocalizedStrings.ui_contact_categories)
    Canvas(Modifier.size(24.dp).semantics {
        contentDescription=description
    }) {
        val half=8.dp.toPx()
        val stroke=2.dp.toPx()
        fun line(y:Float,rotation:Float,width:Float,alpha:Float=1f) {
            rotate(rotation,pivot=Offset(center.x,y)) {
                drawLine(color,Offset(center.x-width,y),Offset(center.x+width,y),stroke,StrokeCap.Round,alpha=alpha)
            }
        }
        val separation=5.dp.toPx()*(1f-progress)
        line(center.y-separation,45f*progress,half)
        line(center.y+separation,-45f*progress,half)
        if(progress<1f) line(center.y,0f,half*(1f-progress),1f-progress)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun FolderTile(
    label:String,emoji:String?,selected:Boolean,unread:Int,redUnread:Boolean,onClick:()->Unit,
    modifier:Modifier=Modifier,onEdit:(()->Unit)?=null,showLabel:Boolean=true,highlight:Float=0f
) {
    val colors=MaterialTheme.colorScheme
    val selection by animateFloatAsState(if(selected) 1f else 0f,tween(220),label="Category selection")
    val fill=lerp(lerp(colors.surfaceContainer,colors.primaryContainer,selection),colors.primary,highlight*.26f)
    val badgeVisible=unread>0 && !selected
    val endPadding by animateDpAsState(
        if(!showLabel) 5.dp else if(badgeVisible) (if(unread>99) 32.dp else 26.dp) else 12.dp,
        label="folderUnreadInset"
    )
    var lastUnread by remember { mutableIntStateOf(0) }
    SideEffect { if(unread>0) lastUnread=unread }
    val interaction=if(onEdit!=null) Modifier.combinedClickable(onClick=onClick,
        onLongClickLabel=stringResource(LocalizedStrings.ui_set_up_a_folder),onLongClick=onEdit)
        else Modifier.clickable(onClick=onClick)
    val volume=LocalGlassStyle.current==GlassStyle.EXTRA && LocalGlassHighlight.current==GlassHighlight.VOLUME &&
        LocalGlassOutline.current && LocalBlurRadius.current>0f
    val elevation=if(volume && selection>0f) Modifier.shadow(2.dp*selection,CircleShape,clip=false,
        ambientColor=Color.Black.copy(alpha=.24f),spotColor=Color.Black.copy(alpha=.44f)) else Modifier
    Box(modifier.semantics { this.selected=selected }) {
        Surface(modifier=elevation.clip(CircleShape).cardBackdrop(CircleShape).then(interaction),shape=CircleShape,
            color=frostedTint(fill),border=BorderStroke(1.dp,colors.primary.copy(alpha=.30f*selection+.36f*highlight))) {
            Row(Modifier.padding(start=5.dp,end=endPadding,top=5.dp,bottom=5.dp),verticalAlignment=Alignment.CenterVertically) {
                val description=if(showLabel) Modifier else Modifier.clearAndSetSemantics { contentDescription=label }
                Box(Modifier.size(38.dp).background(lerp(colors.secondaryContainer,colors.primary,selection*.18f+highlight*.16f),CircleShape).then(description),
                    contentAlignment=Alignment.Center) {
                    if(emoji==null) Icon(Icons.Outlined.Folder,null,Modifier.size(20.dp))
                    else Text(emoji,Modifier.fillMaxWidth(),textAlign=TextAlign.Center,maxLines=1,
                        style=LocalTextStyle.current.copy(fontSize=24.sp,lineHeight=30.sp,
                            platformStyle=PlatformTextStyle(includeFontPadding=false),
                            lineHeightStyle=LineHeightStyle(LineHeightStyle.Alignment.Center,LineHeightStyle.Trim.None)))
                }
                AnimatedVisibility(showLabel,enter=expandHorizontally(expandFrom=Alignment.Start)+fadeIn(),
                    exit=shrinkHorizontally(shrinkTowards=Alignment.Start)+fadeOut()) {
                    Text(label,Modifier.padding(start=7.dp).widthIn(max=140.dp),maxLines=1,
                        overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        }
        val badgePosition=if(showLabel) Modifier.padding(top=3.dp,end=4.dp) else Modifier.offset(x=4.dp,y=(-2).dp)
        AnimatedVisibility(badgeVisible,Modifier.align(Alignment.TopEnd).then(badgePosition),enter=fadeIn(),exit=fadeOut()) {
            UnreadBadge(if(unread>0) unread else lastUnread,redUnread,compact=true)
        }
    }
}

@Composable internal fun ContactFolderEditor(
    folder:ContactFolder?,peers:List<Peer>,groups:Map<String,String>,close:()->Unit,save:(ContactFolder)->Unit,delete:(String)->Unit,
    backdrop:ScrolledBackdrop?=null, moveEarlier:(()->Unit)?=null,moveLater:(()->Unit)?=null
) {
    val landscapeEditor = LocalLandscapeCategoryEditor.current
    DisposableEffect(landscapeEditor) {
        landscapeEditor?.value = true
        onDispose { landscapeEditor?.value = false }
    }
    val id=remember(folder?.id) { folder?.id ?: newId() }
    var title by remember(id) { mutableStateOf(folder?.name.orEmpty()) }
    var emoji by remember(id) { mutableStateOf(folder?.emoji ?: "📁") }
    var members by remember(id) { mutableStateOf(folder?.members.orEmpty()) }
    var confirmDelete by remember(id) { mutableStateOf(false) }
    val shape=RoundedCornerShape(28.dp)
    val glass=LocalBlurRadius.current>0f && (LocalCardBackdrop.current!=null || backdrop!=null)
    val dialogBackdrop=if(glass) Modifier.cardBackdrop(shape,backdrop,minimumBlur=10.dp) else Modifier
    if(confirmDelete && folder!=null) {
        FrostedAlertDialog(onDismissRequest={confirmDelete=false},title={Text(stringResource(LocalizedStrings.ui_delete_the_folder_1_s, folder.name))},
            shape=shape,modifier=dialogBackdrop,minimumContainerOpacity=if(glass) .70f else 0f,useWindowFrost=!glass,
            text={Text(stringResource(LocalizedStrings.ui_contacts_will_return_to_the_general_list))},
            confirmButton={Button(onClick={delete(id)}) {Text(stringResource(LocalizedStrings.ui_delete_2))}},
            dismissButton={TextButton(onClick={confirmDelete=false}) {Text(stringResource(LocalizedStrings.ui_cancellation))}})
        return
    }
    FrostedAlertDialog(onDismissRequest=close,title={Text(if(folder==null) stringResource(LocalizedStrings.ui_new_folder) else stringResource(LocalizedStrings.ui_set_up_a_folder))},
        shape=shape,modifier=dialogBackdrop,minimumContainerOpacity=if(glass) .70f else 0f,useWindowFrost=!glass,
        text={
            val list=androidx.compose.foundation.lazy.rememberLazyListState()
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=430.dp).scrollDecoration(list,transparentEdges=true),state=list,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                item {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(56.dp).background(MaterialTheme.colorScheme.primaryContainer,CircleShape),contentAlignment=Alignment.Center) {
                            Text(emoji.ifBlank { "📁" },fontSize=30.sp,maxLines=1)
                        }
                        OutlinedTextField(title,{title=it.take(36)},Modifier.weight(1f),singleLine=true,label={Text(stringResource(LocalizedStrings.ui_title))})
                    }
                }
                item {
                    val scroll=rememberScrollState()
                    Row(Modifier.horizontalEdgeFade(scroll).horizontalScroll(scroll),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        listOf("📁","⭐","🌊","🐙","💬","🏠","💼","🎮","⚓","🛠️","🫧","🐋").forEach { symbol ->
                            FilterChip(emoji==symbol,{emoji=symbol},{Text(symbol,fontSize=18.sp)})
                        }
                    }
                    OutlinedTextField(emoji,{ input ->
                        val text=input.trim()
                        val iterator=android.icu.text.BreakIterator.getCharacterInstance()
                        iterator.setText(text)
                        val end=iterator.last()
                        val start=iterator.previous()
                        emoji=if(start==android.icu.text.BreakIterator.DONE) "" else text.substring(start,end).takeIf { it.length<=24 }.orEmpty()
                    },Modifier.fillMaxWidth(),singleLine=true,label={Text(stringResource(LocalizedStrings.ui_his_emoji))})
                }
                if(folder!=null) item {
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick={moveEarlier?.invoke()},enabled=moveEarlier!=null,modifier=Modifier.weight(1f)) { Text("Раньше") }
                        FilledTonalButton(onClick={moveLater?.invoke()},enabled=moveLater!=null,modifier=Modifier.weight(1f)) { Text("Позже") }
                    }
                }
                item { Text(stringResource(LocalizedStrings.ui_contacts),style=MaterialTheme.typography.titleSmall) }
                items(peers.sortedBy { it.displayName.lowercase() },key={it.id}) { peer ->
                    Surface(shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().clickable { members=if(peer.id in members) members-peer.id else members+peer.id }
                            .padding(horizontal=10.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
                            app.submarine.Avatar(peer.displayName,photo=peer.avatar,size=36.dp)
                            Text(peer.displayName,Modifier.weight(1f).padding(start=8.dp))
                            Checkbox(peer.id in members,null)
                        }
                    }
                }
                if(groups.isNotEmpty()) item {
                    Text(stringResource(LocalizedStrings.folder_group_chats),style=MaterialTheme.typography.titleSmall)
                }
                items(groups.entries.sortedBy { it.value.lowercase() },key={it.key}) { (key,title) ->
                    Surface(shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().clickable { members=if(key in members) members-key else members+key }
                            .padding(horizontal=10.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
                            app.submarine.Avatar(title,size=36.dp)
                            Text(title,Modifier.weight(1f).padding(start=8.dp))
                            Checkbox(key in members,null)
                        }
                    }
                }
                if(folder!=null) item { TextButton(onClick={confirmDelete=true}) {
                    Text(stringResource(LocalizedStrings.ui_delete_contact_category),color=MaterialTheme.colorScheme.error)
                } }
            }
        },confirmButton={Button(onClick={save(ContactFolder(id,title.trim(),emoji.trim().ifBlank { "📁" },members,folder?.order.orEmpty()))},
            enabled=title.isNotBlank()) {Text(stringResource(LocalizedStrings.ui_save))}},dismissButton={TextButton(onClick=close) {Text(stringResource(LocalizedStrings.ui_cancellation))}})
}

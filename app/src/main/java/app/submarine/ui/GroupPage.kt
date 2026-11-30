package app.submarine.ui
import androidx.compose.ui.layout.onSizeChanged

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import app.submarine.Avatar
import app.submarine.MessageComposer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.automirrored.outlined.Forward
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.launch

private enum class GroupSection { Chat, Info, Members }

@OptIn(ExperimentalFoundationApi::class)
@Composable fun GroupPage(repo:Repository,state:VaultState,id:String?,open:(Message)->Unit,save:(Message)->Unit,forward:(List<Message>)->Unit,close:()->Unit) {
    val scope=rememberCoroutineScope()
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun run(block:suspend ()->Unit) { if(!busy) scope.launch {
        busy=true
        try { block(); error="" } catch(e:kotlinx.coroutines.CancellationException) { throw e } catch(e:Exception) { error=e.localizedMessage.orEmpty() } finally { busy=false }
    } }
    val storedGroup=state.groups.find { it.id==id }
    val group=remember(storedGroup) { storedGroup?.let { g->if(g.hiddenLines.isEmpty()) g else g.copy(lines=g.lines.filterNot {it.id in g.hiddenLines}) } }
    val pins=remember(id) { PinBrowser() }
    val pinnedRows=remember(group?.lines,group?.pins) { buildList {
        if(group!=null && group.pins.isNotEmpty()) group.lines.forEachIndexed { index,line ->
            group.pins[line.id]?.takeIf { it.active }?.let { add(PinnedRow(line.id,index,pinExcerpt(line.text,line.attachment),line.time,it.order)) }
        }
    } }
    var selected by remember(id) { mutableStateOf(emptySet<String>()) }
    val pageProgress=remember(id){Animatable(0f)}
    var leaving by remember(id){mutableStateOf(false)}
    LaunchedEffect(id,leaving){
        pageProgress.animateTo(if(leaving) 0f else 1f,tween(if(leaving) 210 else 260))
        if(leaving) close()
    }
    LaunchedEffect(group?.closed) { if(group?.closed==true) leaving=true }
    var section by rememberSaveable(id) { mutableStateOf(GroupSection.Chat) }
    var chosen by remember { mutableStateOf("") }
    var editingLine by remember(id) { mutableStateOf<GroupLine?>(null) }
    var removingLines by remember(id) { mutableStateOf(emptyList<GroupLine>()) }
    var reply by remember(id) { mutableStateOf<GroupLine?>(null) }
    var everyone by remember(removingLines) {mutableStateOf(false)}
    fun beginReply(line:GroupLine) { selected=emptySet(); chosen=""; reply=line }
    fun back() { if(pins.back()) return; if(selected.isNotEmpty()) selected=emptySet() else if(section!=GroupSection.Chat) section=GroupSection.Chat else leaving=true }
    Dialog(onDismissRequest=::back,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        val view=androidx.compose.ui.platform.LocalView.current
        val dark=resolvedDark(state)
        SideEffect {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { window ->
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window,false)
                window.setDimAmount(0f)
                window.setWindowAnimations(0)
                window.statusBarColor=android.graphics.Color.TRANSPARENT
                window.navigationBarColor=android.graphics.Color.TRANSPARENT
                window.navigationBarDividerColor=android.graphics.Color.TRANSPARENT
                window.isNavigationBarContrastEnforced=false
                window.isStatusBarContrastEnforced=false
                androidx.core.view.WindowCompat.getInsetsController(window,view).apply {
                    isAppearanceLightStatusBars=!dark; isAppearanceLightNavigationBars=!dark
                }
            }
        }
        Surface(Modifier.fillMaxSize().graphicsLayer {
            alpha=pageProgress.value
            translationX=size.width*(1f-pageProgress.value)*0.1f
        }) {
            SettingsFeedbackHost {
            val feedback=LocalSettingsFeedback.current
            LaunchedEffect(error) { if(error.isNotBlank()) { feedback(error,false); error="" } }
            Box(Modifier.fillMaxSize()) {
            if(group!=null && !group.invited) SceneWallpaper(repo,state.chatWallpaper,group.wallpaper,group.admin)
            Column(Modifier.fillMaxSize().systemBarsPadding()) {

                
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal=4.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
                    IconButton(onClick=::back) {Icon(Icons.AutoMirrored.Outlined.ArrowBack,"Назад")}
                    if(group!=null && !group.invited) {
                        GroupIcon()
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(enabled=section!=GroupSection.Info) { section=GroupSection.Info }.padding(horizontal=10.dp)) {
                            ChatHeaderName(group.title)
                            androidx.compose.animation.Crossfade(group.status.ifBlank { "Участники · "+group.members.size },label="groupStatus") {ContactSubtitle(it)}
                        }
                        PinButtonsVisibility(state.pinShortcut && pinnedRows.isNotEmpty()) {
                            Row {
                                LatestPinButton(pinnedRows,pins) { section=GroupSection.Chat }
                                IconButton(onClick={pins.listing=true}) { Icon(Icons.Outlined.FormatListBulleted,"Список закреплений") }
                            }
                        }
                        IconButton(onClick={section=GroupSection.Members},enabled=section!=GroupSection.Members) { Icon(Icons.Outlined.Group,"Участники группы") }
                    } else Text(if(id==null) "Новая группа" else "Приглашение",style=MaterialTheme.typography.titleMedium)
                }
                
                PinNavigation(pins,pinnedRows) { section=GroupSection.Chat }
                if(id==null) {
                    var title by rememberSaveable { mutableStateOf("") }
                    var targets by remember { mutableStateOf(emptySet<String>()) }
                    Column(Modifier.fillMaxSize().imePadding().padding(horizontal=20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Spacer(Modifier.height(4.dp))
                        Surface(shape=RoundedCornerShape(24.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
                            Row(Modifier.fillMaxWidth().padding(16.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                GroupIcon()
                                OutlinedTextField(title,{title=it.take(64)},Modifier.weight(1f),label={Text("Название группы")},singleLine=true,shape=RoundedCornerShape(16.dp))
                            }
                        }
                        Text("Кого пригласить"+(if(targets.isEmpty()) "" else " · "+targets.size),style=MaterialTheme.typography.titleMedium)
                        if(state.peers.isEmpty()) Text("Добавьте контакт, чтобы пригласить его в группу.",style=MaterialTheme.typography.bodyMedium)
                        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) { items(state.peers,key={it.id}) { peer ->
                            val selected=peer.id in targets
                            Surface(shape=RoundedCornerShape(16.dp),color=if(selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                                Row(Modifier.fillMaxWidth().clickable { if(selected) targets-=peer.id else if(targets.size<32) targets+=peer.id }.padding(12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                    Avatar(peer.displayName,photo=peer.avatar,size=40.dp,actor=peer.id)
                                    Text(peer.displayName,Modifier.weight(1f)); Checkbox(selected,onCheckedChange=null)
                                }
                            }
                        } }
                        Button(modifier=Modifier.fillMaxWidth(),enabled=!busy && title.isNotBlank() && targets.isNotEmpty(),onClick={run {repo.createGroup(title,targets);leaving=true}}) {Text("Создать и пригласить")}
                        Spacer(Modifier.height(4.dp))
                    }
                } else if(group!=null) {
                    val admin=group.admin==repo.identity.id
                    fun name(actor:String)=if(actor==repo.identity.id) "Вы" else state.peers.find { it.id==actor }?.displayName ?: group.lines.lastOrNull { it.author==actor }?.name ?: actor.take(8)

                    var confirmation by remember { mutableStateOf<Pair<String,String>?>(null) }
                    fun toggleLine(id:String) { selected=if(id in selected) selected-id else selected+id }
                    LaunchedEffect(group.lines) { if(selected.isNotEmpty()) selected=selected.intersect(group.lines.map { it.id }.toSet()) }
                    androidx.activity.compose.BackHandler(selected.isNotEmpty()) {selected=emptySet()}
                    var draft by rememberSaveable(group.id) { mutableStateOf("") }
                    if(group.invited) {
                        val joining=remember(state.events,group.id) { state.events.any { it.kind==Kind.GROUP && it.origin==repo.identity.id && it.chatId==group.admin && runCatching { codec.decodeFromString<GroupWire>(it.text) }.getOrNull()?.let { w->w.op=="join" && w.group==group.id }==true } }
                        Box(Modifier.fillMaxSize().padding(24.dp),contentAlignment=Alignment.Center) {
                            Surface(shape=RoundedCornerShape(32.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Column(Modifier.fillMaxWidth().padding(24.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(14.dp)) {
                                    GroupIcon(76)
                                    Text(group.title,style=MaterialTheme.typography.headlineSmall,textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                                    Text("Вас приглашает "+name(group.admin),style=MaterialTheme.typography.bodyMedium)
                                    Button(modifier=Modifier.fillMaxWidth(),enabled=!busy && !joining,onClick={run {repo.groupAction(group.id,"join")}}) {Text(if(joining) "Ожидаем подтверждения" else "Вступить в группу")}
                                }
                            }
                        }
                    } else {
                        var attachments by remember(group.id) { mutableStateOf(emptyList<Attachment>()) }
                        val position=rememberChatScrollPosition("${repo.identity.id}/group/${group.id}",remember(group.lines){ group.lines.map { it.id } })
                        val chatList=position.list
                        val bubbleWidths=remember(group.id) { BubbleWidths() }
                        val displayedWidths=remember(group.id) { BubbleWidths() }
                        val ranges=remember(group.lines,group.forwardedLines,state.mergeMinuteMessages,bubbleWidths) {
                            if(state.mergeMinuteMessages) MinuteLayoutIndex(group.lines,{it.author},{it.time},{bubbleWidths[it.id] ?: 0},{it.id in group.forwardedLines}) else null
                        }
                        val appended=rememberAppendedTail(group.id,group.lines) { it.id }
                                fun seamAt(index:Int):Boolean {
                                    if(ranges?.get(index)?.let { index>it.first }==true) return true
                                    if(!state.mergeMinuteMessages || index<=0 || index>=group.lines.size) return false
                                    val a=group.lines[index-1]
                                    val b=group.lines[index]
                                    if(a.id in bubbleWidths && b.id in bubbleWidths) return false
                                    return a.author==b.author && (a.id in group.forwardedLines)==(b.id in group.forwardedLines) && a.time/60_000==b.time/60_000
                                }
                                
                        var follow by remember(group.id) { mutableStateOf(position.openedAtEnd) }
                        var previousTail by remember(group.id) { mutableStateOf(group.lines.lastOrNull()?.id) }
                        Crossfade(section,modifier=Modifier.fillMaxSize(),animationSpec=tween(220),label="groupManagement") { management ->
                        Column(Modifier.fillMaxSize()) {
                        if(management!=GroupSection.Chat) {
                            val backgroundPicker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri-> if(uri!=null) run {repo.groupWallpaper(group.id,uri)} }
                            var statusEdit by remember {mutableStateOf(false)}
                            var statusText by remember {mutableStateOf(group.status)}
                            val scroll=rememberLazyListState()
                            LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).scrollDecoration(scroll),state=scroll,contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                                if(management==GroupSection.Info) {
                                    item { Text("О группе",style=MaterialTheme.typography.titleLarge) }
                                    item { MenuOption(Icons.Outlined.PushPin,"Закрепления","Сообщения группы",{pins.listing=true},true) }
                                    item { Surface(shape=RoundedCornerShape(22.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
                                        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                            Text(group.title,style=MaterialTheme.typography.titleMedium)
                                            if(group.status.isNotBlank()) Text(group.status)
                                            Text("Администратор · "+name(group.admin),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    } }
                                }
                                if(admin && management==GroupSection.Info) {
                                    item {Text("Оформление",style=MaterialTheme.typography.titleLarge)}
                                    item {MenuOption(Icons.Outlined.Wallpaper,"Фон группы","Общий для всех участников",{backgroundPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))},!busy)}
                                    item { androidx.compose.animation.AnimatedVisibility(group.wallpaper!=null) {OutlinedButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,onClick={run {repo.groupWallpaper(group.id,null)}}) {Text("Убрать общий фон")}} }
                                    item {MenuOption(Icons.Outlined.Edit,"Статус группы",group.status.ifBlank { "Отображается под названием группы" },{statusText=group.status;statusEdit=true},!busy)}
                                }
                                if(management==GroupSection.Members) {
                                item {Text("Участники · "+group.members.size,Modifier.padding(top=12.dp),style=MaterialTheme.typography.titleLarge)}
                                items(group.members.sortedBy { if(it==group.admin) "" else name(it) },key={it}) { actor ->
                                    Surface(modifier=Modifier.animateItem(),shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
                                        Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                            Avatar(name(actor),photo=if(actor==repo.identity.id) state.avatar else state.peers.find {it.id==actor}?.avatar.orEmpty(),size=40.dp,actor=actor.takeUnless {it==repo.identity.id})
                                            Column(Modifier.weight(1f)) {
                                                Text(name(actor),style=MaterialTheme.typography.titleMedium)
                                                if(actor==group.admin) Text("Администратор",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            if(admin && actor!=group.admin) IconButton(onClick={confirmation="kick" to actor}) {Icon(Icons.Outlined.PersonRemove,"Исключить "+name(actor))}
                                        }
                                    }
                                }
                                if(group.pending.isNotEmpty()) {
                                    item {Text("Приглашены · "+group.pending.size,style=MaterialTheme.typography.titleMedium)}
                                    items(group.pending.sortedBy(::name),key={"pending-"+it}) { actor ->
                                        Text(name(actor),Modifier.animateItem().padding(horizontal=12.dp,vertical=6.dp))
                                    }
                                }
                                }
                                if((admin && management==GroupSection.Info) || (!admin && management==GroupSection.Members && repo.identity.id in group.members)) item("group-exit") { OutlinedButton(onClick={confirmation=(if(admin) "delete" else "leave") to ""},modifier=Modifier.fillMaxWidth().padding(top=14.dp),enabled=!busy,colors=ButtonDefaults.outlinedButtonColors(contentColor=MaterialTheme.colorScheme.error)) {
                                    Icon(if(admin) Icons.Outlined.DeleteOutline else Icons.Outlined.ExitToApp,null); Spacer(Modifier.width(10.dp)); Text(if(admin) "Удалить группу" else "Покинуть группу")
                                } }
                            }
                            if(statusEdit) AlertDialog(onDismissRequest={statusEdit=false},title={Text("Статус группы")},text={OutlinedTextField(statusText,{statusText=it.take(80)},singleLine=true,placeholder={Text("Введите статус")})},confirmButton={TextButton(onClick={run {repo.groupAction(group.id,"status",statusText.trim());statusEdit=false}}) {Text("Сохранить")}},dismissButton={TextButton(onClick={statusEdit=false}) {Text("Отмена")}})
                        } else {
                            val scroll=chatList
                            PinJumpEffect(pins,pinnedRows,scroll) { follow=false }
                            val visibleLines by remember(scroll) { derivedStateOf { scroll.layoutInfo.visibleItemsInfo.map { it.key }.toSet() } }
                            var picking by remember { mutableStateOf(false) }
                            fun importFiles(uris:List<android.net.Uri>) { picking=false; if(uris.isNotEmpty()) run {
                                require(attachments.size+uris.size<=10) {"Выберите до 10 вложений"}
                                attachments+=uris.map {repo.importFile(it)}
                            } }
                            val documents=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(),::importFiles)
                            val photos=rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10),::importFiles)
                            if(picking) RecentPhotoSheet(busy,{picking=false},::importFiles,{picking=false;documents.launch(arrayOf("*/*"))},{picking=false;photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))})
                            LaunchedEffect(scroll) {
                                snapshotFlow { scroll.isScrollInProgress to scroll.canScrollForward }.collect { (moving, more) ->
                                    if(moving) follow=!more
                                }
                            }
                            LaunchedEffect(group.lines.lastOrNull()?.id) {
                                val tail=group.lines.lastOrNull()
                                if(pins.selected==null && !pins.listing && tail!=null && (follow || (tail.id!=previousTail && tail.author==repo.identity.id))) {
                                    val appendedNow=tail.id!=previousTail
                                    follow=true
                                    scroll.scrollToItem(group.lines.size)
                                    if(appendedNow) scroll.followGrowingTail(group.lines.size) { follow }
                                }
                                previousTail=tail?.id
                            }
                            if(group.lines.isEmpty()) Box(Modifier.fillMaxWidth().weight(1f),contentAlignment=Alignment.Center) {
                                Surface(shape=RoundedCornerShape(24.dp),color=MaterialTheme.colorScheme.surfaceContainer) { Text("Начните разговор в группе",Modifier.padding(horizontal=16.dp,vertical=8.dp),style=MaterialTheme.typography.bodyMedium) }
                            } else Box(Modifier.weight(1f).fillMaxWidth()) {
                            LazyColumn(Modifier.fillMaxSize().followComposer(scroll).scrollDecoration(scroll,true),state=scroll,contentPadding=PaddingValues(12.dp)) { itemsIndexed(group.lines,key={_,line -> line.id}) { index,line ->
                                val mine=line.author==repo.identity.id
                                val origin=if(line.id in group.pendingLineIds) line.author else group.admin
                                val run=ranges?.get(index)
                                val reflow=run?.all { i -> group.lines[i].let { it.attachment==null && it.id !in group.replies && !it.text.contains("://") } }==true
                                val runWidth=if(reflow) run!!.minOf { bubbleWidths[group.lines[it].id] ?: 0 } else run?.maxOf { bubbleWidths[group.lines[it].id] ?: 0 } ?: 0
                                val joinAbove=seamAt(index)
                                val tightTop=joinAbove && !state.showEachMessageTime
                                val tightBottom=seamAt(index+1) && !state.showEachMessageTime
                                val gap by androidx.compose.animation.core.animateDpAsState(if(index==0 || joinAbove) 0.dp else 6.dp,androidx.compose.animation.core.tween(220),label="Group message spacing")
                                Box(Modifier.fillMaxWidth().expandJoinedRow(line.id,joinAbove,appended).padding(top=gap)) {
                                fun neighbourWidth(i:Int)=group.lines.getOrNull(i)?.takeIf { it.author==line.author && (it.id in group.forwardedLines)==(line.id in group.forwardedLines) }?.let { displayedWidths[it.id] }
                                val shape=messageBubbleShape(state.bubbleStyle,mine,displayedWidths[line.id],
                                    neighbourWidth(index-1),neighbourWidth(index+1),joinAbove=joinAbove,joinBelow=seamAt(index+1))
                                val measure=Modifier.onSizeChanged {
                                    displayedWidths[line.id]=it.width
                                    if(run==null) bubbleWidths[line.id]=it.width
                                }
                                Row(Modifier.fillMaxWidth().clip(shape).combinedClickable(onLongClick={toggleLine(line.id)},onClick={if(selected.isEmpty()) chosen=line.id else toggleLine(line.id)}),horizontalArrangement=if(mine) Arrangement.End else Arrangement.Start) {
                                                                        Surface(modifier=measure.clip(shape).flashPin(pins.highlight==line.id),shape=shape,border=if(line.id in selected) BorderStroke(1.5.dp,MaterialTheme.colorScheme.primary) else null,color=if(line.id in selected) MaterialTheme.colorScheme.primaryContainer else if(mine) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                                        val attachmentMessage=line.attachment?.let { file ->
                                            remember(line,origin) { line.asMessage(group) }
                                        }
                                        val reactions=group.reactions[line.id].orEmpty()
                                        MessageBubbleContent(
                                            modifier=Modifier.widthIn(max=290.dp).padding(top=if(tightTop) 1.dp else 7.dp,bottom=if(tightBottom) 1.dp else 7.dp),
                                            reflow=reflow,showFooterTime=!tightBottom,
                                            runWidth=runWidth,naturalWidth=if(run!=null) { width -> bubbleWidths[line.id]=width } else null,
                                            spacing=4.dp,timestamp=remember(line.time) {java.text.SimpleDateFormat("HH:mm",java.util.Locale.getDefault()).format(java.util.Date(line.time))},
                                            delivery=null,mode="",
                                            saveGif=null,
                                            reactions=if(reactions.isEmpty()) null else { { ReactionList(reactions,::name,photo={ actor -> if(actor==repo.identity.id) repo.state.value.avatar else repo.state.value.peers.find {it.id==actor}?.avatar.orEmpty() }) { emoji -> run {repo.groupAction(group.id,"react",emoji,line.id)} } } }
                                        ) {
                                            if(!mine) Text(name(line.author),Modifier.nickShimmer(line.author,if(line.id in selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer),style=MaterialTheme.typography.labelMedium,color=nickColor(line.author,if(line.id in selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,MaterialTheme.colorScheme.primary))
                                            group.replies[line.id]?.let { ref ->
                                                Surface(shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.clickable {
                                                    val index=group.lines.indexOfFirst {it.id==ref.messageId}
                                                    if(index>=0) scope.launch {follow=false; scroll.animateScrollToItem(index)}
                                                }) { Column(Modifier.padding(8.dp)) {
                                                    Text(name(ref.author),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
                                                    Text(ref.excerpt.ifBlank {ref.attachmentName},maxLines=2,overflow=TextOverflow.Ellipsis)
                                                } }
                                            }
                                            if(line.id in group.forwardedLines) ForwardedLabel()
                                            attachmentMessage?.takeUnless {it.base.attachment?.mime==app.submarine.net.LINK_PREVIEW_MIME}?.let { message ->
                                                val file=checkNotNull(message.base.attachment)
                                                AttachmentPreview(repo,origin,file,messageId=line.id,visible=line.id in visibleLines,onLongPress={toggleLine(line.id)},save=if(mine || file.mime=="image/gif") null else { { save(message) } }) { open(message) }
                                            }
                                            if(line.text.isNotEmpty()) {
                                                MessageTextWithLinkPreview(line.text)
                                                WebLinkCard(line.text,line.attachment,repo,origin,selected.isNotEmpty()) { toggleLine(line.id) }
                                            }
                                        }
                                    }
                                }
                                if(selected.isNotEmpty()) Box(Modifier.matchParentSize().clip(shape).combinedClickable(onClick={toggleLine(line.id)},onLongClick={toggleLine(line.id)}))
                                }
                            }; item(key="group-bottom") { Spacer(Modifier.height(1.dp)) } }
                            val lastAuthor=group.lines.lastOrNull()?.author
                            Column(Modifier.fillMaxSize()) {
                val picked=remember(group?.lines,selected) { group?.lines.orEmpty().filter {it.id in selected} }
                val single=picked.singleOrNull()
                SelectionHeaderExtension(selected.size,group?.lines?.size ?: 0,if(single?.author==repo.identity.id) 3 else 2,{selected=emptySet()},delete={
                    group?.let { removingLines=it.lines.filter { line -> line.id in selected } }
                },actions={
                    if(group!=null) {
                        SelectionActionSlot(single!=null) { MessageAction("Ответить",Icons.AutoMirrored.Outlined.Reply,{single?.let(::beginReply)},enabled=single!=null) }
                        MessageAction("Переслать",Icons.AutoMirrored.Outlined.Forward,{forward(picked.map {it.asMessage(group)})},enabled=picked.size in 1..20)
                        SelectionActionSlot(single?.author==repo.identity.id) {
                            MessageAction("Изменить",Icons.Outlined.EditNote,{editingLine=single},enabled=single?.author==repo.identity.id)
                        }
                    }
                })
                ChatAudioMiniPlayer(lastAuthor!=null && lastAuthor!=repo.identity.id && !scroll.canScrollForward)
            }
                            }
                            MessageComposer(group.id,draft,{draft=it},false,reply?.let {it.text.ifBlank {it.attachment?.name.orEmpty()}}.orEmpty(),attachments,busy,{if(reply!=null) reply=null else attachments=emptyList()},{picking=true},{
                                val outgoing=draft; val files=attachments
                                run { repo.sendGroup(group.id,outgoing,files,reply?.id); reply=null; draft=""; attachments=emptyList(); follow=true }
                            },limit=3000,repo=repo,attachmentPickerOpen=picking,discardAttachment={ voice -> attachments=attachments.filterNot { it.id==voice.id } },onGif={attachments=(attachments+it).take(10)})
                        }
                        } }
                        if(chosen.isNotEmpty()) MessageMenuDialog("Действия с сообщением",group.lines.find {it.id==chosen}?.text.orEmpty(),{chosen=""}) { ReactionPicker(group.reactions[chosen]?.get(repo.identity.id)) { emoji -> val target=chosen; chosen=""; run {repo.groupAction(group.id,"react",emoji,target)} }
                            group.lines.find {it.id==chosen}?.let { line ->
                                val active=group.pins[line.id]?.active==true
                                PinQuickAction(active) { chosen=""; run {repo.groupAction(group.id,"pin",(!active).toString(),line.id)} }
                                CopyMessageLinkCommand(line.text) { showNotice -> chosen=""; if(showNotice) feedback("Ссылка скопирована",true) }
                            }
                            if(state.extraQuickActions) group.lines.find {it.id==chosen}?.let { line ->
                                QuickCommand("Выделить",Icons.Outlined.CheckCircle) {chosen=""; selected=setOf(line.id)}
                                QuickCommand("Ответить",Icons.AutoMirrored.Outlined.Reply) { beginReply(line) }
                                QuickCommand("Переслать",Icons.AutoMirrored.Outlined.Forward) { chosen=""; forward(listOf(line.asMessage(group))) }
                                if(line.author==repo.identity.id) {
                                    QuickCommand("Изменить",Icons.Outlined.EditNote) { chosen=""; editingLine=line }
                                }
                                QuickCommand("Удалить",Icons.Outlined.DeleteOutline,true) { chosen=""; removingLines=listOf(line) }
                            }
                            group.lines.find {it.id==chosen}?.let { line -> line.attachment?.takeIf { it.canSaveFromQuickMenu() }?.let { file ->
                                QuickCommand(if(file.isGif) "Скачать GIF" else "Сохранить",Icons.Outlined.SaveAlt) {
                                    chosen="";save(line.asMessage(group))
                                }
                            } }
                        }
                        editingLine?.let { line ->
                            var text by rememberSaveable(line.id) { mutableStateOf(line.text) }
                            AlertDialog(onDismissRequest={editingLine=null},title={Text("Изменить сообщение")},
                                text={OutlinedTextField(value=text,onValueChange={text=it.take(3000)},label={Text("Текст сообщения")})},
                                confirmButton={TextButton(enabled=!busy && text!=line.text && (text.isNotBlank() || line.attachment!=null),onClick={
                                    run {repo.groupAction(group.id,"editLine",text,line.id); selected=emptySet(); editingLine=null}
                                }) {Text("Сохранить")}},dismissButton={TextButton(onClick={editingLine=null}) {Text("Отмена")}})
                        }
                        if(removingLines.isNotEmpty()) {
                            AlertDialog(onDismissRequest={removingLines=emptyList()},title={Text(if(removingLines.size==1) "Удалить сообщение?" else "Удалить выбранные сообщения?")},
                                text={Column { Text(if(everyone) "Сообщения исчезнут у всех участников." else "Сообщения исчезнут только у вас.")
                                    if(removingLines.all {it.author==repo.identity.id}) Row(Modifier.clickable {everyone=!everyone},verticalAlignment=Alignment.CenterVertically) {Checkbox(everyone,null); Text("Удалить у всех участников")}
                                }},
                                confirmButton={TextButton(enabled=!busy,onClick={run {repo.removeGroupLines(group.id,removingLines.map {it.id}.toSet(),everyone); selected=emptySet(); removingLines=emptyList()}}) {Text("Удалить")}},
                                dismissButton={TextButton(onClick={removingLines=emptyList()}) {Text("Отмена")}})
                        }
                        confirmation?.let { (op,actor) -> if(op=="delete" || op=="leave") ConfirmGroupRemoval(group.title,{confirmation=null},leave=op=="leave") {
                            confirmation=null
                            run {repo.groupAction(group.id,op)}
                        } else AlertDialog(onDismissRequest={confirmation=null},title={Text("Исключить "+name(actor)+"?")},confirmButton={TextButton(onClick={confirmation=null;run {repo.groupAction(group.id,op,actor)} }) {Text("Подтвердить")}},dismissButton={TextButton(onClick={confirmation=null}) {Text("Отмена")}}) }
                    }
                }
            }
            }
        }
    }
    }
}

@Composable internal fun ConfirmGroupRemoval(title:String,dismiss:()->Unit,leave:Boolean=false,remove:()->Unit) {
    val deadline=rememberSaveable {android.os.SystemClock.elapsedRealtime()+15_000L}
    var seconds by remember {mutableIntStateOf(15)}
    LaunchedEffect(deadline) {
        do {
            val remaining=(deadline-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
            seconds=((remaining+999)/1000).toInt()
            if(remaining>0) kotlinx.coroutines.delay(minOf(remaining,250))
        } while(remaining>0)
    }
    if(leave) {
        val visibility=remember { MutableTransitionState(false).apply { targetState=true } }
        var confirmed by remember { mutableStateOf(false) }
        fun finish(exit:Boolean) {
            if(!visibility.targetState || (exit && android.os.SystemClock.elapsedRealtime()<deadline)) return
            confirmed=exit
            visibility.targetState=false
        }
        LaunchedEffect(visibility.isIdle,visibility.targetState) {
            if(visibility.isIdle && !visibility.targetState) {
                if(confirmed) remove() else dismiss()
            }
        }
        Dialog(onDismissRequest={finish(false)}) {
            AnimatedVisibility(visibleState=visibility,
                enter=fadeIn(tween(180))+scaleIn(tween(240),initialScale=.94f),
                exit=fadeOut(tween(160))+scaleOut(tween(180),targetScale=.96f)) {
                Surface(shape=RoundedCornerShape(28.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.widthIn(max=400.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Surface(shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.errorContainer) {
                            Icon(Icons.Outlined.ExitToApp,null,Modifier.padding(12.dp).size(26.dp),tint=MaterialTheme.colorScheme.onErrorContainer)
                        }
                        Text("Покинуть группу?",style=MaterialTheme.typography.headlineSmall)
                        Text("Вы перестанете получать сообщения из группы «$title». Остальные участники смогут продолжить переписку.",
                            style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        val progress by androidx.compose.animation.core.animateFloatAsState((15-seconds)/15f,tween(300),label="leaveCountdown")
                        LinearProgressIndicator(progress={progress},drawStopIndicator={},modifier=Modifier.fillMaxWidth().padding(vertical=4.dp),
                            color=MaterialTheme.colorScheme.error)
                        Button(onClick={finish(false)},enabled=visibility.targetState,modifier=Modifier.fillMaxWidth()) {
                            Text("Остаться в группе")
                        }
                        FilledTonalButton(onClick={finish(true)},enabled=seconds==0 && visibility.targetState,modifier=Modifier.fillMaxWidth(),
                            colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,
                                contentColor=MaterialTheme.colorScheme.onErrorContainer)) {
                            Icon(if(seconds>0) Icons.Outlined.Schedule else Icons.Outlined.ExitToApp,null,Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if(seconds>0) "Выйти через $seconds с" else "Покинуть группу")
                        }
                    }
                }
            }
        }
        return
    }
    AlertDialog(onDismissRequest=dismiss,icon={Icon(Icons.Outlined.DeleteOutline,null,tint=MaterialTheme.colorScheme.error)},title={Text("Удалить группу?")},text={Text("«$title» будет удалена у всех участников. Это действие необратимо.")},
        confirmButton={TextButton(enabled=seconds==0,onClick={if(android.os.SystemClock.elapsedRealtime()>=deadline) remove()}) {Text(if(seconds>0) "Удалить через $seconds с" else "Удалить у всех")}},
        dismissButton={TextButton(onClick=dismiss){Text("Отмена")}})
}

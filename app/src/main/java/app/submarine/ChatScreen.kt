package app.submarine

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.LinkState
import app.submarine.net.confirmedDirect
import app.submarine.net.ATTACHMENT_BYTES_SENT
import app.submarine.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun ChatScreen(repo: Repository,chat: String,peer: Peer?,messages: List<Message>,link: LinkState?,draft: String,onDraft: (String)->Unit,quote: String,editing: Boolean,files: List<Attachment>,busy: Boolean,back: ()->Unit,cancel: ()->Unit,attach: ()->Unit,send: (Boolean)->Unit,call: ()->Unit,exportHistory: ()->Unit,clearHistory: ()->Unit,replySelection: ()->Unit,forwardSelection: ()->Unit,selected: Set<String>,toggle: (Message)->Unit,clearSelection: ()->Unit,deleteSelection: ()->Unit,editSelection: ()->Unit,menu: (Message)->Unit,open: (Message)->Unit,save: (Message)->Unit,info: ()->Unit,openGroup:(String)->Unit={},removeContact: ()->Unit = {},manualRead: Boolean = false,reportRead: ()->Unit = {},videoCall:()->Unit={},attachmentPickerOpen:Boolean=false,discardAttachment:(Attachment)->Unit={cancel()},onGif:((Attachment)->Unit)?=null,videoOverlay:@Composable ((String)->Boolean)->Unit={},preparing:Boolean=false,clearAttachments:()->Unit={files.forEach(discardAttachment)},readingVisible:Boolean=true,sendCircle:(suspend (Attachment)->Unit)?=null,cancelReply:()->Unit=cancel,sharedHistoryBackdrop:ScrolledBackdrop?=null,preparedHistory:PreparedChatHistory?=null,showAudioPlayer:Boolean=true,replyTarget:ReplyReference?=null,navigationInset:Dp=0.dp,statusInset:Dp=0.dp,attachmentJump:String?=null,onAttachmentJump:()->Unit={},showContactMarks:Boolean?=null,onContactMarksShown:()->Unit={},swipeReply:((Message)->Unit)?=null,otherUnread:Int=0) {
    val deliveryState by repo.state.collectAsStateWithLifecycle()
    val cloudKey=peer?.encryptionKey.orEmpty()
    val postQuantumKey by produceState<String?>(null,cloudKey) {
        val supported=cloudKey.isNotEmpty() && withContext(Dispatchers.IO) {
            runCatching {
                app.submarine.net.PostQuantumCloud.importPublic(android.util.Base64.decode(cloudKey,android.util.Base64.DEFAULT))!=null
            }.getOrDefault(false)
        }
        value=cloudKey.takeIf { supported }
    }
    val postQuantum=postQuantumKey==cloudKey
    val typingBelow=deliveryState.internetMessages && deliveryState.typingStatusBelowComposer
    var remoteTyping by remember(chat) { mutableStateOf(false) }
    LaunchedEffect(chat,link?.typingUntil) {
        val remaining=(link?.typingUntil ?: 0L)-android.os.SystemClock.elapsedRealtime()
        remoteTyping=remaining>0 && peer!=null
        if(remoteTyping) {
            delay(remaining)
            remoteTyping=false
        }
    }
    val submarineApp=LocalContext.current.applicationContext as SubmarineApp
    val disk=submarineApp.disk
    val uploaded by disk.uploaded.collectAsStateWithLifecycle()
    val directInTransit by disk.directInTransit.collectAsStateWithLifecycle()
    val directLinks by submarineApp.transport.links.collectAsStateWithLifecycle()
    val yggSent by disk.yggAttachmentsSent.collectAsStateWithLifecycle()
    fun routeMarker(message:Message):MessageTransportMarker? = outgoingTransportMarker(
        deliveryState.messageRoutes[message.base.id],message.base.id in uploaded,
        message.base.id in directInTransit && directLinks[message.base.chatId]?.internetDetails?.relayed==false,message.base.id in yggSent)
    val diskInTransit by disk.diskInTransit.collectAsStateWithLifecycle()
    val attachmentProgress by disk.attachmentProgress.collectAsStateWithLifecycle()
    val attachmentScope=rememberCoroutineScope()
    fun sending(message:Message):AttachmentSending? {
        val id=message.base.id
        if(message.base.origin!=repo.identity.id || id !in deliveryState.outbox || id in uploaded) return null
        val fraction=attachmentProgress[id]
        val cancel:(()->Unit)?=if(id in directInTransit || fraction==ATTACHMENT_BYTES_SENT) null
            else ({ attachmentScope.launch { disk.cancelEvent(id) }; Unit })
        return AttachmentSending(fraction ?: if(id in directInTransit || id in diskInTransit) null else 0f,cancel)
    }
    val rawTimeline = preparedHistory?.timeline ?: remember(messages,deliveryState.callHistory,chat) { chatTimeline(messages,deliveryState.callHistory,chat) }
    val hidden=deliveryState.hiddenMessages
    val fullTimeline=remember(rawTimeline,hidden,preparedHistory) {
        if(hidden.isEmpty() || preparedHistory?.messageIds?.none { it in hidden }==true) rawTimeline
        else rawTimeline.mapNotNull { entry ->
            if(entry.call!=null || entry.messages.none { it.base.id in hidden }) entry
            else entry.messages.filterNot { it.base.id in hidden }.takeIf { it.isNotEmpty() }?.let { entry.copy(messages=it) }
        }
    }
    val scrollKey="${repo.identity.id}/chat/$chat"
    val window=rememberHistoryWindow(scrollKey,preparedHistory?.keys?.takeIf { fullTimeline===rawTimeline } ?: remember(fullTimeline) { fullTimeline.map { it.key } })
    val first=window.first.coerceAtMost((fullTimeline.size-1).coerceAtLeast(0))
    val timeline=remember(fullTimeline,first) { fullTimeline.subList(first,fullTimeline.size) }
    val receivingAttachment by remember(submarineApp,chat) {
        submarineApp.transport.receivingLargeAttachments.map { chat in it }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    val anonymous by submarineApp.pendingIncoming.anonymousTransfers.collectAsStateWithLifecycle()
    val transferActive=receivingAttachment || chat in anonymous
    val hints=rememberIncomingHints(chat).filterNot { it.id in hidden }
    val messageIds = preparedHistory?.messageIds ?: remember(messages) { messages.mapTo(hashSetOf()) { it.base.id } }
    var pendingTransfer by remember(chat) { mutableStateOf<Set<String>?>(null) }
    val receivedTransfer=remember(pendingTransfer,messages,chat) {
        pendingTransfer?.let { before ->
            messages.any { it.base.id !in before && it.base.attachment!=null && it.base.origin==chat }
        }==true
    }
    val resolvedTransfer=receivedTransfer || hints.any { it.attachment && it.id !in messageIds }
    LaunchedEffect(chat,transferActive) {
        when {
            transferActive && pendingTransfer==null -> {
                val before=messageIds
                kotlinx.coroutines.delay(700)
                pendingTransfer=before
            }
            !transferActive && pendingTransfer!=null -> {
                // The transfer may finish before the history snapshot is published.
                kotlinx.coroutines.delay(1_200)
                pendingTransfer=null
            }
        }
    }
    val incomingHints=if(pendingTransfer!=null && !resolvedTransfer) {
        hints+PendingIncoming(chat,"incoming-transfer:$chat",chat,attachment=true)
    } else hints
    val initialHints=remember(chat) { incomingHints.filter { it.confirmed || fullTimeline.any { row -> row.messages.any { m -> m.base.id==it.id } } }.map { it.id }.toSet() }
    val waitingRows=if(incomingHints.isEmpty()) emptyList() else {
        val messageIds=preparedHistory?.messageIds ?: remember(fullTimeline) {
            fullTimeline.flatMapTo(hashSetOf()) { row -> row.messages.map { it.base.id } }
        }
        remember(incomingHints,messageIds) { incomingHints.filterNot { it.id in messageIds } }
    }
    val measurements=rememberChatMeasurements(repo.identity.id,chat,deliveryState.deliveryMode,deliveryState.showEachMessageTime)
    val displayedWidths=measurements.displayed
    val fontScale=androidx.compose.ui.platform.LocalDensity.current.fontScale
    val ranges=remember(timeline,deliveryState.mergeMinuteMessages,measurements,fontScale) {
        val widths=GroupingWidth(fontScale)
        if(deliveryState.mergeMinuteMessages) MinuteLayoutIndex(timeline,measurements,key={ it.key },author={ entry ->
            entry.messages.firstOrNull()?.base?.origin?.takeIf {
                entry.messages.none { it.deleted || it.edited || it.reactions.isNotEmpty() || it.base.attachment?.isVideoCircle==true || radiogramText(it.text)!=null }
            }
        },time={ it.timestamp },forwarded={ it.messages.firstOrNull()?.base?.forwarded==true },groupingWidth={ entry ->
            val message=entry.messages.firstOrNull()
            widths.of(message?.text.orEmpty(),message?.base?.attachment!=null)
        }) else null
    }
    var lastBounds by remember(chat,timeline.lastOrNull()?.key) { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val appended=rememberAppendedTail(chat,timeline,waitingRows) { it.key }
    val circleBubbleVisits=remember(chat) { mutableSetOf<String>() }
    fun seamAt(index:Int):Boolean=ranges?.get(index)?.let { index>it.rows.first }==true
                
    val queuedCount=remember(chat,deliveryState.events,deliveryState.outbox,uploaded) {
        if(deliveryState.outbox.isEmpty()) 0 else deliveryState.events.count {
            it.chatId==chat && it.kind==Kind.MESSAGE && it.id in deliveryState.outbox && it.id !in uploaded
        }
    }
    BackHandler(selected.isNotEmpty()) { clearSelection() }
    var historyMenu by remember { mutableStateOf(false) }
    var alertMenu by remember(chat) { mutableStateOf(false) }
    var historySearch by remember(chat) { mutableStateOf(false) }
    var sharingContact by remember(chat) { mutableStateOf(false) }
    val scrolledBackdrop=sharedHistoryBackdrop ?: rememberScrolledBackdrop()
    if(sharingContact) ChooseContactToShare(deliveryState.peers.filter { it.id!=chat && it.diskUrl.isNotEmpty() },
        {sharingContact=false},scrolledBackdrop) { repo.shareContact(chat,it) }
    val chatScope = rememberCoroutineScope()
    if(alertMenu) ConversationAlertDialog(deliveryState.conversationAlerts[chat] ?: ConversationAlert(),
        close={alertMenu=false},change={ update -> chatScope.launch { repo.conversationAlert(chat,update) } })
    var aliasDraft by rememberSaveable(chat) { mutableStateOf<String?>(null) }
    var aliasError by remember(chat) { mutableStateOf<String?>(null) }
    if(peer!=null && aliasDraft!=null) FrostedAlertDialog(onDismissRequest={aliasDraft=null},title={Text(stringResource(LocalizedStrings.ui_rename_the_contact))},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(aliasDraft.orEmpty(),{aliasDraft=it.take(64); aliasError=null},label={Text(stringResource(LocalizedStrings.ui_the_name_on_this_device))},placeholder={Text(peer.name)},singleLine=true)
            Text(stringResource(LocalizedStrings.ui_leave_the_field_blank_to_use_the),style=MaterialTheme.typography.bodySmall)
            aliasError?.let {Text(it,color=MaterialTheme.colorScheme.error)}
        }
    },confirmButton={Button(onClick={val name=aliasDraft.orEmpty(); chatScope.launch {
        try { repo.renamePeer(peer.id,name); aliasDraft=null } catch(e:CancellationException) {throw e} catch(e:Exception) {aliasError=e.localizedMessage ?: "Не удалось сохранить имя"}
    }}) {Text(stringResource(LocalizedStrings.ui_save))}},dismissButton={FilledTonalButton(onClick={aliasDraft=null}) {Text(stringResource(LocalizedStrings.ui_cancellation))}})
    var recordingVoice by remember(chat) { mutableStateOf(false) }
     var recordingCircle by remember(chat) { mutableStateOf(false) }
    val position = rememberChatScrollPosition(scrollKey, remember(timeline) { timeline.map { it.key } },timeline.size+waitingRows.size)
    val list = position.list
    val sendViewport=rememberSendViewport(list,busy)
    LoadOlderHistory(window,list)
    val mediaWork=rememberHistoryMediaWork(list,deliveryState.scrollMediaMode)
    val overlap=conversationPanelOverlap(deliveryState.conversationWallpaper.isNotEmpty() && deliveryState.conversationPanelOpacity<1f)
    val bottomOverlap=composerHistoryOverlap(overlap)
    val headerEdge=remember(chat) { ConversationHeaderEdge() }
    val floating=deliveryState.conversationChrome==ConversationChrome.FLOATING
    val topOverlap=conversationHeaderOverlap(overlap,floating,headerEdge)
    val bubbleShadeEdge=headerEdge.takeIf { overlap>=52.dp }
    val obscuredTop=with(LocalDensity.current) { topOverlap.roundToPx() }
    val obscuredBottom=with(LocalDensity.current) { bottomOverlap.roundToPx() }
    val pins=remember(chat) { PinBrowser() }
    val marks=deliveryState.chatPins[chat].orEmpty()
    val favoriteIds=deliveryState.chatFavorites[chat].orEmpty()
    val (pinnedRows,favoriteRows)=remember(fullTimeline,marks,favoriteIds) {
        val pinned=mutableListOf<PinnedRow>()
        val favorites=mutableListOf<PinnedRow>()
        val orders=favoriteIds.withIndex().associate { it.value to it.index.toLong() }
        if(marks.isNotEmpty() || orders.isNotEmpty()) fullTimeline.forEachIndexed { index,entry ->
            for(message in entry.messages) {
                val id=message.base.id
                if(message.deleted) continue
                fun row(order:Long)=PinnedRow(id,index,pinExcerpt(message.text,message.base.attachment),message.base.timestamp,order)
                marks[id]?.takeIf { it.active }?.let { pinned.add(row(it.order)) }
                orders[id]?.let { favorites.add(row(it)) }
            }
        }
        pinned to favorites
    }
    LaunchedEffect(showContactMarks,pinnedRows,favoriteRows) {
        val bookmarks=showContactMarks ?: return@LaunchedEffect
        if((if(bookmarks) favoriteRows else pinnedRows).isNotEmpty()) {
            pins.choose(bookmarks)
            pins.listing=true
        }
        onContactMarksShown()
    }
    val navigationRows=if(pins.favorites) favoriteRows else pinnedRows
    val readLifecycle=LocalLifecycleOwner.current.lifecycle
    val windowFocused=androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val currentTimeline by rememberUpdatedState(remember(timeline) { timeline.associateBy { it.key } })
    val currentSeen by rememberUpdatedState(deliveryState.seen)
    val pendingReactions=deliveryState.unreadReactions[chat].orEmpty()
    val reactionTargets=remember(pendingReactions,fullTimeline) {
        buildMap {
            if(pendingReactions.isNotEmpty()) {
                val wanted=pendingReactions.mapTo(hashSetOf()) { it.message }
                fullTimeline.forEachIndexed { index,row -> row.messages.forEach { message ->
                    val base=message.base
                    if(!message.deleted && base.origin==repo.identity.id && base.messageId in wanted)
                        put(base.messageId,base.id to index)
                } }
            }
        }
    }
    val showJumpButtons=!pins.listing && selected.isEmpty()
    val canReadHistory=readingVisible && showJumpButtons
    val newReactions=offscreenReactions(repo,chat,list,pendingReactions.filter { it.message in reactionTargets },
        canReadHistory,topOverlap,bottomOverlap) { key ->
        currentTimeline[key]?.messages.orEmpty().map { it.base.messageId }
    }
    val delayedAttachments=rememberDelayedAttachments(chat,canReadHistory,
        isPresent={ id -> messages.any { it.base.id==id && !it.deleted } },
        visibleIds={ list.layoutInfo.visibleItemsInfo.flatMap { item -> timeline.getOrNull(item.index)?.messages.orEmpty().map { it.base.id } }.toSet() })
    val jumpInset=historyJumpInset(!pins.listing,newReactions.size,delayedAttachments.size)
    LaunchedEffect(chat,peer?.id,readingVisible,windowFocused,readLifecycle,list,pins.listing,obscuredTop,obscuredBottom) {
        if(peer==null || !readingVisible || !windowFocused || pins.listing) return@LaunchedEffect
        readLifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                val layout=list.layoutInfo
                if(list.isScrollInProgress) emptySet() else layout.visibleItemsInfo.asSequence()
                    .filter { item -> item.size>0 && item.offset<layout.viewportEndOffset-obscuredBottom &&
                        item.offset+item.size>layout.viewportStartOffset+obscuredTop }
                    .flatMap { item -> currentTimeline[item.key]?.messages.orEmpty().asSequence() }
                    .filter { !it.deleted && it.base.origin==chat && it.base.id !in currentSeen }
                    .map { it.base.id }.toSet()
            }.distinctUntilChanged().collect { ids ->
                if(ids.isNotEmpty()) {
                    try { withContext(NonCancellable) { repo.read(chat,ids) } }
                    catch(e:CancellationException) { throw e }
                    catch(e:Exception) { android.util.Log.w("Submarine","Cannot mark visible messages as read",e) }
                }
            }
        }
    }
    val visibleRows=rememberVisibleHistoryRows(list)
    val circleIds=remember(timeline) {
        timeline.mapNotNull { entry ->
            entry.messages.singleOrNull()?.takeIf { !it.deleted && it.base.attachment?.isVideoCircle==true }?.base?.id
        }.toSet()
    }
    var followingLatest by remember(chat) { mutableStateOf(position.openedAtEnd) }
    var expandingRadio by remember(chat) { mutableStateOf<String?>(null) }
    val circleScrollSelection=remember(list) { CircleScrollSelection() }
    val autoplayCircle=rememberCircleAutoplay(list,circleIds,
        timeline.lastOrNull()?.key?.takeIf { followingLatest && it in circleIds },recordingCircle,circleScrollSelection)
    var autoScrolling by remember(chat) { mutableStateOf(false) }
    var pendingNew by remember(chat) { mutableStateOf<Set<String>>(emptySet()) }
    var previousIds by remember(chat) { mutableStateOf<Set<String>>(messageIds) }
    var scrollRequest by remember(chat) { mutableIntStateOf(0) }
    var checkedOpeningUnread by remember(chat) { mutableStateOf(false) }
    LaunchedEffect(chat,list,readingVisible,windowFocused,attachmentJump) {
        if(checkedOpeningUnread || !readingVisible || !windowFocused || peer==null) return@LaunchedEffect
        if(attachmentJump!=null || fullTimeline.isEmpty()) {
            checkedOpeningUnread=true
            return@LaunchedEffect
        }
        val index=(fullTimeline as? TimelinePages)?.firstUnread(chat,currentSeen) ?: fullTimeline.indexOfFirst { entry -> entry.messages.any {
            !it.deleted && it.base.origin==chat && it.base.id !in currentSeen
        } }
        if(index<0) {
            checkedOpeningUnread=true
            return@LaunchedEffect
        }
        val layout=snapshotFlow { list.layoutInfo.takeIf { it.visibleItemsInfo.isNotEmpty() && !list.isScrollInProgress } }
            .filterNotNull().first()
        checkedOpeningUnread=true
        val key=fullTimeline[index].key
        if(layout.visibleItemsInfo.any { item -> item.key==key && item.size>0 &&
                item.offset<layout.viewportEndOffset-obscuredBottom && item.offset+item.size>layout.viewportStartOffset+obscuredTop }) return@LaunchedEffect
        autoScrolling=true
        followingLatest=false
        try { window.jump(list,index,fullTimeline.size,shortAnimation=true) }
        finally {
            autoScrolling=false
            followingLatest=!list.canScrollForward
        }
    }
    LaunchedEffect(list) {
        var wasScrolling=false
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling,canForward) ->
            if((scrolling || wasScrolling) && !autoScrolling) {
                followingLatest = !canForward
                if(followingLatest) pendingNew = emptySet()
            }
            wasScrolling=scrolling && !autoScrolling
        }
    }
    LaunchedEffect(messageIds) {
        if(messageIds===previousIds) return@LaunchedEffect
        val added = if(messages is MessagePages) messages.bases.filter { it.id !in previousIds }
            else messages.mapNotNull { it.base.takeIf { event -> event.id !in previousIds } }
        previousIds = messageIds
        pendingNew = pendingNew.intersect(messageIds)
        if(added.isNotEmpty()) {
            if(added.any { it.origin == repo.identity.id }) {
                if(!sendViewport.finish()) return@LaunchedEffect
                pins.close()
                expandingRadio=null
                val wasFollowing=followingLatest
                followingLatest=true
                pendingNew=emptySet()
                if(!wasFollowing) scrollRequest++
            } else if(followingLatest) pendingNew=emptySet()
            else pendingNew=pendingNew+added.map { it.id }
        }
    }
    // Status text and decoded previews can change item heights after the first scroll.
    // Keep the end anchored only while the user is following the latest messages.
    val tailIndex=timeline.size+waitingRows.size
    LaunchedEffect(list,scrollRequest,tailIndex) {
        val request=scrollRequest
        if(request==0) return@LaunchedEffect
        autoScrolling=true
        try {
            list.scrollToSentTail(tailIndex)
            followingLatest=true
            if(scrollRequest==request) scrollRequest=0
        } finally { autoScrolling=false }
    }
    LaunchedEffect(list,timeline.size,waitingRows.size) {
        list.followGrowingTail(timeline.size+waitingRows.size) { !autoScrolling && followingLatest && pins.selected==null && !pins.listing }
    }
    val probing by remember(disk,chat) {
        disk.directProbing.map { chat in it }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    val connecting=link?.connecting==true || (deliveryState.internetMessages && probing && link?.connected!=true)
    fun revealReply(reference:ReplyReference) {
        val index=fullTimeline.indexOfFirst { entry -> entry.messages.any { it.base.messageId==reference.messageId && it.base.origin==reference.author } }
        if(index<0) return
        val original=fullTimeline[index].messages.first { it.base.messageId==reference.messageId && it.base.origin==reference.author }
        pins.reveal(original.base.id,index)
    }
    LaunchedEffect(attachmentJump,fullTimeline) {
        val target=attachmentJump ?: return@LaunchedEffect
        val index=fullTimeline.indexOfFirst { row -> row.messages.any { it.base.id==target && !it.deleted } }
        if(index>=0) {
            pins.reveal(target,index)
            onAttachmentJump()
        }
    }
    PinJumpEffect(pins,navigationRows,list,jump={ window.jump(list,it,fullTimeline.size) }) { followingLatest=false }
    if (historySearch) {
        val searchRows = remember(messages) { messages.filterNot { it.deleted }.map {
            HistorySearchRow(it.base.id, it.text, it.base.attachment?.name.orEmpty(), it.base.timestamp)
        } }
        MessageHistorySearch(searchRows, onClose = { historySearch = false },backdrop=scrolledBackdrop) { id ->
            val index = fullTimeline.indexOfFirst { entry -> entry.messages.any { it.base.id == id } }
            if (index >= 0) {
                followingLatest = false
                chatScope.launch { window.jump(list,index,fullTimeline.size) }
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.zIndex(1f)) {
        val opacity=if(deliveryState.conversationWallpaper.isNotEmpty()) deliveryState.conversationPanelOpacity else 1f
        val background=if(floating) Modifier else Modifier.glassConversationPanel(GlassPanelEdge.BOTTOM,scrolledBackdrop,
            boundaryShade=overlap>0.dp).background(conversationPanelColor(opacity))
        Row(Modifier.fillMaxWidth().then(if(floating) Modifier.padding(top=statusInset) else Modifier)
            .measureConversationHeader(headerEdge).then(background)
            .padding(top=if(floating) 0.dp else statusInset).padding(8.dp)
            .then(if(floating) Modifier.height(IntrinsicSize.Min) else Modifier),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            ConversationBackBadge(otherUnread,deliveryState.redUnreadBadges) {
                ConversationHeaderPart(floating,scrolledBackdrop,opacity,circle=true) {
                    IconButton(onClick = { if(!pins.back()) back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack,stringResource(LocalizedStrings.ui_get_back)) }
                }
            }
            val identityPanel=Modifier.weight(1f).then(if(floating) Modifier.heightIn(min=48.dp) else Modifier)
            ConversationHeaderPart(floating,scrolledBackdrop,opacity,identityPanel,spacing=8.dp) {
            Box(Modifier.padding(start=if(floating) 4.dp else 0.dp)) {
            val directLink=link.confirmedDirect()
            Avatar(peer?.displayName ?: stringResource(LocalizedStrings.chat_list_saved_messages),peer==null,peer?.avatar.orEmpty(),
                size=if(floating) 40.dp else 50.dp,actor=peer?.id,previewEnabled=true,
                directLink=directLink)
            if(peer!=null) AvatarConnectionRing(!directLink && !deliveryState.showTransportNotices && connecting,
                hasActivityDot=LocalActivityTimes.current!=null || directLink)
            }
            Box(Modifier.weight(1f),contentAlignment=Alignment.CenterStart) {
            Column(Modifier.fillMaxWidth().padding(end=if(postQuantum) 20.dp else 0.dp)
                .clip(RoundedCornerShape(16.dp)).clickable(onClick=info).padding(horizontal=4.dp)) {
                ChatHeaderName(peer?.displayName ?: stringResource(LocalizedStrings.chat_list_saved_messages),Modifier.nickShimmer(peer?.id),
                    color=nickColor(peer?.id),alert=deliveryState.conversationAlerts[chat],compact=floating)
                val diskContact=peer?.diskUrl?.isNotEmpty()==true
                val publishedStatus=peer?.let {
                    val now=macroClock(deliveryState.macroProfiles[it.id]?.text?.isNotEmpty()==true)
                    macroStatusLabel(deliveryState.peerMacroStatus(it,now))
                }.orEmpty()
                val presence=contactPresenceLabel(peer?.id?.let { deliveryState.contactPresence[it] }.takeIf { deliveryState.showActivity })
                val subtitle=when {
                    peer==null -> stringResource(LocalizedStrings.device_only)
                    publishedStatus.isNotBlank() -> publishedStatus
                    presence.isNotBlank() -> presence
                    diskContact -> ""
                    else -> stringResource(LocalizedStrings.chat_waiting_connection)
                }
                androidx.compose.animation.Crossfade(subtitle to (remoteTyping && !typingBelow),label="groupOrProfileStatus") { (value,typing) ->
                    if(typing) DirectTypingIndicator(compact=floating)
                    else ContactSubtitle(value.ifEmpty { "\u00a0" },compact=floating,fadeOverflow=postQuantum)
                }
            }
            if(postQuantum) {
                var showEncryption by remember(chat) { mutableStateOf(false) }
                Box(Modifier.align(Alignment.CenterEnd)) {
                    IconButton(onClick={showEncryption=true},modifier=Modifier.size(40.dp)) {
                        Icon(Icons.Outlined.VerifiedUser,stringResource(R.string.chat_pq_encryption),
                            modifier=Modifier.size(20.dp),tint=MaterialTheme.colorScheme.primary)
                    }
                    FrostedDropdownMenu(showEncryption,{showEncryption=false},scrolledBackdrop=scrolledBackdrop,
                        allowStandardBlur=true) {
                        Text(stringResource(R.string.chat_pq_explanation),Modifier.widthIn(max=260.dp).padding(14.dp),
                            style=MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            }
            }
            ConversationHeaderPart(floating,scrolledBackdrop,opacity,spacing=if(floating) 0.dp else 8.dp) {
            val shortcutsScroll=rememberChatShortcutScroll("${repo.identity.id}/$chat")
            Row(Modifier.widthIn(max=96.dp).horizontalEdgeFade(shortcutsScroll).horizontalScroll(shortcutsScroll)) {
                orderedShortcuts(deliveryState.shortcutOrder).forEach { shortcut -> key(shortcut) {
                    when(shortcut) {
                        ChatShortcut.CALL -> if(peer!=null && deliveryState.callsEnabled) IconButton(onClick=call) { Icon(Icons.Outlined.Call,stringResource(LocalizedStrings.ui_call)) }
                        ChatShortcut.VIDEO -> if(peer!=null && deliveryState.callsEnabled && deliveryState.experimentalVideo && deliveryState.videoShortcut)
                            IconButton(onClick=videoCall) { Icon(Icons.Outlined.Videocam,stringResource(LocalizedStrings.ui_video_challenge)) }
                        ChatShortcut.PIN -> PinButtonsVisibility(deliveryState.pinShortcut && pinnedRows.isNotEmpty()) { LatestPinButton(pinnedRows,pins) }
                        ChatShortcut.FAVORITES -> PinButtonsVisibility(deliveryState.favoriteShortcut && favoriteRows.isNotEmpty()) { LatestPinButton(favoriteRows,pins,favorites=true) }
                        ChatShortcut.ATTACH -> if(deliveryState.attachmentShortcut) IconButton(enabled=!busy && !recordingVoice,onClick=attach) { Icon(Icons.Outlined.AttachFile,stringResource(LocalizedStrings.ui_attach_the_file)) }
                    }
                    Unit
                } }
            }
            Box {
                IconButton(onClick = { historyMenu = true }, modifier = Modifier.width(44.dp)) { Icon(Icons.Outlined.MoreVert,stringResource(LocalizedStrings.ui_dialogue_menu)) }
                FrostedDropdownMenu(expanded = historyMenu,onDismissRequest = { historyMenu = false },
                    scrolledBackdrop=scrolledBackdrop,fadeScrollEdges=true) {
                    if(peer!=null) DropdownMenuItem(text={ Text(stringResource(LocalizedStrings.conversation_notifications)) },
                        leadingIcon={ Icon(Icons.Outlined.Notifications,null) },onClick={ historyMenu=false; alertMenu=true })
                    DropdownMenuItem(text = { Text(stringResource(LocalizedStrings.ui_search_messages)) }, leadingIcon = { Icon(Icons.Outlined.Search,null) }, onClick = { historyMenu = false; historySearch = true })
                    if(peer!=null) DropdownMenuItem(text={Text(stringResource(LocalizedStrings.ui_share_the_contact))},leadingIcon={Icon(Icons.Outlined.PersonAdd,null)},onClick={historyMenu=false;sharingContact=true})
                    if(pinnedRows.isNotEmpty()) DropdownMenuItem(text={Text(stringResource(LocalizedStrings.ui_fixtures))},leadingIcon={Icon(Icons.Outlined.PushPin,null)},onClick={historyMenu=false;pins.choose(false);pins.listing=true})
                    if(favoriteRows.isNotEmpty()) DropdownMenuItem(text={Text(stringResource(LocalizedStrings.ui_favorites))},leadingIcon={Icon(Icons.Outlined.Star,null)},onClick={historyMenu=false;pins.choose(true);pins.listing=true})
                    if(manualRead) DropdownMenuItem(text = { Text(stringResource(LocalizedStrings.ui_report_the_reading_2)) },leadingIcon = { Icon(Icons.Outlined.DoneAll,null) },onClick = { historyMenu = false; reportRead() })
                    DropdownMenuItem(text = { Text(stringResource(LocalizedStrings.ui_history_exports)) },onClick = { historyMenu = false; exportHistory() },leadingIcon = { Icon(Icons.Outlined.SaveAlt,null) })
                    DropdownMenuItem(text = { Text(stringResource(LocalizedStrings.ui_clear_history)) },onClick = { historyMenu = false; clearHistory() },leadingIcon = { Icon(Icons.Outlined.DeleteOutline,null) })
                    if(peer != null) DropdownMenuItem(text = { Text(stringResource(LocalizedStrings.ui_contact_information)) },leadingIcon = { Icon(Icons.Outlined.PersonOutline,null) },onClick = { historyMenu = false; info() })
                    if(peer != null) DropdownMenuItem(text = { Text(stringResource(LocalizedStrings.ui_rename_the_contact)) },leadingIcon={ Icon(Icons.Outlined.Edit,null) },onClick={historyMenu=false; aliasError=null; aliasDraft=peer.localName.ifBlank { peer.name }})
                    if(peer != null) DropdownMenuItem(text = { Text(stringResource(LocalizedStrings.ui_remove_contact),color = MaterialTheme.colorScheme.error) },leadingIcon = { Icon(Icons.Outlined.PersonRemove,null,tint = MaterialTheme.colorScheme.error) },onClick = { historyMenu = false; removeContact() })
                }
            }
            }
        }
        
        HolidayGarland(deliveryState.holiday,Modifier.align(Alignment.TopCenter).padding(top=statusInset))
        }
        PinNavigation(pins,navigationRows,scrolledBackdrop=scrolledBackdrop)
        VpnNoticePane(chat,peer!=null,Modifier.weight(1f).fillMaxWidth()) {
        val showEmptyHistory=fullTimeline.isEmpty() && incomingHints.isEmpty()
        if(peer!=null && showEmptyHistory) {
            val explanation=when {
                postQuantum -> R.string.chat_pq_explanation
                cloudKey.isNotEmpty() -> R.string.chat_encryption_cloud
                else -> R.string.chat_encryption_tls
            }
            EmptyHistorySurface(Modifier.align(Alignment.Center).padding(horizontal=20.dp,vertical=8.dp)
                .widthIn(max=340.dp)) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                    horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Outlined.Lock,null,tint=MaterialTheme.colorScheme.primary)
                    Text(stringResource(R.string.chat_encryption_title),style=MaterialTheme.typography.titleSmall,
                        textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                    Text(stringResource(explanation),style=MaterialTheme.typography.bodySmall,
                        textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                    if(peer.diskUrl.isNotBlank() && (deliveryState.contactPresence[peer.id] ?: 0L)<=0L) {
                        Text("Если собеседник ещё не импортировал ваше приглашение, ожидаем ответного обмена.",
                            style=MaterialTheme.typography.bodySmall,textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
            }
        }
        val replyMotion=remember(chat) { ReplySwipeMotion(historyManaged=true) }
        val historyOverscroll=rememberBackdropOverscroll(scrolledBackdrop)
        val joinedBackdrop=rememberJoinedMessageBackdrop(ranges!=null)
        CompositionLocalProvider(LocalPauseAttachmentAnimations provides recordingCircle,LocalHistoryMediaWork provides mediaWork,
            LocalCircleScrollSelection provides circleScrollSelection,LocalJoinedMessageBackdrop provides joinedBackdrop) {
         LazyColumn(Modifier.fillMaxSize().underlapScrollPanels(overlap,topOverlap=topOverlap,bottomOverlap=bottomOverlap).placeBackdropOverscroll(historyOverscroll).recordJoinedMessageBackdrop(joinedBackdrop).captureScrolledBackdrop(scrolledBackdrop)
            .trackCircleScrollSelection(circleScrollSelection).revealMeasuredHistory(list).followComposer(list,tailIndex,sendViewport).replySwipeHistory(replyMotion)
            .scrollDecoration(list,transparentEdges=deliveryState.conversationWallpaper.isNotEmpty(),
                topFade=topOverlap,bottomFade=bottomOverlap.takeIf { it>0.dp } ?: 22.dp,
                topFadePlateau=0f,bottomFadePlateau=if(bottomOverlap>0.dp) 0f else .44f,smoothBottom=true),
            state=list,overscrollEffect=historyOverscroll,contentPadding=PaddingValues(
                start=16.dp,end=16.dp,top=16.dp+topOverlap,bottom=16.dp+bottomOverlap+jumpInset)) {
            itemsIndexed(timeline,key = { _,entry -> entry.key },contentType={ _,entry ->
                when {
                    entry.messages.firstOrNull()?.base?.albumId?.isNotEmpty()==true -> "album"
                    incomingHints.any { it.id==entry.key } -> PENDING_INCOMING_ROW
                    entry.call!=null -> "call"
                    entry.messages.size>1 -> "album"
                    else -> entry.messages.firstOrNull()?.base?.attachment?.mime ?: "text"
                }
            }) { index,entry ->
                val rowVisible by remember(index,visibleRows) { derivedStateOf(structuralEqualityPolicy()) { index in visibleRows.value } }
                val joinAbove=seamAt(index)
                val tightTop=joinAbove && !deliveryState.showEachMessageTime
                val joinBelow=seamAt(index+1)
                val tightBottom=joinBelow && !deliveryState.showEachMessageTime
                val gap by androidx.compose.animation.core.animateDpAsState(if(index==0 || joinAbove) 0.dp else 12.dp,tween(220),label="Message spacing")
                val hint=rememberRowHandoff(entry.key,entry.key,incomingHints,initialHints)
                IncomingBubbleHandoff(hint) {
                val reveal=if(hint==null) Modifier.expandNewRow(entry.key,appended) else Modifier
                Column(Modifier.fillMaxWidth().then(reveal).padding(top=gap)) {
                if(entry.call != null) CallHistoryBubble(entry.call)
                else {
                val group = entry.messages
                val author=group.first().base.origin
                val layout=ranges?.get(index)
                val run=layout?.rows
                val joinedBubble=run?.let { JoinedBubble(timeline[it.first].key,entry.key) }
                val runWidth=layout?.width ?: 0
                val mine=author==repo.identity.id
                fun neighbourWidth(i:Int)=timeline.getOrNull(i)?.takeIf { it.messages.firstOrNull()?.base?.let { base -> base.origin==author && base.forwarded==group.first().base.forwarded }==true }?.let { displayedWidths[it.key] }
                val bubbleShape=messageBubbleShape(deliveryState.bubbleStyle,mine,displayedWidths[entry.key],
                    neighbourWidth(index-1),neighbourWidth(index+1),
                    outgoingCallBelow=timeline.getOrNull(index+1)?.call?.incoming==false,joinAbove=joinAbove,joinBelow=joinBelow)
                val measure=Modifier.dancerTarget(entry.key).then(if(index==timeline.lastIndex && (SharedAudio.fileId!=null || LocalPlayerObstacles.current?.videoOpen==true)) Modifier.onGloballyPositioned { lastBounds=it.boundsInWindow() } else Modifier).onSizeChanged {
                    measurements.displayed[entry.key]=it.width
                    if(run==null && group.size>1) measurements.natural[entry.key]=it.width
                }.trackVideoAnchor(group.filter { it.base.attachment?.let { file -> file.mime.startsWith("video/") && !file.isVideoCircle }==true }
                    .map { it.base.id },mine)
                val record:((Int)->Unit)?=if(run!=null || group.size==1) { width -> measurements.natural[entry.key]=width } else null
                if(group.size > 1) AlbumBubble(repo,group,rowVisible,menu,open,toggle,save,selected,uploaded,deliveryState.deliveryMode,bubbleShape,measure,runWidth,record,showTimes=!tightBottom,lastTimeOnly=tightTop,highlight=pins.highlight,commonDelivery=if(mine) slowestDelivery(group.asSequence(),repo.identity.id,uploaded,directInTransit,diskInTransit) else null,deliveryFor={ photo -> if(mine) deliveryLabel(photo,repo.identity.id,uploaded,directInTransit,diskInTransit) else null },joinAbove=joinAbove,joinBelow=joinBelow,joinedBubble=joinedBubble,headerEdge=bubbleShadeEdge,sendingFor=::sending,bubbleTint=if(mine) deliveryState.outgoingBubbleTint else deliveryState.incomingBubbleTint,swipeReply=swipeReply.takeIf { selected.isEmpty() && !editing },replyMotion=replyMotion,replyRun=run?.let { timeline[it.first].key },
                    header={ group.firstNotNullOfOrNull { it.base.replyTo }?.let { reference ->
                        val original=messages.find { it.base.messageId==reference.messageId && it.base.origin==reference.author && it.base.id !in hidden }
                        PersonalQuotedMessage(repo,reference,original,if(reference.author==repo.identity.id) "Вы" else peer?.displayName ?: stringResource(LocalizedStrings.chat_other_person),rowVisible) { revealReply(reference) }
                    } },showTransport=deliveryState.showDirectDeliveryIndicator,transportFor=if(deliveryState.showDirectDeliveryIndicator && mine) { photo ->
                        routeMarker(photo)
                    } else null)
                else {
                val message = group.single()
                val zoom=LocalMessageZoom.current
                val hold:()->Unit={
                    if(zoom!=null && selected.isEmpty()) { zoom.focused=message.base.id; menu(message) }
                    else toggle(message)
                }
                val bareCircle=!message.deleted && message.base.attachment?.isVideoCircle==true
                val messageIndication=if(bareCircle) null else LocalIndication.current
                Row(Modifier.fillMaxWidth().clip(bubbleShape).combinedClickable(interactionSource=null,indication=messageIndication,
                    onClick={if(selected.isNotEmpty()) toggle(message) else menu(message)},onLongClick=hold),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = if(mine) Arrangement.End else Arrangement.Start) {
                    val base=when {
                        message.base.forwarded && !message.deleted -> forwardedBackground()
                        mine -> MaterialTheme.colorScheme.secondaryContainer
                        else -> MaterialTheme.colorScheme.surfaceContainer
                    }
                    val messageColor=messageBubbleColor(base,if(mine) deliveryState.outgoingBubbleTint else deliveryState.incomingBubbleTint)
                    val bubbleBackdrop=if(bareCircle) Modifier else Modifier.messageHeaderShade(bubbleShadeEdge,bubbleShape).messageBackdrop(bubbleShape,joinAbove,joinBelow,joinedBubble)
                    CompositionLocalProvider(LocalMessageSurface provides messageColor, LocalBubbleTint provides (if(mine) deliveryState.outgoingBubbleTint else deliveryState.incomingBubbleTint)) {
                    MessageReactionLayout(mine,if(message.deleted || message.reactions.isEmpty()) null else { { ReactionList(message.reactions,{ if(it==repo.identity.id) "Вы" else peer?.displayName.orEmpty() },photo={ id -> if(id==repo.identity.id) repo.state.value.avatar else repo.state.value.peers.find {it.id==id}?.avatar.orEmpty() },visible=rowVisible) { emoji -> chatScope.launch { repo.react(message,emoji) } } } },inline=bareCircle) { inlineReactions ->
                    Surface(shape = bubbleShape,border = if(message.base.id in selected) BorderStroke(1.5.dp,MaterialTheme.colorScheme.primary) else null,color=if(bareCircle) androidx.compose.ui.graphics.Color.Transparent else messageTint(if(message.base.id in selected) MaterialTheme.colorScheme.primaryContainer else messageColor),modifier = measure.widthIn(max = 290.dp).replySwipe(mine,swipeReply?.takeIf { selected.isEmpty() && !editing && !message.deleted }?.let { reply -> { reply(message) } },replyMotion,run?.let { timeline[it.first].key }).then(bubbleBackdrop).clip(bubbleShape).flashPin(pins.highlight==message.base.id).combinedClickable(
                        interactionSource=null,indication=messageIndication,onClick = { if(selected.isNotEmpty()) toggle(message) else menu(message) },onLongClick = hold).menuCard(message.base.id)) {
                        val gifMessage = !message.deleted && message.base.attachment?.isGif==true
                        val radio=radiogramText(message.text).takeUnless { message.deleted }
                        MessageBubbleContent(
                            modifier=Modifier.padding(top=androidx.compose.animation.core.animateDpAsState(if(tightTop) 1.dp else 8.dp,tween(220),label="bubbleTop").value,bottom=androidx.compose.animation.core.animateDpAsState(if(tightBottom) 1.dp else if(gifMessage) 4.dp else 8.dp,tween(220),label="bubbleBottom").value),
                            floatingMetadata=bareCircle,reactionsBelowMedia=!message.deleted && (message.base.attachment!=null || message.base.replyTo!=null || groupInvitationPreview(message.text)!=null || app.submarine.net.firstWebLink(message.text)!=null),showFooterTime=!tightBottom,
                            animateHeight=radio==null,
                            runWidth=runWidth,naturalWidth=record,
                            spacing=if(gifMessage) 3.dp else 4.dp,
                            mine=mine,edited=message.edited && !message.deleted,
                            timestamp=remember(message.base.timestamp,androidx.compose.ui.platform.LocalConfiguration.current) { SimpleDateFormat("HH:mm",Locale.getDefault()).format(Date(message.base.timestamp)) },
                            delivery=if(mine) deliveryLabel(message,repo.identity.id,uploaded,directInTransit,diskInTransit) else null,
                            transportHistory=if(mine && !tightBottom && !deliveryState.showEachMessageTime && run!=null && deliveryState.showDirectDeliveryIndicator)
                                confirmedRunRoutes(listOfNotNull(routeMarker(message))) {
                                    run.flatMap { timeline[it].messages }.mapNotNull(::routeMarker)
                                } else emptyList(),
                            transport=routeMarker(message)
                                .takeIf { deliveryState.showDirectDeliveryIndicator && mine && !message.deleted },
                            showTransport=deliveryState.showDirectDeliveryIndicator,
                            saveGif=null,
                            reactions=inlineReactions,
                            mode=deliveryState.deliveryMode
                        ) {
                            if(message.deleted) Text(stringResource(LocalizedStrings.ui_message_deleted),color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else {
                                if(message.base.albumId.isNotEmpty()) Text(stringResource(LocalizedStrings.ui_album),style = MaterialTheme.typography.labelSmall,color = MaterialTheme.colorScheme.primary)
                                if(message.base.forwarded) ForwardedLabel()
                                if(message.base.replyTo != null) {
                                    val reference = message.base.replyTo
                                    val original=messages.find { it.base.messageId==reference.messageId && it.base.origin==reference.author && it.base.id !in hidden }
                                    PersonalQuotedMessage(repo,reference,original,if(reference.author==repo.identity.id) "Вы" else peer?.displayName ?: stringResource(LocalizedStrings.chat_other_person),rowVisible) { revealReply(reference) }
                                } else if(message.base.quote.isNotEmpty()) Surface(color = MaterialTheme.colorScheme.surfaceVariant,shape = RoundedCornerShape(14.dp)) { Text(message.base.quote,Modifier.padding(10.dp),maxLines = 3,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.bodySmall) }
                                message.base.attachment?.takeUnless { it.mime==app.submarine.net.LINK_PREVIEW_MIME }?.let { file ->
                                    AttachmentWithSending(file,sending(message)) {
                                        AttachmentPreview(repo,message.base.origin,file,messageId=message.base.id,visible = rowVisible,onLongPress = hold,selecting = selected.isNotEmpty(),save = { save(message) },circleBubbleVisits=circleBubbleVisits,circleAutoplay=autoplayCircle==entry.key) { if(selected.isNotEmpty()) toggle(message) else open(message) }
                                    }
                                }
                                val invitePreview=groupInvitationPreview(message.text)
                                val invitation=invitePreview?.let { preview -> deliveryState.groups.find { it.id==preview.id && it.admin==message.base.origin } }
                                if(invitePreview!=null) GroupInvitationCard(invitation?.title ?: invitePreview.title,
                                    canOpen=invitation!=null && !invitation.closed,waiting=invitation==null && !mine) {
                                    openGroup(invitePreview.id)
                                }
                                if(invitePreview==null && message.text.isNotEmpty()) {
                                    if(radio!=null) RadiogramCard(repo.identity.id,message.base.id,radio,backdrop=scrolledBackdrop,
                                        onFirstPlayback={
                                            expandingRadio=message.base.id
                                            followingLatest=false
                                        },onTranscriptGrowth={ growth ->
                                            if(expandingRadio==message.base.id && !autoScrolling && !list.isScrollInProgress)
                                                list.dispatchRawDelta(growth.toFloat())
                                        },onTranscriptSettled={
                                            if(expandingRadio==message.base.id) {
                                                expandingRadio=null
                                                if(!list.isScrollInProgress && !list.canScrollForward) followingLatest=true
                                            }
                                        })
                                    else if(contactCard(message.text)!=null) SharedContactCard(repo,message.text,message.base.origin,chat,selected.isNotEmpty()) { toggle(message) }
                                    else {
                                        MessageTextWithLinkPreview(message.text)
                                        WebLinkCard(message.text,message.base.attachment,repo,message.base.origin,selected.isNotEmpty()) { toggle(message) }
                                    }
                                }
                            }


                        }
                    }
                    }
                    }
                }

                }
            }
            }
            }
            }
            pendingIncomingRows(waitingRows,appended)
            item(key = "chat-bottom") { Spacer(Modifier.height(13.dp)) }
        }
        }
        CompositionLocalProvider(LocalScrolledBackdrop provides scrolledBackdrop) {
        var lastQueuedCount by remember(chat) { mutableIntStateOf(queuedCount) }
        SideEffect { if(queuedCount > 0) lastQueuedCount = queuedCount }
        val obstacles=LocalPlayerObstacles.current
        FloatingControlVisibility(deliveryState.showPendingCount && queuedCount > 0 && selected.isEmpty(),Modifier.align(Alignment.TopCenter).padding(horizontal = 16.dp,vertical = 8.dp)) {
            DisposableEffect(obstacles) { onDispose { obstacles?.queueBounds=null } }
            Surface(modifier=Modifier.cardBackdrop(24.dp).onGloballyPositioned { obstacles?.queueBounds=it.boundsInWindow() },color=frostedTint(MaterialTheme.colorScheme.floatingSurface),contentColor=MaterialTheme.colorScheme.onSurface,shape=RoundedCornerShape(50),shadowElevation=6.dp) {
                Text(stringResource(LocalizedStrings.ui_waiting_to_send_1_s, if(queuedCount > 0) queuedCount else lastQueuedCount),Modifier.padding(horizontal = 14.dp,vertical = 7.dp),style = MaterialTheme.typography.labelSmall)
            }
        }
        val hideHistoryBadge=historySearch || pins.listing || (editing && (files.isNotEmpty() || preparing))
        val editBadge:@Composable (Boolean)->Unit = { atTop ->
            DisposableEffect(obstacles,atTop) { onDispose { if(obstacles?.editAtTop==atTop) obstacles.edit=null } }
            val shape=RoundedCornerShape(24.dp)
            Surface(modifier=Modifier.conversationControlBackdrop(shape).onGloballyPositioned {
                if(atTop==(files.isNotEmpty() || preparing)) {
                    obstacles?.editAtTop=atTop
                    obstacles?.edit=it.boundsInWindow()
                }
            },shape=shape,color=frostedTint(MaterialTheme.colorScheme.floatingSurface),contentColor=MaterialTheme.colorScheme.onSurface) {
                Row(Modifier.padding(start=16.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(stringResource(LocalizedStrings.ui_editing),style=MaterialTheme.typography.labelMedium)
                    val colors=MaterialTheme.colorScheme
                    FilledTonalIconButton(
                        onClick=cancel,
                        colors=IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor=popupControlFill(colors.floatingSurface,colors.onSurface),
                            contentColor=colors.onSurface
                        )
                    ) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_cancel_editing)) }
                }
            }
        }
        FloatingControlVisibility(selected.isEmpty() && editing && (files.isNotEmpty() || preparing),Modifier.align(Alignment.TopCenter).padding(8.dp)) { editBadge(true) }
        val lastAuthor=timeline.lastOrNull()?.messages?.lastOrNull()?.base?.origin
        Box(Modifier.fillMaxSize().zIndex(1f)) {
                ChatAudioMiniPlayer(lastAuthor!=null && lastAuthor!=repo.identity.id && !list.canScrollForward,
                    lastBounds.takeUnless { list.canScrollForward },visible=showAudioPlayer,emptyHistory=fullTimeline.isEmpty())
            val chosen=remember(messages,selected) { messages.filter {it.base.id in selected} }
            val single=chosen.singleOrNull()?.takeUnless {it.deleted}
            val copyText=remember(chosen) { selectedMessageText(chosen.asSequence().filterNot { it.deleted }.map { it.text }) }
            val canForward=chosen.isNotEmpty() && chosen.none {it.deleted}
            val canEdit=single?.base?.origin==repo.identity.id && single?.base?.attachment?.isVideoCircle!=true
            Box(Modifier.align(Alignment.TopCenter).zIndex(2f)) {
            SelectionHeaderExtension(selected.size,messages.size,clearSelection,deleteSelection,
                showLabels=deliveryState.showMessageActionLabels) {
                SelectionCopyAction(copyText,clearSelection)
                SelectionActionSlot(single!=null) { MessageAction(stringResource(LocalizedStrings.extra_answer),Icons.AutoMirrored.Outlined.Reply,replySelection,enabled=single!=null) }
                SelectionActionSlot(canForward) { MessageAction(stringResource(LocalizedStrings.extra_send_it_over),Icons.AutoMirrored.Outlined.Forward,forwardSelection,enabled=canForward && chosen.size<=20) }
                SelectionActionSlot(canEdit) { MessageAction(stringResource(LocalizedStrings.extra_change),Icons.Outlined.EditNote,editSelection,enabled=canEdit) }
            }
            }
            Column(Modifier.align(Alignment.TopCenter),horizontalAlignment=Alignment.CenterHorizontally) {
            val queueVisible=deliveryState.showPendingCount && queuedCount>0 && selected.isEmpty()
            val badgeInset by animateDpAsState(if(queueVisible) 48.dp else 6.dp,tween(180),label="History notice spacing")
            Column(Modifier.padding(top=badgeInset),horizontalAlignment=Alignment.CenterHorizontally) {
                if(peer!=null && deliveryState.showTransportNotices) key(chat) {
                    ConversationTransportNotice(link,deliveryState.diskUrl.isNotEmpty() && peer.diskUrl.isNotEmpty(),
                        hideHistoryBadge,checking=deliveryState.internetMessages && probing)
                }
                if(peer!=null && deliveryState.showTransportNotices) key(chat) {
                    IncomingAttachmentProgress(readingVisible && !hideHistoryBadge,
                        transferActive || waitingRows.any { !it.failed },
                        attachment=transferActive || waitingRows.any { it.attachment && !it.failed },
                        backdrop=scrolledBackdrop)
                }
                HistoryScrollDate(list,hidden=autoScrolling || hideHistoryBadge) { timeline.getOrNull(it)?.timestamp }
            }
            }
            
        }
        videoOverlay { id -> list.layoutInfo.visibleItemsInfo.any { item -> timeline.getOrNull(item.index)?.messages?.any { it.base.id==id }==true } }
        val hasBadge=editing || files.isNotEmpty() || preparing || quote.isNotEmpty() || obstacles?.reply!=null
        val showScroll=!followingLatest && list.canScrollForward
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal=12.dp,vertical=8.dp)) {
        Column(Modifier.align(Alignment.BottomCenter).padding(horizontal=48.dp)
            .animateContentSize(tween(190),alignment=Alignment.BottomCenter),horizontalAlignment=Alignment.CenterHorizontally) {
            FloatingControlVisibility(editing && files.isEmpty() && !preparing) { editBadge(false) }
            val replyPhoto=replyTarget?.let { reference ->
                messages.find { it.base.messageId==reference.messageId && it.base.origin==reference.author && it.base.id !in hidden && !it.deleted }?.let { target ->
                    target.base.attachment?.takeIf { it.mime.startsWith("image/") }?.let { ReplyDraftPhoto(repo,target.base.origin,it) }
                }
            }
            ReplyDraftOverlay(quote,visible=quote.isNotEmpty() && !editing,inline=true,
                modifier=Modifier.heightIn(min=48.dp),onOpen=replyTarget?.let { reference -> { revealReply(reference) } },photo=replyPhoto,cancel=cancelReply)
            DraftAttachmentsOverlay(repo,files,clearAll=clearAttachments,busy=busy,inline=true,preparing=preparing,
                modifier=Modifier.heightIn(min=48.dp)) { if(!busy) discardAttachment(it) }
        }
        ConversationJumpButtons(showScroll,pendingNew.size,compact=hasBadge,reactionCount=newReactions.size,
            showReactions=showJumpButtons,reactionsEnabled=canReadHistory && pins.temporaryTarget==null,
            modifier=Modifier.align(Alignment.BottomEnd),attachmentCount=delayedAttachments.size,jumpToAttachment={
                delayedAttachments.firstOrNull()?.let { hint ->
                    val index=fullTimeline.indexOfFirst { row -> row.messages.any { it.base.id==hint.id } }
                    if(index>=0) pins.reveal(hint.id,index)
                }
            },jumpToReaction={
                newReactions.firstOrNull()?.let { reactionTargets[it.message] }?.let { pins.reveal(it.first,it.second) }
            }) {
                if(!autoScrolling) chatScope.launch {
                    autoScrolling=true
                    followingLatest=true
                    try {
                        val lastIndex=list.layoutInfo.totalItemsCount-1
                        list.animateNearbyHistoryJump(maxOf(timeline.size,lastIndex))
                    } finally {
                        autoScrolling=false
                        followingLatest=!list.canScrollForward
                        if(followingLatest) pendingNew=emptySet()
                    }
                }
        }
        }
        }
        }
        AnimatedVisibility(
            visible=remoteTyping && typingBelow,
            enter=fadeIn()+expandVertically(expandFrom=Alignment.Bottom),
            exit=fadeOut()+shrinkVertically(shrinkTowards=Alignment.Bottom)
        ) {
            Box(Modifier.fillMaxWidth().padding(start=16.dp,end=16.dp,top=3.dp,bottom=3.dp)) {
                DirectTypingIndicator()
            }
        }
        MessageComposer(chat,draft,onDraft,editing,quote,files,busy,cancel,attach,{ radio ->
            if(!editing) sendViewport.start(list,followingLatest && pins.selected==null && !pins.listing)
            send(radio)
        },repo=repo,replyId=replyTarget?.messageId,showDraftOverlay=false,showReplyOverlay=false,onGif=onGif,discardAttachment=discardAttachment,clearAttachments=clearAttachments,attachmentPickerOpen=attachmentPickerOpen,attachmentInHeader=deliveryState.attachmentShortcut,onRecordingChanged={recordingVoice=it},onVideoRecordingChanged={recordingCircle=it},sendCircle=sendCircle,cancelReply=cancelReply,
            panelOpacity=if(deliveryState.conversationWallpaper.isNotEmpty()) deliveryState.conversationPanelOpacity else 0f,
            preparing=preparing,attachmentInside=deliveryState.attachmentInsideComposer,scrolledBackdrop=scrolledBackdrop,navigationInset=navigationInset,conversationWallpaper=deliveryState.conversationWallpaper.isNotEmpty())
    }
}

@Composable
private fun PersonalQuotedMessage(repo:Repository,reference:ReplyReference,original:Message?,name:String,visible:Boolean,reveal:()->Unit) {
    val file=original?.base?.attachment?.takeUnless { original.deleted }
    val excerpt=if(original?.deleted==true) stringResource(LocalizedStrings.ui_message_deleted) else {
        original?.text?.let { chatPreview(it,file) }?.ifEmpty { reference.attachmentName }
            ?: reference.excerpt.ifEmpty { reference.attachmentName }
    }
    Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=RoundedCornerShape(14.dp),
        modifier=Modifier.fillMaxWidth().clickable(enabled=original!=null,onClick=reveal)) {
        Row(Modifier.padding(10.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
            ReplyAttachmentThumbnail(repo,reference.author,file,visible)
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                QuotedAuthor(name)
                Text(excerpt,maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodySmall)
            }
        }
    }
}

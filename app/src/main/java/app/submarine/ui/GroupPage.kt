package app.submarine.ui

import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.ui.layout.onSizeChanged

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import app.submarine.Avatar
import app.submarine.MessageComposer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.data.GroupRouteNotReady
import app.submarine.net.PublicGroupJoinClient
import kotlinx.coroutines.launch

private enum class GroupSection { Chat, Info, Members, Appearance }

@Composable internal fun GroupJoinRequestCard(request:GroupJoinReview,enabled:Boolean,modifier:Modifier=Modifier,
    contact:Boolean=false,pendingDecision:InvitationDecision?=null,decide:(Boolean)->Unit) {
    val shape=RoundedCornerShape(20.dp)
    val colors=MaterialTheme.colorScheme
    Surface(modifier.widthIn(max=320.dp).fillMaxWidth().messageBackdrop(shape).clip(shape),
        shape=shape,color=messageTint(colors.surfaceContainerHigh)) {
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Outlined.PersonAdd,null,tint=colors.primary,modifier=Modifier.size(20.dp))
                Text(if(contact) "Заявка в контакты" else stringResource(LocalizedStrings.group_join_request),
                    style=MaterialTheme.typography.titleSmall)
            }
            Text(request.guest.name,style=MaterialTheme.typography.bodyMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
            Text(request.guest.fingerprint.take(12),style=MaterialTheme.typography.labelSmall,
                color=colors.onSurfaceVariant)
            GroupJoinDecisionButtons(enabled,contact,pendingDecision,decide)
        }
    }
}

@Composable private fun GroupContactRequestNotice(title:String?,visible:MutableTransitionState<Boolean>,
    backdrop:ScrolledBackdrop?,player:AudioMiniPlayerOverlay,onHeightChanged:(Int)->Unit,
    onCardBoundsChanged:(Rect?)->Unit,open:()->Unit) {
    var previousTitle by remember { mutableStateOf("") }
    SideEffect { if(title!=null) previousTitle=title }
    AnimatedVisibility(visibleState=visible,modifier=Modifier.zIndex(1f).onSizeChanged { onHeightChanged(it.height) }.onGloballyPositioned {
        val bottom=it.localToScreen(Offset(0f,it.size.height.toFloat())).y
        if(bottom.isFinite()) player.minimumScreenTop=bottom
    },
        enter=fadeIn()+expandVertically(expandFrom=Alignment.Top),
        exit=fadeOut()+shrinkVertically(shrinkTowards=Alignment.Top)) {
        DisposableEffect(player) {
            onDispose {
                player.minimumScreenTop=Float.NEGATIVE_INFINITY
                onHeightChanged(0)
                onCardBoundsChanged(null)
            }
        }
        val shape=RoundedCornerShape(18.dp)
        val colors=MaterialTheme.colorScheme
        Surface(onClick=open,modifier=Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=5.dp)
            .onGloballyPositioned {
                val origin=it.localToScreen(Offset.Zero)
                val inWindow=it.localToWindow(Offset.Zero)
                if(origin.x.isFinite() && inWindow.x.isFinite()) onCardBoundsChanged(it.boundsInWindow().translate(origin-inWindow))
            }
            .clip(shape).cardBackdrop(shape,scroll=backdrop,minimumBlur=if(backdrop!=null) 8.dp else 0.dp),
            shape=shape,color=frostedTint(colors.secondaryContainer,.78f),contentColor=colors.onSecondaryContainer) {
            Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=10.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Outlined.PersonAdd,null,tint=colors.primary)
                Column(Modifier.weight(1f)) {
                    Text(title ?: previousTitle,style=MaterialTheme.typography.titleSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
                    Text(stringResource(LocalizedStrings.group_open_contact_requests),style=MaterialTheme.typography.labelMedium)
                }
                Icon(Icons.AutoMirrored.Outlined.ArrowForward,null)
            }
        }
    }
}

@Composable private fun GroupSectionTransition(section:GroupSection,modifier:Modifier,
    content:@Composable (GroupSection)->Unit) {
    val transition=updateTransition(section,label="Group section")
    val pages=remember { mutableStateListOf(section) }
    if(section !in pages) pages.add(section)
    if(transition.currentState==section && !transition.isRunning && pages.size>1) pages.retainAll(listOf(section))
    Box(modifier) {
        pages.forEach { page -> key(page) {
            val opacity by transition.animateFloat(transitionSpec={tween(220)},label="Group section opacity") {
                if(it==page) 1f else 0f
            }
            Box(Modifier.fillMaxSize().graphicsLayer {
                alpha=opacity
                compositingStrategy=CompositingStrategy.ModulateAlpha
            }) { content(page) }
        } }
    }
}

@OptIn(ExperimentalFoundationApi::class,ExperimentalLayoutApi::class)
@Composable internal fun GroupPage(repo:Repository,state:VaultState,id:String?,open:(Message)->Unit,save:(Message)->Unit,forward:(List<Message>)->Unit,shareLarge:(android.net.Uri,String)->Unit={_,_->},chooseLarge:(String)->Unit={},videoOverlay:@Composable (String,(String)->Boolean,Boolean)->Unit={_,_,_->},openDiskSignIn:(()->Unit)?=null,sharedWallpaper:(()->LoadedWallpaper?)?=null,composer:GroupComposeState?=null,updateBackdrop:ScrolledBackdrop?=null,openPeer:(String)->Unit={},
    openLibraryPhoto:(Message,List<Message>)->Unit={message,_->open(message)},libraryViewerOpen:Boolean=false,
    attachmentJump:String?=null,onAttachmentJump:()->Unit={},
    openApplications:Boolean=false,onApplicationsOpened:()->Unit={},onInvitationPresented:(()->Unit)?=null,
    groupJoinClient:PublicGroupJoinClient=(androidx.compose.ui.platform.LocalContext.current.applicationContext as app.submarine.SubmarineApp).publicGroupJoin,
    embedded:Boolean=false,inlineGroup:Boolean=false,active:Boolean=true,historyUncovered:Boolean=true,otherUnread:Int=0,preparedPackets:State<GroupPacketHistory?>?=null,close:()->Unit) {
    val scope=rememberCoroutineScope()
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun run(showBusy:Boolean=true,block:suspend ()->Unit) { if(!busy) scope.launch {
        if(showBusy) busy=true
        try { block(); error="" }
        catch(e:kotlinx.coroutines.CancellationException) { throw e }
        catch(e:Exception) { error=e.localizedMessage.orEmpty() }
        finally { if(showBusy) busy=false }
    } }
    fun toggleReaction(groupId:String,messageId:String,emoji:String) =
        run(showBusy=false) { repo.groupAction(groupId,"react",emoji,messageId) }
    val context=androidx.compose.ui.platform.LocalContext.current
    val submarineApp=context.applicationContext as app.submarine.SubmarineApp
    val cloud=submarineApp.disk
    val uploads by cloud.uploaded.collectAsState()
    val directInTransit by cloud.directInTransit.collectAsState()
    val diskInTransit by cloud.diskInTransit.collectAsState()
    val attachmentProgress by cloud.attachmentProgress.collectAsState()
    val packetHistory by (preparedPackets ?: rememberGroupPacketHistory(state.events,repo.identity.id))
    val packets=id?.let { packetHistory?.index?.get(it) }.orEmpty()
    val packetsReady=packetHistory!=null
    val deliveryPackets=remember(packets,state.outbox,state.delivered) {
        val pending=state.outbox.toHashSet()
        packets.mapValues { (_,ids) -> groupStatusPacketIds(ids,pending,state.delivered) }
    }
    val stages=remember(deliveryPackets,uploads,state.delivered,directInTransit,diskInTransit) {
        deliveryPackets.mapValues { groupDelivery(it.value,uploads,state.delivered,directInTransit,diskInTransit) }
    }
    val storedGroup=state.groups.find { it.id==id }
    val canReviewApplications=storedGroup!=null && storedGroup.admin==repo.identity.id && !storedGroup.closed && !storedGroup.invited
    val applications=if(canReviewApplications) {
        val pending by groupJoinClient.pending.collectAsStateWithLifecycle()
        pending[id].orEmpty()
    } else emptyList()
    var publicInvitationOpen by rememberSaveable(id) { mutableStateOf(false) }
    if(publicInvitationOpen && storedGroup!=null && canReviewApplications) {
        GroupLinkAdminDialog(storedGroup,state.publicGroupLinks.filter { it.group==storedGroup.id },
            groupJoinClient,close={publicInvitationOpen=false},
            receiverOrigin=state.publicGroupReceiverOrigins[storedGroup.id] ?: state.invitationHosting?.takeIf { it.groupsEnabled }?.origin,
            renewalDays=state.publicGroupReceiverRenewalDays,provisionKeys=state.publicGroupReceiverProvisionKeys,
            signedOutHosting=state.publicGroupHostingSignedOut,decisions=state.invitationDecisions)
    }
    fun sending(line:String):AttachmentSending? {
        val group=id ?: return null
        val ids=packets[line].orEmpty()
        // Once one recipient has the file, the remaining mailbox envelopes are delivery work.
        if(ids.any { it in uploads || it in state.delivered }) return null
        val pending=ids.filter { it in state.outbox && it !in uploads }
        if(pending.isEmpty()) return null
        val progress=pending.mapNotNull(attachmentProgress::get).maxOrNull()
        val cancel:(()->Unit)?=if(pending.size==ids.size &&
            pending.none { it in directInTransit || attachmentProgress[it]==app.submarine.net.ATTACHMENT_BYTES_SENT })
            ({ scope.launch { cloud.cancelGroupAttachment(group,line) }; Unit }) else null
        return AttachmentSending(progress ?: if(pending.any { it in directInTransit || it in diskInTransit }) null else 0f,cancel)
    }
    val groupRoutes=remember(storedGroup?.members,state.peers,state.diskUrl) {
        state.peers.filter { it.id in storedGroup?.members.orEmpty() }.map { it.id to it.diskUrl }
    }
    LaunchedEffect(id,storedGroup?.members,groupRoutes,state.diskUrl) {
        if(id!=null && storedGroup?.invited==false && !storedGroup.closed) {
            withFrameNanos { }
            repo.prepareGroupDelivery(id)
        }
    }
    val group=remember(storedGroup) { storedGroup?.let { g->if(g.hiddenLines.isEmpty()) g else g.copy(lines=g.lines.filterNot {it.id in g.hiddenLines}) } }
    val contactApplicants=remember(group?.contactRequests,group?.members,group?.closed,group?.invited) {
        group?.pendingContactApplicants().orEmpty()
    }
    val fullTimeline=remember(group?.lines) { groupTimelineRows(group?.lines.orEmpty()) }
    val timelineIndexes=remember(fullTimeline) { buildMap {
        fullTimeline.forEachIndexed { index,row -> row.forEach { put(it.id,index) } }
    } }
    val pins=remember(id) { PinBrowser() }
    val pinnedRows=remember(group?.lines,group?.pins,timelineIndexes) { buildList {
        if(group!=null && group.pins.isNotEmpty()) group.lines.forEach { line ->
            group.pins[line.id]?.takeIf { it.active }?.let { add(PinnedRow(line.id,timelineIndexes.getValue(line.id),pinExcerpt(line.text,line.attachment),line.time,it.order)) }
        }
    } }
    val favorites=state.chatFavorites[id].orEmpty()
    val favoriteRows=remember(group?.lines,favorites,timelineIndexes) {
        val order=favorites.withIndex().associate { it.value to it.index.toLong() }
        group?.lines.orEmpty().mapNotNull { line -> order[line.id]?.let {
            PinnedRow(line.id,timelineIndexes.getValue(line.id),pinExcerpt(line.text,line.attachment),line.time,it)
        } }
    }
    val navigationRows=if(pins.favorites) favoriteRows else pinnedRows
    var selected by remember(id) { mutableStateOf(emptySet<String>()) }
    val pageProgress=remember(id){Animatable(if(embedded || onInvitationPresented!=null) 1f else 0f)}
    var leaving by remember(id){mutableStateOf(false)}
    val wallpaper=state.conversationWallpaper
    val wallpaperGroup=group?.takeUnless { it.invited }
    val customGroupWallpaper=wallpaperGroup?.wallpaper
    val groupHasWallpaper=wallpaperGroup!=null && (customGroupWallpaper!=null || wallpaper.isNotEmpty())
    val loadedWallpaper=when {
        !groupHasWallpaper -> null
        customGroupWallpaper==null && sharedWallpaper!=null -> sharedWallpaper()
        else -> rememberLoadedWallpaper(repo,wallpaper,customGroupWallpaper,wallpaperGroup?.admin.orEmpty())
    }
    val groupCanEnter=rememberWallpaperEntryReady(id,!leaving,!groupHasWallpaper || loadedWallpaper!=null)
    LaunchedEffect(id,leaving,groupCanEnter,packetsReady){
        if(!leaving && (!groupCanEnter || !packetsReady)) return@LaunchedEffect
        pageProgress.animateTo(if(leaving) 0f else 1f,tween(if(leaving) 210 else 260))
        if(leaving) close()
    }
    LaunchedEffect(group?.closed) { if(group?.closed==true) leaving=true }
    var section by rememberSaveable(id) { mutableStateOf(GroupSection.Chat) }
    var historySearch by remember(id) { mutableStateOf(false) }
    var showAttachments by remember(id) { mutableStateOf(false) }
    LaunchedEffect(openApplications,canReviewApplications) {
        if(openApplications && canReviewApplications) {
            showAttachments=false
            historySearch=false
            pins.close()
            selected=emptySet()
            publicInvitationOpen=false
            section=GroupSection.Chat
        }
    }
    var groupMenu by remember(id) { mutableStateOf(false) }
    var alertMenu by remember(id) { mutableStateOf(false) }
    if(alertMenu && id!=null) ConversationAlertDialog(state.conversationAlerts[id] ?: ConversationAlert(),
        close={alertMenu=false},change={ update -> run { repo.conversationAlert(id,update) } })
    val lifecycle=androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var picking by remember(id) { mutableStateOf(false) }
    var chosen by remember { mutableStateOf("") }
    val composeState=composer ?: remember(id) { GroupComposeState() }
    val editingLine by composeState.edit
    var removingLines by remember(id) { mutableStateOf(emptyList<GroupLine>()) }
    var reply by composeState.reply
    var everyone by remember(removingLines) {mutableStateOf(false)}
    fun beginReply(line:GroupLine) { selected=emptySet(); chosen=""; reply=line }
    fun back() {
        if(pins.back()) return
        when {
            selected.isNotEmpty() -> selected=emptySet()
            section==GroupSection.Appearance -> section=GroupSection.Info
            section!=GroupSection.Chat -> section=GroupSection.Chat
            embedded -> close()
            else -> leaving=true
        }
    }
    GroupPageHost(embedded,inlineGroup,active,::back) {
        HeldCircleHost {
        val invitationPresented by rememberUpdatedState(onInvitationPresented)
        LaunchedEffect(onInvitationPresented!=null,group?.id) {
            if(group!=null && invitationPresented!=null) {
                withFrameNanos {}
                withFrameNanos {}
                invitationPresented?.invoke()
            }
        }
        val view=androidx.compose.ui.platform.LocalView.current
        val dark=resolvedDark(state)
        if(!embedded && !inlineGroup) SideEffect {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { window ->
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window,false)
                window.setDimAmount(0f)
                window.setWindowAnimations(0)
                window.statusBarColor=android.graphics.Color.TRANSPARENT
                window.navigationBarColor=android.graphics.Color.TRANSPARENT
                if(android.os.Build.VERSION.SDK_INT >= 28) window.navigationBarDividerColor=android.graphics.Color.TRANSPARENT
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced=false
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced=false
                androidx.core.view.WindowCompat.getInsetsController(window,view).apply {
                    isAppearanceLightStatusBars=!dark; isAppearanceLightNavigationBars=!dark
                }
            }
        }
        val groupBackdrop=remember(id) {WallpaperBackdrop()}
        val groupRadius=if(groupHasWallpaper) state.activeInterfaceBlur() else 0f
        val groupRegions=groupBackdrop.takeIf {groupRadius>0f}
        val previousAudioAnchor=LocalAudioMiniPlayerOverlay.current?.anchor
        val audioTravel=LocalAudioMiniPlayerTravel.current
        val audioPlayerOverlay=remember(id) {
            AudioMiniPlayerOverlay(previousAudioAnchor?.let { anchor ->
                anchor.copy(screenPosition=audioTravel?.lastPosition ?: anchor.screenPosition)
            })
        }
        val groupEntered by remember(pageProgress,packetsReady) { derivedStateOf { packetsReady && pageProgress.value==1f } }
        CompositionLocalProvider(LocalCardBackdrop provides groupRegions,LocalBlurRadius provides groupRadius,
            LocalBlurMessageBubbles provides state.blurMessageBubbles,LocalGlassStyle provides state.glassStyle.forDevice(),
            LocalHistoryMediaReady provides (active && groupEntered && !leaving),LocalAudioMiniPlayerOverlay provides audioPlayerOverlay) {
        ConversationWallpaperTheme(loadedWallpaper,state.conversationWallpaperAccent &&
            (customGroupWallpaper!=null || state.chatWallpaper.isNotEmpty()),dark) {
        Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().menuScene().captureScrolledBackdrop(updateBackdrop)) {
        Surface(Modifier.fillMaxSize().graphicsLayer {
            alpha=if(packetsReady) pageProgress.value else 0f
            translationX=size.width*(1f-pageProgress.value)*0.1f
        }) {
            SettingsFeedbackHost(noticeModifier=Modifier.statusBarsPadding(),captureContentBackdrop=true) {
            val feedback=LocalSettingsFeedback.current
            val remindDiskSignIn=rememberDiskSignInReminder(openDiskSignIn,state.diskUrl.isNotEmpty())
            LaunchedEffect(error) { if(error.isNotBlank()) { feedback(error,false); error="" } }
            Box(Modifier.fillMaxSize()) {
            val scrolledBackdrop=rememberScrolledBackdrop()
            val headerBackdrop=rememberScrolledBackdrop(groupRegions!=null && state.conversationPanelOpacity<1f)
            if(groupHasWallpaper && groupCanEnter) {
                val ocean=customGroupWallpaper==null && wallpaper.isOceanWallpaper
                SceneWallpaper(loadedWallpaper,brightness=state.conversationWallpaperBrightness("group",ocean),
                    regions=groupRegions,oceanBase=ocean,revealOnEnter=true)
                if(state.conversationChrome==ConversationChrome.FLOATING) WallpaperTopFade()
            }
            val hasWallpaper=groupHasWallpaper
            val overlap=conversationPanelOverlap(hasWallpaper && state.conversationPanelOpacity<1f)
            val bottomOverlap=composerHistoryOverlap(overlap)
            val inviteProposals = group?.pendingInviteProposalCount(repo.identity.id) ?: 0
            val requestCount = applications.size + inviteProposals + contactApplicants.size
            val requestNoticeTitle=when {
                group==null || group.closed || group.invited -> null
                applications.isNotEmpty() || inviteProposals > 0 -> stringResource(LocalizedStrings.group_pending_review_count, requestCount)
                contactApplicants.size==1 -> stringResource(LocalizedStrings.group_contact_request_from,
                    group.contactApplicantName(contactApplicants.single()))
                contactApplicants.isNotEmpty() -> stringResource(LocalizedStrings.group_contact_requests_count,contactApplicants.size)
                else -> null
            }
            val showRequestNotice=requestNoticeTitle!=null && section==GroupSection.Chat
            val requestNoticeVisibility=remember(id) { MutableTransitionState(false) }
            SideEffect { requestNoticeVisibility.targetState=showRequestNotice }
            var requestNoticeHeight by remember(id) { mutableIntStateOf(0) }
            var requestNoticeBounds by remember(id) { mutableStateOf<Rect?>(null) }
            val noticeVisible=showRequestNotice || requestNoticeVisibility.currentState || !requestNoticeVisibility.isIdle
            val noticeOverlap=if(overlap>0.dp && noticeVisible) with(LocalDensity.current) { requestNoticeHeight.toDp() } else 0.dp
            val headerEdge=remember(id) { ConversationHeaderEdge() }
            val floating=state.conversationChrome==ConversationChrome.FLOATING
            val headerOverlap=conversationHeaderOverlap(overlap,floating,headerEdge)
            val deepFloatingHeader=floating && overlap>=52.dp
            val historyTopOverlap=headerOverlap+noticeOverlap
            val menuTopOverlap=if(noticeVisible) 0.dp else headerOverlap
            val historyHeaderBackdrop=scrolledBackdrop.takeIf { overlap>0.dp }
            val bubbleShadeEdge=headerEdge.takeIf { overlap>=52.dp }
            val groupStatus=group?.let { state.groupStatus(it,repo.identity.id,macroClock(it.status.macroNames().isNotEmpty())) }
            val groupStatusText=groupStatus?.let { macroStatusLabel(it) }.orEmpty()
            val safeInsets=WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
            val bottomInsets=safeInsets.only(WindowInsetsSides.Bottom)
            val bottomInset=bottomInsets.asPaddingValues().calculateBottomPadding()
            val topInsets=safeInsets.only(WindowInsetsSides.Top)
            val outerInsets=safeInsets.only(if(floating) WindowInsetsSides.Top+WindowInsetsSides.Horizontal
                else WindowInsetsSides.Horizontal)
            Column(Modifier.fillMaxSize().windowInsetsPadding(outerInsets)) {


                val headerOpacity=if(hasWallpaper) state.conversationPanelOpacity else 1f
                val headerGlass=if(section==GroupSection.Chat) historyHeaderBackdrop else headerBackdrop
                val headerBackground=if(floating) Modifier else Modifier.glassConversationPanel(GlassPanelEdge.BOTTOM,headerGlass,
                    boundaryShade=overlap>0.dp).background(conversationPanelColor(headerOpacity))
                Box(Modifier.zIndex(1f)) {
                Row(Modifier.fillMaxWidth().measureConversationHeader(headerEdge).then(headerBackground)
                    .then(if(floating) Modifier else Modifier.windowInsetsPadding(topInsets))
                    .padding(horizontal=if(floating || embedded) 8.dp else 4.dp,vertical=if(embedded) 8.dp else 6.dp)
                    .then(if(floating) Modifier.height(IntrinsicSize.Min) else Modifier),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(if(embedded) 8.dp else if(floating) 6.dp else 0.dp)) {
                    ConversationBackBadge(otherUnread,state.redUnreadBadges) {
                        ConversationHeaderPart(floating,headerGlass,headerOpacity,circle=true) {
                            IconButton(onClick=::back) {Icon(Icons.AutoMirrored.Outlined.ArrowBack,stringResource(LocalizedStrings.ui_get_back))}
                        }
                    }
                    if(group!=null && !group.invited) {
                        val portrait=rememberGroupAvatar(repo,group)
                        val alert=state.conversationAlerts[group.id]
                        val portraitSize=if(floating) 40 else if(embedded) 50 else 44
                        val portraitInset=if(floating) 4.dp else 0.dp
                        val identityPanel=Modifier.weight(1f).then(if(embedded && floating) Modifier.heightIn(min=48.dp) else Modifier)
                        val portraitVerticalInset=if(embedded) 0.dp else portraitInset
                        ConversationHeaderPart(floating,headerGlass,headerOpacity,identityPanel,spacing=8.dp) {
                        Box(Modifier.padding(start=portraitInset,top=portraitVerticalInset,bottom=portraitVerticalInset)) {
                            if(portrait.isEmpty()) GroupIcon(portraitSize)
                            else Avatar(group.title,photo=portrait,size=portraitSize.dp,previewEnabled=true)
                            if(!state.showTransportNotices) {
                                val probes by cloud.directProbing.collectAsState(initial=emptySet())
                                val routes by submarineApp.transport.visibleLinks.collectAsState(initial=emptyMap())
                                AvatarConnectionRing(group.members.any { member ->
                                    member!=repo.identity.id && (routes[member]?.connecting==true ||
                                        member in probes && routes[member]?.connected!=true)
                                })
                            }
                        }
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(enabled=section!=GroupSection.Info) { section=GroupSection.Info }.padding(horizontal=4.dp)) {
                            ChatHeaderName(group.title,alert=alert,compact=floating)
                            androidx.compose.animation.Crossfade(groupStatusText.ifBlank { stringResource(LocalizedStrings.vk_group_roster,group.members.size) },label="groupStatus") { ContactSubtitle(it,compact=floating) }
                        }
                        }
                        ConversationHeaderPart(floating,headerGlass,headerOpacity) {
                        PinButtonsVisibility(state.pinShortcut && pinnedRows.isNotEmpty()) {
                            LatestPinButton(pinnedRows,pins) { section=GroupSection.Chat }
                        }
                        if(state.attachmentShortcut) IconButton(onClick={section=GroupSection.Chat;picking=true},enabled=!busy,modifier=Modifier.width(42.dp)) {
                            Icon(Icons.Outlined.AttachFile,stringResource(LocalizedStrings.ui_attach_the_file))
                        }
                        IconButton(onClick={section=GroupSection.Members},enabled=section!=GroupSection.Members) {
                            BadgedBox(badge={ if(requestCount>0) Badge { Text(requestCount.toString()) } }) {
                                Icon(Icons.Outlined.Group,stringResource(LocalizedStrings.ui_participants_of_the_group))
                            } }
                        Box {
                            IconButton(onClick={groupMenu=true},modifier=Modifier.width(42.dp)) {Icon(Icons.Outlined.MoreVert,stringResource(LocalizedStrings.ui_group_menu))}
                            FrostedDropdownMenu(expanded=groupMenu,onDismissRequest={groupMenu=false},
                                scrolledBackdrop=if(section==GroupSection.Chat) scrolledBackdrop else headerBackdrop) {
                                DropdownMenuItem(text={Text(stringResource(LocalizedStrings.conversation_notifications))},
                                    leadingIcon={Icon(Icons.Outlined.Notifications,null)},onClick={groupMenu=false;alertMenu=true})
                                DropdownMenuItem(text={Text(stringResource(LocalizedStrings.ui_search_messages))},leadingIcon={Icon(Icons.Outlined.Search,null)},onClick={
                                    groupMenu=false; section=GroupSection.Chat; historySearch=true
                                })
                                if(favoriteRows.isNotEmpty()) DropdownMenuItem(text={Text(stringResource(LocalizedStrings.ui_favorites))},
                                    leadingIcon={Icon(Icons.Outlined.Star,null)},onClick={groupMenu=false; section=GroupSection.Chat; pins.choose(true); pins.listing=true})
                            }
                        }
                        }
                    } else Text(if(id==null) stringResource(LocalizedStrings.ui_the_new_group) else stringResource(LocalizedStrings.ui_invitation),style=MaterialTheme.typography.titleMedium)
                }
                if(group!=null && !group.invited) HolidayGarland(state.holiday,Modifier.align(Alignment.TopCenter)
                    .then(if(floating) Modifier else Modifier.windowInsetsPadding(topInsets)))
                }
                PinNavigation(pins,navigationRows,scrolledBackdrop=scrolledBackdrop) { section=GroupSection.Chat }
                GroupContactRequestNotice(requestNoticeTitle,requestNoticeVisibility,scrolledBackdrop,audioPlayerOverlay,
                    onHeightChanged={ requestNoticeHeight=it },onCardBoundsChanged={ requestNoticeBounds=it }) {
                    section=GroupSection.Members
                }
                if(id==null) {
                    var title by rememberSaveable { mutableStateOf("") }
                    var targets by remember { mutableStateOf(emptySet<String>()) }
                    Column(Modifier.fillMaxSize().windowInsetsPadding(bottomInsets).imePadding().padding(horizontal=20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Spacer(Modifier.height(4.dp))
                        Surface(shape=RoundedCornerShape(24.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
                            Row(Modifier.fillMaxWidth().padding(16.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                GroupIcon()
                                OutlinedTextField(title,{title=it.take(64)},Modifier.weight(1f),label={Text(stringResource(LocalizedStrings.ui_name_of_the_group))},singleLine=true,shape=RoundedCornerShape(16.dp))
                            }
                        }
                        Text(stringResource(LocalizedStrings.ui_who_to_invite)+(if(targets.isEmpty()) "" else " · "+targets.size),style=MaterialTheme.typography.titleMedium)
                        if(state.peers.isEmpty()) {
                            Text(stringResource(LocalizedStrings.ui_add_a_contact_to_invite_him_to),style=MaterialTheme.typography.bodyMedium)
                        }
                        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) { items(state.peers,key={it.id}) { peer ->
                            val selected=peer.id in targets
                            Surface(shape=RoundedCornerShape(16.dp),color=if(selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                                Row(Modifier.fillMaxWidth().clickable { if(selected) targets-=peer.id else if(targets.size<GROUP_SIZE_LIMIT-1) targets+=peer.id }.padding(12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                    Avatar(peer.displayName,photo=peer.avatar,size=40.dp,actor=peer.id)
                                    Text(peer.displayName,Modifier.weight(1f)); Checkbox(selected,onCheckedChange=null)
                                }
                            }
                        } }
                        Button(modifier=Modifier.fillMaxWidth(),enabled=!busy && title.isNotBlank() && targets.isNotEmpty(),onClick={run {repo.createGroup(title,targets);leaving=true}}) {Text(stringResource(LocalizedStrings.ui_create_and_invite))}
                        Spacer(Modifier.height(4.dp))
                    }
                } else if(group!=null) {
                    val admin=group.admin==repo.identity.id
                    fun name(actor:String)=if(actor==repo.identity.id) "Вы" else state.peers.find { it.id==actor }?.displayName ?: group.lines.lastOrNull { it.author==actor }?.name ?: group.memberNames[actor] ?: actor.take(8)

                    var confirmation by remember { mutableStateOf<Pair<String,String>?>(null) }
                    fun toggleLine(id:String) { selected=if(id in selected) selected-id else selected+id }
                    LaunchedEffect(group.lines) {
                        if(selected.isNotEmpty()) selected=selected.intersect(group.lines.map { it.id }.toSet())
                        if(editingLine?.let { edit -> group.lines.none { it.id==edit.id } }==true) composeState.cancelEdit()
                    }
                    androidx.activity.compose.BackHandler(active && selected.isNotEmpty()) {selected=emptySet()}
                    var draft by rememberChatDraft(repo,group.id)
                    if(group.invited) {
                        val publicJoin=state.outgoingGroupJoins.firstOrNull { it.descriptor.group==group.id && !it.declined }
                        val joining=state.groupJoinRequested(group,repo.identity.id)
                        var submitting by remember(group.id) { mutableStateOf(false) }
                        LaunchedEffect(joining) { if(joining) submitting=false }
                        Box(Modifier.fillMaxSize().windowInsetsPadding(bottomInsets).padding(24.dp),contentAlignment=Alignment.Center) {
                            Surface(shape=RoundedCornerShape(32.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Column(Modifier.fillMaxWidth().padding(24.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(14.dp)) {
                                    GroupIcon(76)
                                    Text(group.title,style=MaterialTheme.typography.headlineSmall,textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                                    Text(if(publicJoin!=null) "Администратор: ${publicJoin.descriptor.admin.name}"
                                        else stringResource(LocalizedStrings.ui_you_re_invited)+name(group.admin),
                                        style=MaterialTheme.typography.bodyMedium)
                                    androidx.compose.animation.AnimatedContent(joining || submitting,Modifier.fillMaxWidth(),
                                        label="Invitation confirmation",transitionSpec={
                                            (fadeIn(tween(220)) togetherWith fadeOut(tween(180))).using(
                                                SizeTransform(clip=true) { _,_ -> tween(240) })
                                        }) { waiting ->
                                        if(waiting) {
                                            Surface(shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceVariant) {
                                                Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically,
                                                    horizontalArrangement=Arrangement.spacedBy(10.dp,Alignment.CenterHorizontally)) {
                                                    WaitingWave()
                                                    Text(if(!joining || publicJoin!=null && !publicJoin.submitted) "Отправляем заявку"
                                                        else stringResource(LocalizedStrings.ui_waiting_for_confirmation))
                                                }
                                            }
                                        } else Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                            Button(modifier=Modifier.fillMaxWidth(),enabled=!busy && !submitting,onClick={
                                                submitting=true
                                                run {
                                                    try { repo.groupAction(group.id,"join") }
                                                    catch(error:Exception) {
                                                        submitting=false
                                                        throw error
                                                    }
                                                }
                                            }) {
                                                Text(stringResource(LocalizedStrings.ui_join_a_group))
                                            }
                                            FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,
                                                onClick={run {repo.respondToGroupInvitation(group.admin,group.id,accept=false)}},
                                                colors=ButtonDefaults.filledTonalButtonColors(
                                                    containerColor=MaterialTheme.colorScheme.errorContainer,
                                                    contentColor=MaterialTheme.colorScheme.onErrorContainer)) {
                                                Text(stringResource(LocalizedStrings.ui_reject))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        var attachments by composeState.files
                        val scrollKey="${repo.identity.id}/group/${group.id}"
                        val window=rememberHistoryWindow(scrollKey,remember(fullTimeline) { fullTimeline.map(::groupTimelineKey) })
                        val first=window.first.coerceAtMost((fullTimeline.size-1).coerceAtLeast(0))
                        val timeline=remember(fullTimeline,first) { fullTimeline.subList(first,fullTimeline.size) }
                        val incomingHints=rememberIncomingHints(group.id).filterNot { it.id in group.hiddenLines }
                        val initialHints=remember(group.id) {
                            incomingHints.filter { it.confirmed || it.id in timelineIndexes }.map { it.id }.toSet()
                        }
                        val waitingRows=remember(incomingHints,timelineIndexes) {
                            incomingHints.filterNot { it.id in timelineIndexes }
                        }
                        val firstApplicationIndex=timeline.size+waitingRows.size
                        val tailIndex=firstApplicationIndex+applications.size
                        val openingIndex=if(openApplications) firstApplicationIndex else tailIndex
                        val position=rememberChatScrollPosition(scrollKey,
                            remember(timeline){ timeline.map(::groupTimelineKey) },openingIndex)
                        val chatList=position.list
                        val sendViewport=rememberSendViewport(chatList,busy)
                        val measurements=rememberChatMeasurements(repo.identity.id,group.id,"group",state.showEachMessageTime)
                        val displayedWidths=measurements.displayed
                        val lineIndexes=remember(group.lines) { group.lines.mapIndexed { index,line -> line.id to index }.toMap() }
                        val fontScale=androidx.compose.ui.platform.LocalDensity.current.fontScale
                        LaunchedEffect(attachmentJump,timelineIndexes) {
                            val target=attachmentJump ?: return@LaunchedEffect
                            val index=timelineIndexes[target] ?: return@LaunchedEffect
                            showAttachments=false
                            section=GroupSection.Chat
                            pins.reveal(target,index)
                            onAttachmentJump()
                        }
                        val ranges=remember(group.lines,group.forwardedLines,group.reactions,group.lineChanges,state.mergeMinuteMessages,measurements,fontScale) {
                            val widths=GroupingWidth(fontScale)
                            if(state.mergeMinuteMessages) MinuteLayoutIndex(group.lines,measurements,key={ it.id },author={ line ->
                                line.author.takeIf { !line.system && line.album==null && line.attachment?.isVideoCircle!=true && radiogramText(line.text)==null &&
                                    group.lineChanges[line.id]?.text==null && group.reactions[line.id].isNullOrEmpty() }
                            },time={ it.time },forwarded={ it.id in group.forwardedLines },groupingWidth={ widths.of(it.text,it.attachment!=null) }) else null
                        }
                        var lastBounds by remember(group.id,group.lines.lastOrNull()?.id) { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
                        val appended=rememberAppendedTail(group.id,timeline,waitingRows,::groupTimelineKey)
                        val circleBubbleVisits=remember(group.id) { mutableSetOf<String>() }
                        fun seamAt(index:Int):Boolean=ranges?.get(index)?.let { index>it.rows.first }==true

                        var follow by remember(group.id) { mutableStateOf(position.openedAtEnd) }
                        var scrollRequest by remember(group.id) { mutableIntStateOf(0) }
                        var knownIds by remember(group.id) { mutableStateOf(lineIndexes.keys.toSet()) }
                        var pendingNew by remember(group.id) { mutableStateOf(emptySet<String>()) }
                        var autoScrolling by remember(group.id) { mutableStateOf(false) }
                        if (historySearch) {
                            val searchRows = remember(group.lines) { group.lines.filterNot { it.system }.map {
                                HistorySearchRow(it.id, it.text, it.attachment?.name.orEmpty(), it.time)
                            } }
                            MessageHistorySearch(searchRows, onClose={ historySearch=false },backdrop=scrolledBackdrop) { found ->
                                timelineIndexes[found]?.let { index ->
                                    follow=false
                                    scope.launch { window.jump(chatList,index,fullTimeline.size) }
                                }
                            }
                        }
                        if(showAttachments) {
                            val attachments=remember(group.lines,group.pendingLineIds,group.directLines) {
                                group.lines.filter { it.attachment!=null }.map { it.asMessage(group) }
                            }
                            ConversationAttachments(repo,attachments,headerBackdrop,close={showAttachments=false},open={ message ->
                                val file=checkNotNull(message.base.attachment)
                                if(file.mime.startsWith("audio/")) SharedAudio.play(context,repo,message.base.origin,file,group.id)
                                else {
                                    if(file.mime.startsWith("video/")) section=GroupSection.Chat
                                    open(message)
                                }
                            },openPhoto=openLibraryPhoto,viewerOpen=libraryViewerOpen,jump={ message ->
                                timelineIndexes[message.base.id]?.let { index ->
                                    section=GroupSection.Chat
                                    pins.reveal(message.base.id,index)
                                }
                            })
                        }
                        GroupSectionTransition(section,Modifier.fillMaxSize()
                            .captureScrolledBackdrop(headerBackdrop.takeIf { section!=GroupSection.Chat })) { management ->
                        Column(Modifier.fillMaxSize()) {
                        if(management!=GroupSection.Chat) {
                            val avatarPicker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if(uri!=null) run { repo.groupAvatar(group.id,uri) } }
                            val backgroundPicker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri-> if(uri!=null) run {repo.groupWallpaper(group.id,uri)} }
                            var inviteMembers by rememberSaveable(group.id) { mutableStateOf(false) }
                            var statusEdit by remember {mutableStateOf(false)}
                            var statusText by remember {mutableStateOf(group.status)}
                            val scroll=rememberLazyListState()
                            LazyColumn(Modifier.fillMaxSize().underlapScrollPanels(overlap,bottom=false,topOverlap=menuTopOverlap)
                                .scrollDecoration(scroll,transparentEdges=hasWallpaper,bottomFade=0.dp,
                                    topFade=if(menuTopOverlap>0.dp && !deepFloatingHeader) menuTopOverlap else 22.dp,
                                    topFadePlateau=if(menuTopOverlap>0.dp) 0f else .44f),state=scroll,
                                contentPadding=PaddingValues(start=20.dp,top=20.dp+menuTopOverlap,end=20.dp,bottom=20.dp+bottomInset),
                                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                                if(management==GroupSection.Info) {
                                    item { Text(stringResource(LocalizedStrings.ui_about_the_group),style=MaterialTheme.typography.titleLarge) }
                                    if(!group.closed && !group.invited && repo.identity.id in group.members) item("group-delivery-privacy") {
                                        val authorRoutes=remember(group.members,group.deliveryRoster,group.progressivePeers,
                                            group.transportInvitations,group.scopedInvitationKeys,state.peers,state.diskUrl) {
                                            repo.groupAuthorRoutes(state,group)
                                        }
                                        val routeLabel=when {
                                            authorRoutes.isEmpty() -> LocalizedStrings.group_delivery_compat
                                            authorRoutes.size==group.members.size-1 -> LocalizedStrings.group_delivery_direct
                                            else -> LocalizedStrings.group_delivery_mixed
                                        }
                                        Surface(modifier=Modifier.cardBackdrop(22.dp),shape=RoundedCornerShape(22.dp),
                                            color=frostedTint(MaterialTheme.colorScheme.surfaceContainer)) {
                                            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                                Text(stringResource(routeLabel),style=MaterialTheme.typography.titleSmall)
                                                if(authorRoutes.size!=group.members.size-1 || authorRoutes.isEmpty()) {
                                                    Text(stringResource(LocalizedStrings.group_delivery_compat_hint),
                                                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                if(admin) FilledTonalButton(onClick={ run {
                                                    repo.recheckGroupRoutes(group.id)
                                                    feedback("Проверка маршрутов запущена",true)
                                                } },enabled=!busy,modifier=Modifier.fillMaxWidth(),colors=popupButtonColors()) {
                                                    Icon(Icons.Outlined.Refresh,null)
                                                    Spacer(Modifier.width(8.dp))
                                                    Text("Проверить маршруты участников")
                                                }
                                                Toggle(stringResource(LocalizedStrings.group_no_admin_relay),group.noAdminRelay,!busy) { enabled ->
                                                    run { repo.setGroupNoAdminRelay(group.id,enabled) }
                                                }
                                                Text(stringResource(LocalizedStrings.group_no_admin_relay_hint),
                                                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                    }
                                    item { MenuOption(Icons.Outlined.PushPin,stringResource(LocalizedStrings.option_chatshortcut_pin),stringResource(LocalizedStrings.group_messages),{pins.choose(false); pins.listing=true},true) }
                                    item { MenuOption(Icons.Outlined.AttachFile,stringResource(LocalizedStrings.conversation_attachments),
                                        stringResource(LocalizedStrings.attachments_open_hint),{showAttachments=true},true) }
                                    item { Surface(modifier=Modifier.cardBackdrop(22.dp),shape=RoundedCornerShape(22.dp),color=frostedTint(MaterialTheme.colorScheme.surfaceContainer)) {
                                        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                            Avatar(group.title,photo=rememberGroupAvatar(repo,group),size=72.dp,previewEnabled=true)
                                            Text(group.title,style=MaterialTheme.typography.titleMedium)
                                            groupStatus?.let { MacroStatusPreview(it) }
                                            Text(stringResource(LocalizedStrings.ui_administrator_2)+name(group.admin),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    } }
                                }
                                if(admin && management==GroupSection.Info) item("group-appearance") {
                                    MenuOption(Icons.Outlined.Wallpaper,stringResource(LocalizedStrings.group_appearance),
                                        stringResource(LocalizedStrings.group_appearance_hint),{section=GroupSection.Appearance},!busy)
                                }
                                if(admin && management==GroupSection.Appearance) {
                                    item {Text(stringResource(LocalizedStrings.group_appearance),style=MaterialTheme.typography.titleLarge)}
                                    item { MenuOption(Icons.Outlined.Image,stringResource(LocalizedStrings.group_avatar_title),stringResource(LocalizedStrings.group_shared),
                                        {avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))},!busy) }
                                    if(group.avatar!=null) item {
                                        GroupAppearanceRemoval(stringResource(LocalizedStrings.ui_remove_the_avatar),!busy) {
                                            confirmation="clearAvatar" to ""
                                        }
                                    }
                                    item {MenuOption(Icons.Outlined.Wallpaper,stringResource(LocalizedStrings.extra_the_background_of_the_group),stringResource(LocalizedStrings.group_shared),{backgroundPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))},!busy)}
                                    if(group.wallpaper!=null) item {
                                        GroupAppearanceRemoval(stringResource(LocalizedStrings.ui_remove_the_background),!busy) {
                                            confirmation="clearWallpaper" to ""
                                        }
                                    }
                                    item {MenuOption(Icons.Outlined.Edit,stringResource(LocalizedStrings.extra_group_status),groupStatusText.ifBlank { stringResource(LocalizedStrings.group_status_hint) },{statusText=group.status;statusEdit=true},!busy)}
                                }
                                if(management==GroupSection.Members) {
                                item("invite-members") {
                                    MenuOption(Icons.Outlined.PersonAdd,stringResource(LocalizedStrings.group_invite_members),stringResource(LocalizedStrings.group_pick_contacts),{inviteMembers=true},!busy)
                                }
                                if(admin) item("group-public-invitation") {
                                    val count=applications.size
                                    MenuOption(Icons.Outlined.Link,"Ссылка и QR для вступления",
                                        if(count==0) "Создать ссылку и управлять заявками" else "Ожидают рассмотрения: $count",
                                        {publicInvitationOpen=true},!busy)
                                }
                                val proposals=group.invitationProposals.filter {
                                    (admin || it.proposer==repo.identity.id) &&
                                        (it.status==GroupProposalStatus.WAITING || it.status==GroupProposalStatus.SENT)
                                }.asReversed()
                                if(proposals.isNotEmpty()) item("invite-proposals") {
                                    Text(stringResource(LocalizedStrings.group_proposals),style=MaterialTheme.typography.titleMedium)
                                }
                                items(proposals,key={ "proposal-${it.id}" }) { proposal ->
                                    val shape=RoundedCornerShape(18.dp)
                                    Surface(Modifier.animateItem().cardBackdrop(shape),shape=shape,
                                        color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                                        Column(Modifier.fillMaxWidth().padding(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                            Text(proposal.name,style=MaterialTheme.typography.titleSmall)
                                            Text(stringResource(LocalizedStrings.group_proposal_by,name(proposal.proposer)),
                                                style=MaterialTheme.typography.bodySmall)
                                            Text(stringResource(proposal.status.label()),style=MaterialTheme.typography.bodySmall)
                                            if(proposal.status==GroupProposalStatus.WAITING) {
                                                if(admin) {
                                                    val known=state.peers.any { it.id==proposal.target }
                                                    val relay=proposal.relayAvailable && state.diskUrl.isNotEmpty()
                                                    val allowed=(known || relay) &&
                                                        proposal.target !in group.members && proposal.target !in group.pending &&
                                                        group.members.size+group.pending.size<GROUP_SIZE_LIMIT
                                                    if(!known && !relay) {
                                                        Text(stringResource(LocalizedStrings.group_relay_needs_disk),
                                                            style=MaterialTheme.typography.bodySmall)
                                                    }
                                                    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                                        Button(onClick={run { repo.decideGroupInviteProposal(group.id,proposal.id,true) }},
                                                            enabled=!busy && allowed) { Text(stringResource(LocalizedStrings.group_proposal_approve)) }
                                                        FilledTonalButton(onClick={run { repo.decideGroupInviteProposal(group.id,proposal.id,false) }},
                                                            enabled=!busy) { Text(stringResource(LocalizedStrings.group_proposal_reject)) }
                                                    }
                                                } else GroupAppearanceRemoval(stringResource(LocalizedStrings.group_proposal_withdraw),!busy) {
                                                    run { repo.withdrawGroupInviteProposal(group.id,proposal.id) }
                                                }
                                            }
                                        }
                                    }
                                }
                                item {Text(stringResource(LocalizedStrings.ui_participants)+group.members.size,Modifier.padding(top=12.dp),style=MaterialTheme.typography.titleLarge)}
                                val requestIds=contactApplicants.toSet()
                                val orderedMembers=group.members.sortedWith(compareBy<String> { it !in requestIds }
                                    .thenBy { it!=group.admin }.thenBy(::name))
                                items(orderedMembers,key={it}) { actor ->
                                    val contact=state.peers.any { it.id==actor }
                                    val incoming = actor in requestIds
                                    val canRequest = actor != repo.identity.id && !busy &&
                                        (state.canNotifyGroupLeave(group, repo.identity.id) ||
                                            state.canSendGroupContactDirect(group,repo.identity.id,actor) ||
                                            admin && group.scopedInvitationPeer(repo.identity.id, actor) != null)
                                    val tapContact = { confirmation = (if (incoming) "contactAccept" else "contactAsk") to actor }
                                    val shape=RoundedCornerShape(18.dp)
                                    Surface(modifier=Modifier.animateItem().cardBackdrop(shape).clip(shape).then(
                                        when {
                                            contact -> Modifier.clickable { openPeer(actor) }
                                            canRequest -> Modifier.clickable(onClick = tapContact)
                                            else -> Modifier
                                        }),
                                        shape=shape,color=frostedTint(MaterialTheme.colorScheme.surfaceContainer)) {
                                        Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                            Avatar(name(actor),photo=if(actor==repo.identity.id) state.avatar else state.peers.find {it.id==actor}?.avatar.orEmpty(),size=40.dp,actor=actor.takeUnless {it==repo.identity.id})
                                            Column(Modifier.weight(1f)) {
                                                Text(name(actor),style=MaterialTheme.typography.titleMedium)
                                                val original=state.peers.firstOrNull { it.id==actor }?.name
                                                if(original!=null && original!=name(actor)) Text(original,style=MaterialTheme.typography.bodySmall)
                                                if ((!contact || incoming) && canRequest) {
                                                    val pending=actor in group.requestedContacts
                                                    val label=when {
                                                        incoming -> stringResource(LocalizedStrings.group_accept_request)
                                                        pending || original!=null -> stringResource(LocalizedStrings.group_resend_contact_request)
                                                        else -> stringResource(LocalizedStrings.group_add_contact)
                                                    }
                                                    if(incoming) FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                                        Button(onClick=tapContact,enabled=canRequest,shape=RoundedCornerShape(14.dp)) {Text(label)}
                                                        Button(onClick={ run { repo.declineGroupContact(group.id,actor) } },
                                                            enabled=!busy,shape=RoundedCornerShape(14.dp),
                                                            colors=ButtonDefaults.buttonColors(
                                                                containerColor=MaterialTheme.colorScheme.error,
                                                                contentColor=MaterialTheme.colorScheme.onError)) {
                                                            Text(stringResource(LocalizedStrings.group_decline_contact_request))
                                                        }
                                                    }
                                                    else {
                                                        if(pending) Text(stringResource(LocalizedStrings.group_request_sent),style=MaterialTheme.typography.bodySmall)
                                                        val colors=MaterialTheme.colorScheme
                                                        OutlinedButton(
                                                            onClick = tapContact,
                                                            shape = RoundedCornerShape(50),
                                                            border = BorderStroke(1.dp, colors.primary.copy(alpha = .45f)),
                                                            colors = ButtonDefaults.outlinedButtonColors(
                                                                containerColor = popupControlFill(colors.surfaceContainer,colors.onSurface)
                                                                    .copy(alpha=if(useLightControlTransparency()) .92f else 1f),
                                                                contentColor = colors.onSurface
                                                            ),
                                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                                        ) {
                                                            Icon(
                                                                if (pending) Icons.Outlined.Refresh else Icons.Outlined.PersonAdd,
                                                                contentDescription = null,
                                                                modifier = Modifier.size(16.dp)
                                                            )
                                                            Spacer(Modifier.width(6.dp))
                                                            Text(label, style = MaterialTheme.typography.labelMedium)
                                                        }
                                                        if(pending) GroupAppearanceRemoval(stringResource(LocalizedStrings.group_proposal_withdraw),!busy) {
                                                            run { repo.withdrawGroupContact(group.id,actor) }
                                                        }
                                                    }
                                                }
                                                if(actor==group.admin) Text(stringResource(LocalizedStrings.ui_administrator),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            if(admin && actor!=group.admin) IconButton(onClick={confirmation="kick" to actor}) {Icon(Icons.Outlined.PersonRemove,stringResource(LocalizedStrings.ui_delete)+name(actor))}
                                        }
                                    }
                                }
                                if(group.pending.isNotEmpty()) {
                                    item {Text(stringResource(LocalizedStrings.ui_invited)+group.pending.size,style=MaterialTheme.typography.titleMedium)}
                                    items(group.pending.sortedBy(::name),key={"pending-"+it}) { actor ->
                                        Column(Modifier.animateItem().padding(horizontal=12.dp,vertical=6.dp)) {
                                            Text(name(actor))
                                            if(admin && (state.peers.any { it.id==actor } || group.invitationProposals.any {
                                                    it.target==actor && it.relayVersion>0 && it.status==GroupProposalStatus.SENT
                                                })) {
                                                var sending by remember { mutableStateOf(false) }
                                                FilledTonalButton(onClick={
                                                    if(!sending) {
                                                        sending=true
                                                        remindDiskSignIn()
                                                        scope.launch {
                                                            try { repo.resendGroupInvitation(group.id,actor,uploads) }
                                                            catch(e:kotlinx.coroutines.CancellationException) { throw e }
                                                            catch(e:Exception) { error=e.localizedMessage.orEmpty() }
                                                            finally { sending=false }
                                                        }
                                                    }
                                                }) {
                                                    Text(stringResource(LocalizedStrings.group_resend_invitation))
                                                }
                                            }
                                            if(admin) {
                                                FilledTonalButton(onClick={confirmation="revokeInvite" to actor},enabled=!busy,
                                                    colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,
                                                        contentColor=MaterialTheme.colorScheme.onErrorContainer)) {
                                                    Text(stringResource(LocalizedStrings.revoke_group_invitation))
                                                }
                                            }
                                        }
                                    }
                                }
                                }
                                if((admin && management==GroupSection.Info) || (!admin && management==GroupSection.Members && repo.identity.id in group.members)) item("group-exit") {
                                    FilledTonalButton(
                                        onClick={confirmation=(if(admin) "delete" else "leave") to ""},
                                        modifier=Modifier.fillMaxWidth().padding(top=14.dp),
                                        enabled=!busy,shape=RoundedCornerShape(18.dp),
                                        colors=ButtonDefaults.filledTonalButtonColors(
                                            containerColor=MaterialTheme.colorScheme.errorContainer,
                                            contentColor=MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    ) {
                                        Icon(if(admin) Icons.Outlined.DeleteOutline else Icons.Outlined.ExitToApp,null)
                                        Spacer(Modifier.width(10.dp))
                                        Text(stringResource(if(admin) LocalizedStrings.ui_delete_the_team else LocalizedStrings.ui_leave_the_group))
                                    }
                                }
                            }
                            if(inviteMembers) {
                                val waiting=group.invitationProposals.filter { it.proposer==repo.identity.id &&
                                    it.status==GroupProposalStatus.WAITING }.map { it.target }.toSet()
                                val eligible=state.peers.filter { it.id !in group.members && it.id !in group.pending && it.id !in waiting }
                                val remaining=(GROUP_SIZE_LIMIT-group.members.size-group.pending.size).coerceAtLeast(0)
                                GroupInviteDialog(eligible,if(admin) remaining else minOf(remaining,(10-waiting.size).coerceAtLeast(0)),
                                    {inviteMembers=false},propose=!admin,backdrop=headerBackdrop) { ids ->
                                    remindDiskSignIn()
                                    run {
                                        if(admin) repo.inviteGroupMembers(group.id,ids) else repo.proposeGroupInvite(group.id,ids)
                                    }
                                }
                            }
                            if(statusEdit) FrostedAlertDialog(
                                onDismissRequest={statusEdit=false},title={Text(stringResource(LocalizedStrings.ui_group_status))},
                                text={ Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(statusText,{statusText=it.take(80)},singleLine=true,placeholder={Text(stringResource(LocalizedStrings.ui_enter_the_status))})
                                    MacroVariablePicker(state) { statusText=statusText.appendMacroToken(it,80) }
                                } },
                                confirmButton={Button(onClick={run {repo.groupAction(group.id,"status",statusText.trim());statusEdit=false}}) {Text(stringResource(LocalizedStrings.ui_save))}},
                                dismissButton={FilledTonalButton(onClick={statusEdit=false}) {Text(stringResource(LocalizedStrings.ui_cancellation))}}
                            )
                        } else {
                            val scroll=chatList
                            LaunchedEffect(openApplications,section) {
                                if(!openApplications || !canReviewApplications || section!=GroupSection.Chat) return@LaunchedEffect
                                autoScrolling=true
                                try {
                                    scroll.scrollToItem(firstApplicationIndex)
                                    follow=applications.isEmpty() || !scroll.canScrollForward
                                    if(applications.isEmpty()) run { groupJoinClient.refresh(group.id) }
                                } finally { autoScrolling=false }
                                onApplicationsOpened()
                            }
                            LoadOlderHistory(window,scroll)
                            val mediaWork=rememberHistoryMediaWork(scroll,state.scrollMediaMode)
                            PinJumpEffect(pins,navigationRows,scroll,jump={ window.jump(scroll,it,fullTimeline.size) }) { follow=false }
                            val visibleRows=rememberVisibleHistoryRows(scroll)
                            val pendingReactions=state.unreadReactions[group.id].orEmpty()
                            val reactionRows=remember(timeline,pendingReactions.isNotEmpty()) {
                                if(pendingReactions.isEmpty()) emptyMap() else timeline.associateBy(::groupTimelineKey)
                            }
                            val showJumpButtons=!leaving && !pins.listing && selected.isEmpty()
                            val readingVisible=active && groupEntered && !leaving && section==GroupSection.Chat && historyUncovered
                            val canReadHistory=readingVisible && showJumpButtons && chosen.isEmpty() && !picking && !showAttachments
                            val newReactions=offscreenReactions(repo,group.id,scroll,
                                pendingReactions.filter { it.message in timelineIndexes },
                                canReadHistory,historyTopOverlap,bottomOverlap) { key ->
                                reactionRows[key].orEmpty().map { it.id }
                            }
                            val delayedAttachments=rememberDelayedAttachments(group.id,canReadHistory,
                                isPresent={ it in timelineIndexes },
                                visibleIds={ scroll.layoutInfo.visibleItemsInfo.flatMap { item -> timeline.getOrNull(item.index).orEmpty().map { it.id } }.toSet() })
                            val jumpInset=historyJumpInset(!pins.listing,newReactions.size,delayedAttachments.size)
                            val currentUnread by rememberUpdatedState(state.groupUnread[group.id].orEmpty())
                            val currentTimeline by rememberUpdatedState(timeline)
                            LaunchedEffect(group.id,scroll,canReadHistory,lifecycle) {
                                if(!canReadHistory) return@LaunchedEffect
                                lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                                    snapshotFlow {
                                        val unread=currentUnread
                                        if(unread.isEmpty()) return@snapshotFlow emptySet()
                                        val rows=currentTimeline
                                        val visible=scroll.layoutInfo.visibleItemsInfo
                                        val tailKey=rows.lastOrNull()?.let(::groupTimelineKey)
                                        if(!scroll.isScrollInProgress && !scroll.canScrollForward &&
                                            visible.any { it.key==tailKey }) unread
                                        else buildSet {
                                            for(item in visible) {
                                                val row=rows.getOrNull(item.index) ?: continue
                                                if(groupTimelineKey(row)==item.key) {
                                                    row.forEach { if(it.id in unread) add(it.id) }
                                                }
                                            }
                                        }
                                    }.collect { ids -> if(ids.isNotEmpty()) repo.seeGroupMessages(group.id,ids) }
                                }
                            }
                            val circleIds=remember(group.lines) {
                                group.lines.mapNotNull { line -> line.id.takeIf { line.attachment?.isVideoCircle==true } }.toSet()
                            }
                            var recordingCircle by remember(group.id) { mutableStateOf(false) }
                            var expandingRadio by remember(group.id) { mutableStateOf<String?>(null) }
                            val radioAnchor=remember(group.id) { RadioScrollAnchor() }
                            val replyMotion=remember(group.id) { ReplySwipeMotion(historyManaged=true) }
                            val tailCircle=timeline.lastOrNull()?.let(::groupTimelineKey)?.takeIf { follow && it in circleIds }
                            val circleScrollSelection=remember(scroll) { CircleScrollSelection() }
                             val autoplayCircle=rememberCircleAutoplay(scroll,circleIds,tailCircle,recordingCircle,circleScrollSelection)
                            var preparing by remember { mutableStateOf(false) }
                            var oversized by remember { mutableStateOf<app.submarine.data.AttachmentTooLarge?>(null) }
                            ImportFeedback(preparing,oversized,historyBackdrop=scrolledBackdrop,
                                onDismiss={oversized=null},share={ file -> oversized=null; shareLarge(file.uri,group.id) })
                            fun importFiles(uris:List<android.net.Uri>) { picking=false; if(uris.isNotEmpty()) run {
                                require(attachments.size+uris.size<=10) {"Выберите до 10 вложений"}
                                preparing=true
                                try { attachments+=uris.map {repo.importFile(it)} } catch(e:app.submarine.data.AttachmentTooLarge) { oversized=e } finally { preparing=false }
                            } }
                            val documents=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(),::importFiles)
                            val photos=rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10),::importFiles)
                            if(picking) RecentPhotoSheet(busy,{picking=false},::importFiles,{picking=false;documents.launch(arrayOf("*/*"))},{picking=false;photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))},onLarge={picking=false;chooseLarge(group.id)},scrolledBackdrop=scrolledBackdrop)
                            LaunchedEffect(scroll) {
                                var wasScrolling=false
                                snapshotFlow { scroll.isScrollInProgress to scroll.canScrollForward }.collect { (moving, more) ->
                                    if(!autoScrolling) {
                                        if(moving || wasScrolling) follow=!more
                                        if(!more) pendingNew=emptySet()
                                    }
                                    wasScrolling=moving && !autoScrolling
                                }
                            }
                            LaunchedEffect(group.lines) {
                                val added=group.lines.filter { it.id !in knownIds && !it.system }
                                knownIds=lineIndexes.keys.toSet()
                                if(added.any { it.author==repo.identity.id }) {
                                    if(!sendViewport.finish()) return@LaunchedEffect
                                    pins.close()
                                    expandingRadio=null
                                    radioAnchor.stop()
                                    val wasFollowing=follow
                                    follow=true
                                    pendingNew=emptySet()
                                    if(!wasFollowing) scrollRequest++
                                } else {
                                    pendingNew=if(follow && pins.selected==null && !pins.listing) emptySet()
                                        else pendingNew.intersect(knownIds)+added.map { it.id }
                                }
                            }
                            LaunchedEffect(scroll,scrollRequest,tailIndex,openApplications) {
                                val request=scrollRequest
                                if(request==0 || openApplications) return@LaunchedEffect
                                autoScrolling=true
                                try {
                                    scroll.scrollToSentTail(tailIndex)
                                    follow=true
                                    if(scrollRequest==request) scrollRequest=0
                                } finally { autoScrolling=false }
                            }
                            LaunchedEffect(scroll,tailIndex,openApplications) {
                                scroll.followGrowingTail(tailIndex) { !openApplications && !autoScrolling && follow && pins.selected==null && !pins.listing }
                            }
                            VpnNoticePane(group.id,active && groupEntered && !leaving,Modifier.weight(1f).fillMaxWidth()) {
                            val historyOverscroll=rememberBackdropOverscroll(scrolledBackdrop)
                            val joinedBackdrop=rememberJoinedMessageBackdrop(ranges!=null)
                            CompositionLocalProvider(LocalPauseAttachmentAnimations provides recordingCircle,LocalHistoryMediaWork provides mediaWork,
                                LocalCircleScrollSelection provides circleScrollSelection,LocalJoinedMessageBackdrop provides joinedBackdrop) {
                             LazyColumn(Modifier.fillMaxSize().underlapScrollPanels(overlap,topOverlap=historyTopOverlap,bottomOverlap=bottomOverlap)
                                .placeBackdropOverscroll(historyOverscroll).recordJoinedMessageBackdrop(joinedBackdrop)
                                .captureScrolledBackdrop(scrolledBackdrop,header=headerEdge.takeIf { overlap>=52.dp && !deepFloatingHeader }) {
                                    requestNoticeBounds.takeIf { noticeVisible }
                                }
                                .trackCircleScrollSelection(circleScrollSelection).revealMeasuredHistory(scroll).followComposer(scroll,tailIndex,sendViewport).anchorRadio(scroll,radioAnchor)
                                .replySwipeHistory(replyMotion)
                                .scrollDecoration(scroll,true,topFade=historyTopOverlap,
                                    bottomFade=bottomOverlap.takeIf { it>0.dp } ?: 22.dp,
                                    topFadePlateau=0f,bottomFadePlateau=if(bottomOverlap>0.dp) 0f else .44f,smoothBottom=true),
                                state=scroll,overscrollEffect=historyOverscroll,contentPadding=PaddingValues(
                                    start=12.dp,end=12.dp,top=12.dp+historyTopOverlap,bottom=12.dp+bottomOverlap+jumpInset)) { itemsIndexed(timeline,key={_,row -> groupTimelineKey(row)},contentType={ _,row ->
                                    when {
                                        row.first().album!=null -> "album"
                                        incomingHints.any { it.id==row.first().id } -> PENDING_INCOMING_ROW
                                        row.size>1 -> "album"
                                        row.first().system -> "notice"
                                        else -> row.first().attachment?.mime ?: "text"
                                    }
                                }) { rowIndex,row ->
                                val line=row.first()
                                val rowKey=groupTimelineKey(row)
                                val rowVisible by remember(rowIndex,visibleRows) { derivedStateOf(structuralEqualityPolicy()) { rowIndex in visibleRows.value } }
                                val mine=line.author==repo.identity.id
                                val hint=rememberRowHandoff(rowKey,line.id,incomingHints,initialHints)
                                IncomingBubbleHandoff(hint) {
                                val reveal=if(hint==null) Modifier.expandNewRow(rowKey,appended) else Modifier
                                fun jumpTo(id:String) {
                                    timelineIndexes[id]?.let { index -> pins.reveal(id,index) }
                                }
                                fun routeMarkers(id:String):List<MessageTransportMarker> {
                                    if(!state.showDirectDeliveryIndicator || !mine) return emptyList()
                                    val ids=deliveryPackets[id].orEmpty()
                                    // Each recipient has its own packet. A pending direct transfer has no confirmed route yet.
                                    return ids.mapNotNull { packet ->
                                        outgoingTransportMarker(state.messageRoutes[packet],packet in uploads,directlySent=false)
                                    }.distinct()
                                }
                                if(row.size>1 || row.first().photoLayout(group).isNotEmpty()) {
                                    val photoMessages=remember(row,group) { row.map { it.asMessage(group) } }
                                    val measure=Modifier.dancerTarget(rowKey).then(if(rowIndex==timeline.lastIndex) Modifier.onGloballyPositioned { lastBounds=it.boundsInWindow() } else Modifier)
                                        .trackVideoAnchor(row.filter { it.attachment?.let { file -> file.mime.startsWith("video/") && !file.isVideoCircle }==true }
                                            .map { it.id },mine)
                                    val reply=row.firstNotNullOfOrNull { group.replies[it.id] }
                                    Box(reveal.padding(top=if(rowIndex==0) 0.dp else 6.dp)) {
                                        AlbumBubble(repo,photoMessages,rowVisible,
                                            menu={ chosen=it.base.id },open=open,select={ toggleLine(it.base.id) },save=save,selected=selected,
                                            mode=state.deliveryMode,modifier=measure,highlight=pins.highlight,mine=mine,
                                            deliveryFor={ stages[it.base.id]?.label },sendingFor={ sending(it.base.id) },
                                            commonDelivery=row.mapNotNull { stages[it.id] }.minOrNull()?.label,
                                            actorName=::name,captionMessageId=row.firstOrNull { it.album?.position==0 }?.id,headerEdge=bubbleShadeEdge,
                                            bubbleTint=if(mine) state.outgoingBubbleTint else state.incomingBubbleTint,
                                            swipeReply=if(selected.isEmpty() && editingLine==null) { message -> row.firstOrNull { it.id==message.base.id }?.let(::beginReply) } else null,
                                            replyMotion=replyMotion,
                                            albumRoutes=row.flatMap { routeMarkers(it.id) }.distinct(),transportFor={ routeMarkers(it.base.id).singleOrNull() },showTransport=state.showDirectDeliveryIndicator,header={
                                                if(!mine) Text(name(line.author),style=MaterialTheme.typography.labelMedium,
                                                    color=nickColor(line.author,MaterialTheme.colorScheme.surfaceContainer,MaterialTheme.colorScheme.primary))
                                                if(reply!=null) GroupQuotedMessage(repo,group,reply,name(reply.author),rowVisible) { jumpTo(reply.messageId) }
                                            })
                                    }
                                    return@IncomingBubbleHandoff
                                }
                                if(line.system) {
                                    GroupMembershipNotice(line,reveal)
                                    return@IncomingBubbleHandoff
                                }
                                val index=lineIndexes.getValue(line.id)
                                val origin=line.attachmentOwner(group)
                                val layout=ranges?.get(index)
                                val run=layout?.rows
                                val joinedBubble=run?.let { JoinedBubble(group.lines[it.first].id,line.id) }
                                val runWidth=layout?.width ?: 0
                                val joinAbove=seamAt(index)
                                val tightTop=joinAbove && !state.showEachMessageTime
                                val joinBelow=seamAt(index+1)
                                val tightBottom=joinBelow && !state.showEachMessageTime
                                val gap by androidx.compose.animation.core.animateDpAsState(if(index==0 || joinAbove) 0.dp else 6.dp,androidx.compose.animation.core.tween(220),label="Group message spacing")
                                Box(Modifier.fillMaxWidth().then(reveal).padding(top=gap)) {
                                fun neighbourWidth(i:Int)=group.lines.getOrNull(i)?.takeIf { it.author==line.author && (it.id in group.forwardedLines)==(line.id in group.forwardedLines) }?.let { displayedWidths[it.id] }
                                val shape=messageBubbleShape(state.bubbleStyle,mine,displayedWidths[line.id],
                                    neighbourWidth(index-1),neighbourWidth(index+1),joinAbove=joinAbove,joinBelow=joinBelow)
                                val measure=Modifier.dancerTarget(rowKey).then(if(rowIndex==timeline.lastIndex && (SharedAudio.fileId!=null || LocalPlayerObstacles.current?.videoOpen==true)) Modifier.onGloballyPositioned { lastBounds=it.boundsInWindow() } else Modifier).onSizeChanged {
                                    measurements.displayed[line.id]=it.width
                                }.trackVideoAnchor(listOfNotNull(line.id.takeIf {
                                    line.attachment?.let { file -> file.mime.startsWith("video/") && !file.isVideoCircle }==true
                                }),mine)
                                val zoom=LocalMessageZoom.current
                                val hold:()->Unit={
                                    if(zoom!=null && selected.isEmpty()) { zoom.focused=line.id; chosen=line.id }
                                    else toggleLine(line.id)
                                }
                                val bareCircle=line.attachment?.isVideoCircle==true
                                val messageIndication=if(bareCircle) null else LocalIndication.current
                                Row(Modifier.fillMaxWidth().clip(shape).combinedClickable(interactionSource=null,indication=messageIndication,
                                    onLongClick=hold,onClick={if(selected.isEmpty()) chosen=line.id else toggleLine(line.id)}),horizontalArrangement=if(mine) Arrangement.End else Arrangement.Start) {
                                val base=if(mine) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer
                                val messageColor=messageBubbleColor(base,if(mine) state.outgoingBubbleTint else state.incomingBubbleTint)
                                val bubbleBackdrop=if(bareCircle) Modifier else Modifier.messageHeaderShade(bubbleShadeEdge,shape).messageBackdrop(shape,joinAbove,joinBelow,joinedBubble)
                                val reactions=group.reactions[line.id].orEmpty()
                                CompositionLocalProvider(LocalMessageSurface provides messageColor, LocalBubbleTint provides (if(mine) state.outgoingBubbleTint else state.incomingBubbleTint)) {
                                MessageReactionLayout(mine,if(reactions.isEmpty()) null else { { ReactionList(reactions,::name,photo={ actor -> if(actor==repo.identity.id) repo.state.value.avatar else repo.state.value.peers.find {it.id==actor}?.avatar.orEmpty() },visible=rowVisible,replyMotion=replyMotion) { emoji -> toggleReaction(group.id,line.id,emoji) } } },inline=bareCircle) { inlineReactions ->
                                Surface(modifier=measure.widthIn(max=290.dp).replySwipe(mine,if(selected.isEmpty() && editingLine==null) { { beginReply(line) } } else null,replyMotion,run?.let { group.lines[it.first].id }).then(bubbleBackdrop).clip(shape).flashPin(pins.highlight==line.id).combinedClickable(
                                    interactionSource=null,indication=messageIndication,onClick={if(selected.isEmpty()) chosen=line.id else toggleLine(line.id)},
                                    onLongClick=hold).menuCard(line.id),shape=shape,border=if(line.id in selected) BorderStroke(1.5.dp,MaterialTheme.colorScheme.primary) else null,color=if(bareCircle) androidx.compose.ui.graphics.Color.Transparent else messageTint(if(line.id in selected) MaterialTheme.colorScheme.primaryContainer else messageColor)) {
                                        val attachmentMessage=line.attachment?.let { file ->
                                            remember(line,origin) { line.asMessage(group) }
                                        }
                                        val radio=radiogramText(line.text)
                                        MessageBubbleContent(
                                            modifier=Modifier.widthIn(max=290.dp).padding(top=androidx.compose.animation.core.animateDpAsState(if(tightTop) 1.dp else 7.dp,androidx.compose.animation.core.tween(220),label="bubbleTop").value,bottom=androidx.compose.animation.core.animateDpAsState(if(tightBottom) 1.dp else 7.dp,androidx.compose.animation.core.tween(220),label="bubbleBottom").value),
                                            floatingMetadata=bareCircle,reactionsBelowMedia=line.attachment!=null || line.id in group.replies || app.submarine.net.firstWebLink(line.text)!=null,showFooterTime=!tightBottom,
                                            animateHeight=radio==null,
                                            runWidth=runWidth,naturalWidth={ width -> measurements.natural[line.id]=width },
                                            spacing=4.dp,timestamp=if(tightBottom) null else remember(line.time) {java.text.SimpleDateFormat("HH:mm",java.util.Locale.getDefault()).format(java.util.Date(line.time))},
                                            delivery=if(!mine) null else stages[line.id]?.label,mode=state.deliveryMode,mine=mine,edited=group.lineChanges[line.id]?.text!=null,
                                            transportHistory=if(!tightBottom && !state.showEachMessageTime && run!=null)
                                                confirmedRunRoutes(routeMarkers(line.id)) {
                                                    run.flatMap { routeMarkers(group.lines[it].id) }
                                                } else routeMarkers(line.id),
                                            showTransport=state.showDirectDeliveryIndicator,
                                            saveGif=null,
                                            reactions=inlineReactions
                                        ) {
                                            if(!mine) Text(name(line.author),Modifier.nickShimmer(line.author,if(line.id in selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer),style=MaterialTheme.typography.labelMedium,color=nickColor(line.author,if(line.id in selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,MaterialTheme.colorScheme.primary))
                                            group.replies[line.id]?.let { ref ->
                                                GroupQuotedMessage(repo,group,ref,name(ref.author),rowVisible) { jumpTo(ref.messageId) }
                                            }
                                            if(line.id in group.forwardedLines) ForwardedLabel()
                                            attachmentMessage?.takeUnless {it.base.attachment?.mime==app.submarine.net.LINK_PREVIEW_MIME}?.let { message ->
                                                val file=checkNotNull(message.base.attachment)
                                                AttachmentWithSending(file,sending(line.id)) {
                                                    AttachmentPreview(repo,origin,file,messageId=line.id,visible=rowVisible,onLongPress=hold,save={ save(message) },circleBubbleVisits=circleBubbleVisits,circleAutoplay=autoplayCircle==line.id) { open(message) }
                                                }
                                            }
                                            if(line.text.isNotEmpty()) {
                                                if(radio!=null) RadiogramCard(repo.identity.id,line.id,radio,backdrop=scrolledBackdrop,
                                                    onFirstPlayback={
                                                        expandingRadio=line.id
                                                        follow=false
                                                    },anchor=radioAnchor,onTranscriptSettled={
                                                        if(expandingRadio==line.id) {
                                                            radioAnchor.stop()
                                                            expandingRadio=null
                                                            if(!scroll.isScrollInProgress && !scroll.canScrollForward) follow=true
                                                        }
                                                    })
                                                else if(contactCard(line.text)!=null) SharedContactCard(repo,line.text,line.author,group.id,selected.isNotEmpty()) {toggleLine(line.id)}
                                                else {
                                                    MessageTextWithLinkPreview(line.text)
                                                    WebLinkCard(line.text,line.attachment,repo,origin,selected.isNotEmpty()) { toggleLine(line.id) }
                                                }
                                            }
                                        }
                                    }
                                }
                                }
                                }
                                if(selected.isNotEmpty()) Box(Modifier.matchParentSize().clip(shape).combinedClickable(
                                    interactionSource=null,indication=messageIndication,onClick={toggleLine(line.id)},onLongClick={toggleLine(line.id)}))
                                }
                            }
                            }
                            pendingIncomingRows(waitingRows,appended)
                            items(applications,key={ "group-request/${it.url}/${it.request}" },contentType={ "group-request" }) { request ->
                                Row(Modifier.fillMaxWidth().animateItem().padding(top=8.dp),
                                    horizontalArrangement=Arrangement.Center) {
                                    GroupJoinRequestCard(request,enabled=!busy && selected.isEmpty(),
                                        pendingDecision=state.invitationDecisions.firstOrNull { it.review==request }) { approve ->
                                        run { groupJoinClient.decide(group.id,request,approve) }
                                    }
                                }
                            }
                            item(key="group-bottom") { Spacer(Modifier.height(1.dp)) } }
                            }
                             EmptyHistoryNotice(timeline.isEmpty() && waitingRows.isEmpty() && applications.isEmpty(),stringResource(LocalizedStrings.ui_start_a_conversation_in_a_group),
                                Modifier.align(Alignment.Center))
                            CompositionLocalProvider(LocalScrolledBackdrop provides scrolledBackdrop) {
                            val lastAuthor=group.lines.lastOrNull()?.author
                            Box(Modifier.fillMaxSize()) {
                ChatAudioMiniPlayer(lastAuthor!=null && lastAuthor!=repo.identity.id && !scroll.canScrollForward,
                    lastBounds.takeUnless { scroll.canScrollForward },visible=groupEntered && !leaving && section==GroupSection.Chat,
                    emptyHistory=group.lines.isEmpty())
                val picked=remember(group?.lines,selected) { group?.lines.orEmpty().filter {it.id in selected} }
                val single=picked.singleOrNull()
                val copyText=remember(picked) { selectedMessageText(picked.asSequence().filterNot { it.system }.map { it.text }) }
                val canEdit=single?.author==repo.identity.id && single?.attachment?.isVideoCircle!=true
                Box(Modifier.align(Alignment.TopCenter).zIndex(2f)) {
                SelectionHeaderExtension(selected.size,group?.lines?.size ?: 0,{selected=emptySet()},delete={
                    group?.let { removingLines=it.lines.filter { line -> line.id in selected } }
                },showLabels=state.showMessageActionLabels,actions={
                    if(group!=null) {
                        SelectionCopyAction(copyText) { selected=emptySet() }
                        SelectionActionSlot(single!=null) { MessageAction(stringResource(LocalizedStrings.extra_answer),Icons.AutoMirrored.Outlined.Reply,{single?.let(::beginReply)},enabled=single!=null) }
                        MessageAction(stringResource(LocalizedStrings.extra_send_it_over),Icons.AutoMirrored.Outlined.Forward,{forward(picked.map {it.asMessage(group)})},enabled=picked.size in 1..20)
                        SelectionActionSlot(canEdit) {
                            MessageAction(stringResource(LocalizedStrings.extra_change),Icons.Outlined.EditNote,{single?.let(composeState::startEdit)},enabled=canEdit)
                        }
                    }
                })
                }
                Column(Modifier.align(Alignment.TopCenter),horizontalAlignment=Alignment.CenterHorizontally) {
                if(state.showTransportNotices) {
                    val loading=waitingRows.filterNot { it.failed }
                    IncomingAttachmentProgress(!historySearch && !pins.listing && editingLine==null,
                        loading.isNotEmpty(),attachment=loading.any { it.attachment })
                }
                HistoryScrollDate(scroll,Modifier.padding(top=6.dp),
                    hidden=autoScrolling || historySearch || pins.listing || editingLine!=null) { index ->
                    timeline.getOrNull(index)?.firstOrNull()?.time
                }
                }

            }
                            val showLatest=!follow && scroll.canScrollForward && selected.isEmpty()
                            val preparingAttachment=preparing && oversized==null
                            val replyText=reply?.let { chatPreview(it.text,it.attachment) }.orEmpty()
                            val obstacles=LocalPlayerObstacles.current
                            val hasBanner=preparingAttachment || attachments.isNotEmpty() || replyText.isNotEmpty() ||
                                obstacles?.draft!=null || obstacles?.reply!=null
                            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal=12.dp,vertical=8.dp)) {
                                Column(Modifier.align(Alignment.BottomCenter).padding(horizontal=52.dp)
                                    .animateContentSize(tween(190),alignment=Alignment.BottomCenter),
                                    horizontalAlignment=Alignment.CenterHorizontally) {
                                    ReplyDraftOverlay(replyText,visible=replyText.isNotEmpty(),inline=true,
                                        modifier=Modifier.heightIn(min=48.dp),onOpen=reply?.let { target -> { timelineIndexes[target.id]?.let { index -> pins.reveal(target.id,index) } } },
                                        photo=reply?.let { target -> target.attachment?.takeIf { it.mime.startsWith("image/") }?.let { ReplyDraftPhoto(repo,target.attachmentOwner(group),it) } }) { reply=null }
                                    DraftAttachmentsOverlay(repo,attachments,clearAll={ if(!busy) attachments=emptyList() },
                                        busy=busy,inline=true,preparing=preparingAttachment,modifier=Modifier.heightIn(min=48.dp)) { file ->
                                        if(!busy) attachments=attachments.filterNot { it.id==file.id }
                                    }
                                }
                                ConversationJumpButtons(showLatest,pendingNew.size,compact=hasBanner,reactionCount=newReactions.size,
                                    showReactions=showJumpButtons,reactionsEnabled=canReadHistory && pins.temporaryTarget==null,
                                    modifier=Modifier.align(Alignment.BottomEnd),attachmentCount=delayedAttachments.size,jumpToAttachment={
                                        delayedAttachments.firstOrNull()?.let { hint -> timelineIndexes[hint.id]?.let { pins.reveal(hint.id,it) } }
                                    },jumpToReaction={
                                        newReactions.firstOrNull()?.let { reaction ->
                                            timelineIndexes[reaction.message]?.let { pins.reveal(reaction.message,it) }
                                        }
                                    }) {
                                    if(!autoScrolling) scope.launch {
                                        val target=pendingNew.mapNotNull(timelineIndexes::get).minOrNull() ?: fullTimeline.lastIndex.coerceAtLeast(0)
                                        autoScrolling=true
                                        try {
                                            if(pendingNew.isEmpty() && applications.isNotEmpty()) scroll.animateScrollToItem(firstApplicationIndex)
                                            else window.jump(scroll,target,fullTimeline.size,shortAnimation=true)
                                        }
                                        finally {
                                            autoScrolling=false
                                            follow=(applications.isEmpty() && target==fullTimeline.lastIndex) || !scroll.canScrollForward
                                            val visible=scroll.layoutInfo.visibleItemsInfo.flatMap { item ->
                                                timeline.getOrNull(item.index).orEmpty().map { it.id }
                                            }
                                            pendingNew=if(follow) emptySet() else pendingNew-visible.toSet()
                                        }
                                    }
                                }
                            }
                            videoOverlay(group.id,{ id -> visibleRows.value.any { index ->
                                timeline.getOrNull(index).orEmpty().any { it.id==id }
                            } },leaving)
                            }
                            }
                            MessageComposer(group.id,draft,{draft=it},false,reply?.let {radiogramPreview(it.text).ifBlank {it.attachment?.name.orEmpty()}}.orEmpty(),attachments,busy,{if(reply!=null) reply=null else attachments=emptyList()},{picking=true},{ radio ->
                                sendViewport.start(chatList,follow && pins.selected==null && !pins.listing)
                                val outgoing=draft; val files=attachments
                                remindDiskSignIn()
                                run {
                                    repo.sendGroup(group.id,outgoing,files,reply?.id,radiogram=radio)
                                    reply=null; draft=""; attachments=emptyList()
                                }
                            },limit=3000,repo=repo,groupMacros=true,replyId=reply?.id,onVideoRecordingChanged={recordingCircle=it},showDraftOverlay=false,showReplyOverlay=false,panelOpacity=if(hasWallpaper) state.conversationPanelOpacity else 0f,sendCircle={ file ->
                                remindDiskSignIn()
                                try { repo.sendGroup(group.id,"",listOf(file)) }
                                catch(e:GroupRouteNotReady) {
                                    if(attachments.size>=10) throw e
                                    attachments=attachments+file
                                    error=e.localizedMessage.orEmpty()
                                }
                            },preparing=preparing && oversized==null,clearAttachments={attachments=emptyList()},attachmentPickerOpen=picking,discardAttachment={ voice -> attachments=attachments.filterNot { it.id==voice.id } },onGif={attachments=(attachments+it).take(10)},attachmentInside=state.attachmentInsideComposer,attachmentInHeader=state.attachmentShortcut,scrolledBackdrop=scrolledBackdrop,navigationInset=bottomInset,conversationWallpaper=hasWallpaper)
                        }
                        } }
                        val chosenId=chosen
                        if(chosenId.isNotEmpty()) MessageMenuDialog(stringResource(LocalizedStrings.extra_action_with_the_message),
                            group.lines.find {it.id==chosenId}?.text?.let { if(radiogramText(it)!=null) RADIOGRAM_TITLE else it }.orEmpty(),{chosen=""},historyBackdrop=scrolledBackdrop,focusId=chosenId,
                            reactions={
                                ReactionPicker(group.reactions[chosenId]?.get(repo.identity.id)) { emoji -> toggleReaction(group.id,chosenId,emoji) }
                            },primary={
                                if(state.extraQuickActions || LocalMessageZoom.current?.focused==chosenId) {
                                    group.lines.find { it.id==chosenId }?.let { line ->
                                        val editable=line.author==repo.identity.id && line.attachment?.isVideoCircle!=true
                                        PrimaryMessageCommands(
                                            edit=if(editable) ({ chosen=""; composeState.startEdit(line) }) else null,
                                            reply={ beginReply(line) },
                                            forward={ chosen=""; forward(listOf(line.asMessage(group))) },
                                            select={ chosen=""; selected=setOf(line.id) })
                                    }
                                }
                            }) {
                            group.lines.find {it.id==chosen}?.let { line ->
                                radiogramText(line.text)?.takeUnless { radioSoundRequired(context) }?.let { text ->
                                    QuickCommand("Показать текст без воспроизведения",Icons.Outlined.Visibility) {
                                        RadiogramPlayer.reveal(context,radioKey(repo.identity.id,line.id,text),text.length)
                                        chosen=""
                                    }
                                }
                                val active=group.pins[line.id]?.active==true
                                PinQuickAction(active) { chosen=""; run {repo.groupAction(group.id,"pin",(!active).toString(),line.id)} }
                                CopyMessageLinkCommand(line.text) { showNotice -> chosen=""; if(showNotice) feedback("Ссылка скопирована",true) }
                            }
                            if(state.extraQuickActions || LocalMessageZoom.current?.focused==chosenId) group.lines.find {it.id==chosen}?.let { line ->
                                QuickCommand(stringResource(LocalizedStrings.ui_delete_2),Icons.Outlined.DeleteOutline,true) { chosen=""; removingLines=listOf(line) }
                            }
                            group.lines.find {it.id==chosen}?.let { line -> line.attachment?.takeIf { it.canSaveFromQuickMenu() }?.let { file ->
                                QuickCommand(if(file.isGif && state.saveGifInCache) stringResource(LocalizedStrings.gif_library_save)
                                    else if(file.isGif) "Скачать GIF" else stringResource(LocalizedStrings.ui_save),Icons.Outlined.SaveAlt) {
                                    chosen="";save(line.asMessage(group))
                                }
                            } }
                        }
                        editingLine?.let { line ->
                            var text by composeState.editText
                            FrostedAlertDialog(onDismissRequest={leaving=true},properties=DialogProperties(dismissOnClickOutside=false),title={Text(stringResource(LocalizedStrings.ui_modify_the_communication))},
                                text={OutlinedTextField(value=text,onValueChange={text=it.take(3000)},label={Text(stringResource(LocalizedStrings.ui_text_of_the_communication))})},
                                confirmButton={
                                    val colors=MaterialTheme.colorScheme
                                    Button(enabled=!busy && text!=line.text && (text.isNotBlank() || line.attachment!=null),onClick={
                                        run {repo.groupAction(group.id,"editLine",text,line.id); selected=emptySet(); composeState.cancelEdit()}
                                    },colors=ButtonDefaults.buttonColors(
                                        disabledContainerColor=popupControlFill(colors.surfaceContainerHigh,colors.onSurface).copy(alpha=.72f),
                                        disabledContentColor=colors.onSurface.copy(alpha=.65f)
                                    )) { Text(stringResource(LocalizedStrings.ui_save)) }
                                },dismissButton={FilledTonalButton(onClick=composeState::cancelEdit) {Text(stringResource(LocalizedStrings.ui_cancellation))}})
                        }
                        if(removingLines.isNotEmpty()) {
                            FrostedAlertDialog(onDismissRequest={removingLines=emptyList()},title={Text(if(removingLines.size==1) stringResource(LocalizedStrings.group_remove_message) else stringResource(LocalizedStrings.group_remove_selected))},
                                text={Column { Text(if(everyone) "Сообщения исчезнут у всех участников." else "Сообщения исчезнут только у вас.")
                                    if(removingLines.all {it.author==repo.identity.id}) Row(Modifier.clickable {everyone=!everyone},verticalAlignment=Alignment.CenterVertically) {Checkbox(everyone,null); Text(stringResource(LocalizedStrings.ui_remove_from_all_participants))}
                                }},
                                confirmButton={Button(enabled=!busy,onClick={run {repo.removeGroupLines(group.id,removingLines.map {it.id}.toSet(),everyone); selected=emptySet(); removingLines=emptyList()}},
                                    colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error,
                                        contentColor=MaterialTheme.colorScheme.onError)) {Text(stringResource(LocalizedStrings.ui_delete_2))}},
                                dismissButton={FilledTonalButton(onClick={removingLines=emptyList()}) {Text(stringResource(LocalizedStrings.ui_cancellation))}})
                        }
                        confirmation?.let { (op,actor) -> if(op=="contactAsk" || op=="contactAccept") {
                            val accepting=op=="contactAccept"
                            MediaDialog({ confirmation=null }) { dismiss ->
                                Surface(Modifier.padding(24.dp).widthIn(max=420.dp),shape=RoundedCornerShape(26.dp),
                                    color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                                    Column(Modifier.padding(22.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                                        Text(name(actor),style=MaterialTheme.typography.titleLarge)
                                        Text(if(accepting) "Приглашение будет принято через администратора группы."
                                            else "Ваше приглашение будет передано этому участнику через администратора группы.")
                                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                                            TextButton(onClick=dismiss) {Text(stringResource(LocalizedStrings.ui_cancellation))}
                                            FilledTonalButton(enabled=!busy,onClick={
                                                run { repo.groupContact(group.id,actor,accepting); dismiss() }
                                            }) {Text(if(accepting) "Принять" else "Отправить заявку")}
                                        }
                                    }
                                }
                            }
                        } else if(op=="delete" || op=="leave") ConfirmGroupRemoval(group.title,{confirmation=null},leave=op=="leave",
                            localOnly=op=="leave" && !state.canNotifyGroupLeave(group,repo.identity.id)) {
                            confirmation=null
                            run {repo.groupAction(group.id,op)}
                        } else if(op=="clearAvatar" || op=="clearWallpaper") {
                            val label=stringResource(if(op=="clearAvatar") LocalizedStrings.ui_remove_the_avatar
                                else LocalizedStrings.ui_remove_the_background)
                            ActionConfirmationDialog(label,label,enabled=admin && !busy,close={confirmation=null},
                                destructive=true,delaySeconds=DESTRUCTIVE_CONFIRMATION_SECONDS,confirm={run {
                                    if(op=="clearAvatar") repo.groupAvatar(group.id,null) else repo.groupWallpaper(group.id,null)
                                }})
                        } else if(op=="revokeInvite") {
                            ActionConfirmationDialog(stringResource(LocalizedStrings.revoke_group_invitation_for,name(actor)),
                                confirmLabel=stringResource(LocalizedStrings.revoke_group_invitation),destructive=true,
                                enabled=!busy,close={confirmation=null},confirm={run { repo.revokeGroupInvitation(group.id,actor) }})
                        } else if(op=="kick") {
                            val label=stringResource(LocalizedStrings.group_exclude_member)
                            ActionConfirmationDialog(label,confirmLabel=label,destructive=true,backdrop=headerBackdrop,
                                centeredTitleName=name(actor),enabled=!busy,close={confirmation=null},
                                confirm={run {repo.groupAction(group.id,"kick",actor)}})
                        } }
                    }
                }
            }
            }
        }
        }
        if(section==GroupSection.Chat) AudioMiniPlayerLayer(audioPlayerOverlay,groupWindow=true)
        }
        if(active) MessageZoomOverlay()
        }
        }
    }
    }
    }
}

@Composable private fun GroupPageHost(embedded:Boolean,inlineGroup:Boolean,active:Boolean,back:()->Unit,content:@Composable ()->Unit) {
    if(embedded || inlineGroup) {
        androidx.activity.compose.BackHandler(active,onBack=back)
        if(embedded) content()
        else Box(Modifier.fillMaxSize().pointerInput(Unit) {
            // Keep the underlying contact list out of the hit path during a transparent transition.
            awaitPointerEventScope { while(true) awaitPointerEvent() }
        }) { content() }
    } else {
        Dialog(onDismissRequest=back,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
            val pets=LocalPixelPetMacro.current?.active.orEmpty()
            val taps=rememberPixelPetTaps()
            val dancer=pets.firstOrNull { it.dancer>=0 }
            val scene=remember(dancer) { if(dancer!=null) DancerScene() else null }
            CompositionLocalProvider(LocalDancerScene provides scene) {
                Box(Modifier.fillMaxSize().then(if(pets.isNotEmpty()) Modifier.observePixelPetTaps(taps) else Modifier)) {
                    content()
                    if(active) pets.forEach { pet -> key(pet) { PixelPetOverlay(pet,Modifier.matchParentSize().zIndex(21f),taps) } }
                }
            }
        }
    }
}

private val groupPortraits=android.util.LruCache<String,String>(48)

@Composable internal fun rememberGroupAvatar(repo:Repository,group:SubGroup):String {
    val file=group.avatar ?: return ""
    return key(file.sha256) { produceState(groupPortraits.get(file.sha256).orEmpty(),file.sha256) {
        if(value.isEmpty()) {
            try {
                value=android.util.Base64.encodeToString(repo.attachmentBytes(group.admin,file),android.util.Base64.NO_WRAP)
                    .also { groupPortraits.put(file.sha256,it) }
            } catch(e:kotlinx.coroutines.CancellationException) { throw e } catch(_:Exception) { }
        }
    }.value }
}

@Composable internal fun ConfirmGroupRemoval(title:String,dismiss:()->Unit,leave:Boolean=false,localOnly:Boolean=false,remove:()->Unit) {
    val duration=if(leave) DESTRUCTIVE_CONFIRMATION_SECONDS else 15
    val deadline=rememberSaveable(duration) {android.os.SystemClock.elapsedRealtime()+duration*1000L}
    var seconds by remember(duration) {mutableIntStateOf(duration)}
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
                        Text(stringResource(LocalizedStrings.ui_leaving_the_band),style=MaterialTheme.typography.headlineSmall)
                        Text(stringResource(if(localOnly) LocalizedStrings.group_leave_local_notice
                            else LocalizedStrings.ui_you_will_no_longer_receive_messages_from,title),
                            style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        val progress by androidx.compose.animation.core.animateFloatAsState(
                            1f-seconds.toFloat()/duration,tween(300),label="leaveCountdown")
                        LinearProgressIndicator(progress={progress},drawStopIndicator={},modifier=Modifier.fillMaxWidth().padding(vertical=4.dp),
                            color=MaterialTheme.colorScheme.error)
                        Button(onClick={finish(false)},enabled=visibility.targetState,modifier=Modifier.fillMaxWidth()) {
                            Text(stringResource(LocalizedStrings.ui_stay_in_the_group))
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
    FrostedAlertDialog(onDismissRequest=dismiss,icon={Icon(Icons.Outlined.DeleteOutline,null,tint=MaterialTheme.colorScheme.error)},title={Text(stringResource(LocalizedStrings.ui_delete_the_band))},text={Text(stringResource(LocalizedStrings.ui_1_s_will_be_removed_from_all, title))},
        confirmButton={TextButton(enabled=seconds==0,onClick={if(android.os.SystemClock.elapsedRealtime()>=deadline) remove()}) {Text(if(seconds>0) stringResource(LocalizedStrings.delete_confirmation_countdown,seconds) else "Удалить у всех")}},
        dismissButton={TextButton(onClick=dismiss){Text(stringResource(LocalizedStrings.ui_cancellation))}})
}

private fun GroupProposalStatus.label()=when(this) {
    GroupProposalStatus.WAITING -> LocalizedStrings.group_proposal_waiting
    GroupProposalStatus.SENT -> LocalizedStrings.group_proposal_sent
    GroupProposalStatus.REJECTED -> LocalizedStrings.group_proposal_rejected
    GroupProposalStatus.WITHDRAWN -> LocalizedStrings.group_proposal_withdrawn
    GroupProposalStatus.ACCEPTED -> LocalizedStrings.group_proposal_accepted
    GroupProposalStatus.DECLINED -> LocalizedStrings.group_proposal_declined
    GroupProposalStatus.REVOKED -> LocalizedStrings.group_proposal_revoked
}

@Composable private fun GroupInviteDialog(peers:List<Peer>,remaining:Int,close:()->Unit,propose:Boolean=false,
    backdrop:ScrolledBackdrop?=null,invite:(Set<String>)->Unit) {
    var selected by remember { mutableStateOf(setOf<String>()) }
    val targets=selected.intersect(peers.map { it.id }.toSet())
    ActionConfirmationDialog(stringResource(LocalizedStrings.group_invite_members),
        confirmLabel=if(propose) stringResource(LocalizedStrings.group_proposal_send) else
            if(targets.size==1) "Отправить приглашение" else "Отправить приглашения",
        enabled=targets.isNotEmpty() && targets.size<=remaining,close=close,confirm={invite(targets)},backdrop=backdrop) { interactive ->
        if(propose) Text(stringResource(LocalizedStrings.group_proposal_hint))
        if(remaining==0) Text(stringResource(LocalizedStrings.ui_the_group_will_reach_the_limit_of))
        else if(peers.isEmpty()) Text(stringResource(LocalizedStrings.ui_all_available_contacts_are_already_in_the))
        else {
            val scroll=rememberLazyListState()
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=360.dp).scrollDecoration(scroll,transparentEdges=true),state=scroll,
                verticalArrangement=Arrangement.spacedBy(6.dp)) {
                items(peers.sortedBy { it.displayName.lowercase() },key={it.id}) { peer ->
                    val checked=peer.id in targets
                    Surface(shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().clickable(enabled=interactive && (checked || targets.size<remaining)) {
                            selected=if(checked) targets-peer.id else targets+peer.id
                        }.padding(9.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            Avatar(peer.displayName,photo=peer.avatar,size=36.dp)
                            Text(peer.displayName,Modifier.weight(1f))
                            Checkbox(checked,null)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun GroupAppearanceRemoval(label:String,enabled:Boolean,onClick:()->Unit) {
    FilledTonalButton(onClick=onClick,enabled=enabled,modifier=Modifier.fillMaxWidth(),
        colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,
            contentColor=MaterialTheme.colorScheme.onErrorContainer)) { Text(label) }
}

@Composable private fun GroupMembershipNotice(line:GroupLine,modifier:Modifier) {
    Box(Modifier.fillMaxWidth().then(modifier).padding(vertical=9.dp,horizontal=14.dp),contentAlignment=Alignment.Center) {
        val shape=RoundedCornerShape(20.dp)
        Surface(modifier=Modifier.messageBackdrop(shape),shape=shape,color=messageTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Text(line.text,Modifier.padding(horizontal=13.dp,vertical=7.dp),textAlign=androidx.compose.ui.text.style.TextAlign.Center,
                color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable private fun GroupQuotedMessage(repo:Repository,group:SubGroup,reference:ReplyReference,author:String,visible:Boolean,jump:()->Unit) {
    val original=group.lines.firstOrNull { it.id==reference.messageId && it.author==reference.author }
    Surface(shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.clickable(onClick=jump)) {
        Row(Modifier.padding(8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            if(original!=null) ReplyAttachmentThumbnail(repo,original.attachmentOwner(group),original.attachment,visible)
            Column(Modifier.weight(1f,fill=false).width(IntrinsicSize.Max)) {
                QuotedAuthor(author)
                Text(original?.attachment?.let { chatPreview(reference.excerpt,it) } ?: reference.excerpt.ifBlank { reference.attachmentName },maxLines=2,overflow=TextOverflow.Ellipsis)
            }
        }
    }
}

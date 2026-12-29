package app.submarine.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.ui.graphics.graphicsLayer
import app.submarine.core.reactionSet
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.Forward
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.submarine.R
import app.submarine.core.Message
import app.submarine.data.Repository
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class ImageViewerAction(val label:Int,val icon:ImageVector,val run:()->Unit,val leavesViewer:Boolean=false)

private val viewerOutline=BorderStroke(.8.dp,Brush.linearGradient(
    0f to Color.White.copy(alpha=.16f),
    .18f to Color.White.copy(alpha=.23f),
    .48f to Color.White.copy(alpha=.09f),
    .78f to Color.White.copy(alpha=.11f),
    1f to Color.White.copy(alpha=.17f)
))

internal fun Modifier.viewerPagingFallback(swipe:((Int)->Unit)?):Modifier {
    if(swipe==null) return this
    return pointerInput(swipe) {
        var distance=0f
        detectHorizontalDragGestures(onDragStart={ distance=0f },onDragEnd={
            if(abs(distance)>48.dp.toPx()) swipe(if(distance<0f) 1 else -1)
        }) { change,delta ->
            change.consume()
            distance+=delta
        }
    }
}

@Composable internal fun <T> ImageViewer(
    pages:List<T>,initialPage:Int,pageKey:(T)->Any,close:()->Unit,
    title:@Composable (T)->String,subtitle:@Composable (T)->String,
    bookmarked:((T)->Boolean)?=null,toggleBookmark:(suspend (T,Boolean)->Unit)?=null,
    liked:(@Composable (T)->Boolean?)?=null,toggleLike:(suspend (T)->Unit)?=null,
    actions:(T,()->Unit)->List<ImageViewerAction>,
    info:@Composable (T)->Unit,
    image:@Composable (T,Boolean,((Float)->Unit)?,((Int)->Unit)?,()->Unit)->Unit
) {
    if(pages.isEmpty()) return
    val currentPages by rememberUpdatedState(pages)
    val pager=rememberPagerState(initialPage=initialPage.coerceIn(pages.indices)) { currentPages.size }
    val page=pages[pager.currentPage.coerceIn(pages.indices)]
    val scope=rememberCoroutineScope()
    var controls by remember { mutableStateOf(true) }
    var more by remember(pageKey(page)) { mutableStateOf(false) }
    var showingInfo by remember(pageKey(page)) { mutableStateOf(false) }
    var savingLike by remember { mutableStateOf(false) }
    var savingBookmark by remember { mutableStateOf(false) }
    var pendingBookmark by remember { mutableStateOf<Pair<Any,Boolean>?>(null) }
    MediaDialogWithAction(close,blurBehind=false,dimBehind=false) { active,dismiss ->
        val view=LocalView.current
        val window=(view.parent as? DialogWindowProvider)?.window
        if(window!=null) {
            DisposableEffect(window,view) {
                WindowCompat.setDecorFitsSystemWindows(window,false)
                window.statusBarColor=android.graphics.Color.TRANSPARENT
                window.navigationBarColor=android.graphics.Color.TRANSPARENT
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced=false
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced=false
                window.attributes=window.attributes.apply {
                    if(android.os.Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode=android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                val controller=WindowCompat.getInsetsController(window,view)
                controller.isAppearanceLightStatusBars=false
                controller.isAppearanceLightNavigationBars=false
                controller.systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) }
            }
            LaunchedEffect(window,controls,active) {
                val controller=WindowCompat.getInsetsController(window,view)
                if(controls || !active) controller.show(WindowInsetsCompat.Type.systemBars())
                else controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        val blur=maxOf(LocalBlurRadius.current,8f)
        val backdrop=rememberScrolledBackdrop(true)
        CompositionLocalProvider(LocalCardBackdrop provides null,LocalScrolledBackdrop provides backdrop,LocalBlurRadius provides blur) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Box(Modifier.fillMaxSize().captureScrolledBackdrop(backdrop)) {
                    HorizontalPager(pager,modifier=Modifier.fillMaxSize(),userScrollEnabled=false,beyondViewportPageCount=1,
                        key={pageKey(currentPages[it])}) { index ->
                        val item=currentPages.getOrNull(index) ?: return@HorizontalPager
                        image(item,index==pager.currentPage,{ delta -> pager.dispatchRawDelta(-delta) },{ step ->
                            scope.launch { pager.animateScrollToPage((index+step).coerceIn(currentPages.indices)) }
                        }) { controls=!controls }
                    }
                }
                SettingsFeedbackHost(noticeModifier=Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .padding(top=56.dp)) {
                val feedback=LocalSettingsFeedback.current
                val added=stringResource(R.string.image_bookmark_added)
                val removed=stringResource(R.string.image_bookmark_removed)
                val saveFailed=stringResource(R.string.image_bookmark_failed)
                AnimatedVisibility(controls,enter=fadeIn(tween(190)),exit=fadeOut(tween(170))) {
                    Column(Modifier.fillMaxWidth().background(Brush.verticalGradient(
                        0f to Color.Black.copy(alpha=.53f),
                        .55f to Color.Black.copy(alpha=.28f),
                        1f to Color.Transparent
                    ))) {
                    Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top+WindowInsetsSides.Horizontal))
                        .padding(horizontal=10.dp,vertical=6.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        ViewerPill(Modifier.weight(1f),backdrop) {
                            FilledIconButton(onClick={dismiss(null)},enabled=active,modifier=Modifier.size(42.dp),
                                colors=IconButtonDefaults.filledIconButtonColors(containerColor=Color.White.copy(alpha=.14f),contentColor=Color.White)) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack,stringResource(R.string.ui_get_back))
                            }
                            Column(Modifier.weight(1f).padding(start=8.dp,end=10.dp)) {
                                Text(title(page),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelLarge)
                                val detail=subtitle(page)
                                if(detail.isNotEmpty()) Text(detail,maxLines=1,overflow=TextOverflow.Ellipsis,
                                    color=Color.White.copy(alpha=.79f),style=MaterialTheme.typography.labelSmall)
                            }
                        }
                        ViewerPill(Modifier,backdrop) {
                            val heart=liked?.invoke(page)
                            if(heart!=null && toggleLike!=null) key(pageKey(page)) {
                                val scale=remember { androidx.compose.animation.core.Animatable(1f) }
                                val failure=stringResource(R.string.photo_reaction_error)
                                IconToggleButton(checked=heart,onCheckedChange={
                                    if(!savingLike) {
                                        savingLike=true
                                        scope.launch {
                                            try { toggleLike(page) }
                                            catch(e:CancellationException) { throw e }
                                            catch(_:Exception) { feedback(failure,false) }
                                            finally { savingLike=false }
                                        }
                                        scope.launch {
                                            scale.animateTo(if(heart) .8f else 1.26f,tween(95))
                                            scale.animateTo(1f,tween(155))
                                        }
                                    }
                                },enabled=active && !pager.isScrollInProgress,modifier=Modifier.size(42.dp)) {
                                    val label=stringResource(if(heart) R.string.photo_unlike else R.string.photo_like)
                                    Crossfade(heart,modifier=Modifier.graphicsLayer { scaleX=scale.value;scaleY=scale.value },
                                        animationSpec=tween(160),label="Photo reaction") { filled ->
                                        Icon(if(filled) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                                            label,Modifier.size(24.dp),tint=if(filled) Color(0xFFFF647F) else Color.White)
                                    }
                                }
                            }
                            if(bookmarked!=null && toggleBookmark!=null) {
                                val id=pageKey(page)
                                val stored=bookmarked(page)
                                val marked=pendingBookmark?.takeIf { it.first==id }?.second ?: stored
                                LaunchedEffect(id,stored,pendingBookmark) {
                                    if(pendingBookmark==(id to stored)) pendingBookmark=null
                                }
                                val label=stringResource(if(marked) R.string.image_remove_bookmark else R.string.image_add_bookmark)
                                IconButton(onClick={
                                    savingBookmark=true
                                    pendingBookmark=id to !marked
                                    scope.launch {
                                        try {
                                            toggleBookmark(page,!marked)
                                            feedback(if(marked) removed else added,true)
                                        } catch(e:CancellationException) { throw e }
                                        catch(_:Exception) {
                                            pendingBookmark=null
                                            feedback(saveFailed,false)
                                        }
                                        finally { savingBookmark=false }
                                    }
                                },enabled=active && !savingBookmark,modifier=Modifier.size(42.dp).semantics {
                                    contentDescription=label
                                }) {
                                    ViewerBookmarkIcon(marked)
                                }
                            }
                            Box {
                                IconButton(onClick={more=true},enabled=active,modifier=Modifier.size(42.dp)) {
                                    Icon(Icons.Outlined.MoreVert,stringResource(R.string.ui_more))
                                }
                                FrostedDropdownMenu(more,{more=false},scrolledBackdrop=backdrop,preferContent=true,
                                    border=viewerOutline) {
                                    actions(page) { showingInfo=true }.forEach { item ->
                                        DropdownMenuItem(text={Text(stringResource(item.label))},leadingIcon={Icon(item.icon,null)},onClick={
                                            more=false
                                            if(item.leavesViewer) dismiss(item.run) else item.run()
                                        })
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                    }
                }
                if(showingInfo) FrostedAlertDialog(onDismissRequest={showingInfo=false},
                    title={Text(stringResource(R.string.ui_file_information))},text={info(page)},
                    confirmButton={TextButton(onClick={showingInfo=false}) { Text(stringResource(R.string.ui_close)) }})
                }
            }
        }
    }
}

@Composable private fun ViewerBookmarkIcon(marked:Boolean) {
    val accent=lerp(Color.White,MaterialTheme.colorScheme.primary,.6f)
    Crossfade(marked,animationSpec=tween(160),label="Photo favorite") { filled ->
        Canvas(Modifier.size(24.dp)) {
            val x=size.width/24f
            val y=size.height/24f
            val bookmark=Path().apply {
                moveTo(6*x,4*y)
                lineTo(18*x,4*y)
                lineTo(18*x,21*y)
                lineTo(12*x,17*y)
                lineTo(6*x,21*y)
                close()
            }
            if(filled) drawPath(bookmark,accent)
            else drawPath(bookmark,Color.White,style=Stroke(1.7.dp.toPx(),join=StrokeJoin.Round))
        }
    }
}

@Composable private fun ViewerPill(modifier:Modifier,backdrop:ScrolledBackdrop?,content:@Composable RowScope.()->Unit) {
    Surface(modifier.height(50.dp).cardBackdrop(CircleShape,backdrop,minimumBlur=10.dp,showShine=false),shape=CircleShape,
        color=Color.Black.copy(alpha=.40f),contentColor=Color.White,border=viewerOutline) {
        Row(Modifier.padding(horizontal=4.dp),verticalAlignment=Alignment.CenterVertically,content=content)
    }
}

@Composable internal fun attachmentDate(timestamp:Long):String {
    val context=LocalContext.current
    val locale=LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val zone=ZoneId.systemDefault()
    val today=LocalDate.now(zone)
    val date=Instant.ofEpochMilli(timestamp).atZone(zone)
    val time=android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(timestamp))
    return when(date.toLocalDate()) {
        today -> stringResource(R.string.image_today_time,time)
        today.minusDays(1) -> stringResource(R.string.image_yesterday_time,time)
        else -> "${date.format(DateTimeFormatter.ofPattern(if(date.year==today.year) "d MMM" else "d MMM yyyy",locale))} $time"
    }
}

@Composable internal fun MediaViewer(repo:Repository,message:Message,close:()->Unit,save:(Message)->Unit,external:(Message)->Unit,
    pages:List<Message> = emptyList(),author:(Message)->String,
    forward:(Message)->Unit,jump:(Message)->Unit,delete:(Message)->Unit,allowSave:(Message)->Boolean={true}) {
    val file=message.base.attachment ?: return
    val context=LocalContext.current
    if(!file.mime.startsWith("image/")) {
        MediaDialogWithAction(close) { _,dismiss ->
            Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
                Box(Modifier.fillMaxSize().systemBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                        IconButton(onClick={dismiss(null)}) { Icon(Icons.AutoMirrored.Outlined.ArrowBack,stringResource(R.string.ui_get_back)) }
                        Column {
                            Text(file.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.ui_1_s_kb,file.size/1024),style=MaterialTheme.typography.labelMedium)
                        }
                    }
                    Icon(Icons.Outlined.InsertDriveFile,null,Modifier.align(Alignment.Center).size(96.dp),tint=MaterialTheme.colorScheme.primary)
                    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(20.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        Button(onClick={save(message)},modifier=Modifier.weight(1f)) { Text(stringResource(R.string.ui_save)) }
                        OutlinedButton(onClick={external(message)},modifier=Modifier.weight(1f)) { Text(stringResource(R.string.ui_open_in)) }
                    }
                }
            }
        }
        return
    }
    val photos=pages.takeIf { photos -> photos.any { it.base.id==message.base.id } } ?: listOf(message)
    val favorites by repo.state.collectAsState()
    ImageViewer(photos,photos.indexOfFirst { it.base.id==message.base.id },{it.base.id},close,
        title={stringResource(if(author(it)==repo.identity.id) R.string.image_sent else R.string.image_received)},
        subtitle={attachmentDate(it.timelineTime)},bookmarked={ it.base.id in favorites.chatFavorites[it.base.chatId].orEmpty() },
        liked={ photo ->
            val g=favorites.groups.firstOrNull { it.id==photo.base.chatId }
            if(photo.deleted || g?.closed==true || g?.invited==true) null
            else remember(favorites.events,g,photo.base.id) { "❤️" in repo.ownReaction(favorites,photo).reactionSet() }
        },
        toggleLike={ repo.reactToPhotos(listOf(it),"❤️") },
        toggleBookmark={ photo,marked -> repo.favoriteMessage(photo.base.chatId,photo.base.id,marked) },
        actions={photo,showInfo -> buildList {
            add(ImageViewerAction(R.string.ui_forward,Icons.AutoMirrored.Outlined.Forward,{forward(photo)},true))
            add(ImageViewerAction(R.string.attachments_jump,Icons.AutoMirrored.Outlined.ArrowForward,{jump(photo)},true))
            add(ImageViewerAction(R.string.ui_information,Icons.Outlined.Info,showInfo))
            add(ImageViewerAction(R.string.ui_delete_2,Icons.Outlined.DeleteOutline,{delete(photo)},true))
            if(allowSave(photo))
                add(ImageViewerAction(R.string.ui_save,Icons.Outlined.Download,{save(photo)}))
            add(ImageViewerAction(R.string.ui_open_in_another_annex,Icons.AutoMirrored.Outlined.OpenInNew,{external(photo)}))
        }},info={photo -> photo.base.attachment?.let {
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(it.name)
                Text(android.text.format.Formatter.formatFileSize(context,it.size.toLong()))
            }
        }}) { photo,visible,drag,swipe,tap ->
            photo.base.attachment?.let { attachment ->
                AttachmentPreview(repo,photo.base.origin,attachment,visible=visible,large=true,messageId=photo.base.id,
                    modifier=Modifier.fillMaxSize(),drag=drag,swipe=swipe,open=tap)
            }
        }
}

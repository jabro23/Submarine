package app.submarine

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.core.*
import app.submarine.data.AttachmentTooLarge
import app.submarine.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable private fun ShareSendingIndicator() {
    val phase by rememberInfiniteTransition(label="Share transfer").animateFloat(0f,360f,
        infiniteRepeatable(tween(1000,easing=LinearEasing)),label="rotation")
    val color=MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(30.dp)) {
        val path=androidx.compose.ui.graphics.Path()
        val radius=size.minDimension*.37f
        for(step in 0..96) {
            val angle=Math.toRadians((phase+step*270f/96f).toDouble())
            val wave=kotlin.math.sin(angle*5).toFloat()*size.minDimension*.045f
            val x=center.x+kotlin.math.cos(angle).toFloat()*(radius+wave)
            val y=center.y+kotlin.math.sin(angle).toFloat()*(radius+wave)
            if(step==0) path.moveTo(x,y) else path.lineTo(x,y)
        }
        drawPath(path,color,style=androidx.compose.ui.graphics.drawscope.Stroke(2.5.dp.toPx(),cap=androidx.compose.ui.graphics.StrokeCap.Round))
    }
}

private const val SHARE_LIMIT=10
private data class SharedContent(val text:String,val files:List<Uri>)
private fun shareContent(intent:Intent,ownAuthority:String):SharedContent? = runCatching {
    val candidates=when(intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent,Intent.EXTRA_STREAM,Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent,Intent.EXTRA_STREAM,Uri::class.java).orEmpty()
        else -> return null
    }.toMutableList()
    val clip=intent.clipData
    require(candidates.size<=SHARE_LIMIT && (clip?.itemCount ?: 0)<=SHARE_LIMIT)
    if(clip!=null) repeat(clip.itemCount) { index -> clip.getItemAt(index).uri?.let(candidates::add) }
    val files=candidates.distinct()
    require(files.size<=SHARE_LIMIT && files.all { it.scheme=="content" && it.authority!=null && it.authority!=ownAuthority })
    val text=intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.take(16_000)?.toString().orEmpty()
    SharedContent(text,files).takeIf { it.text.isNotBlank() || it.files.isNotEmpty() }
}.getOrNull()

private data class ShareDestination(val id:String,val name:String,val avatar:String,
    val group:Boolean,val activity:Long)

class ShareIntoSubmarine:ComponentActivity() {
    private lateinit var receipt:String

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        receipt=savedInstanceState?.getString("receipt") ?: newId()
        val content=shareContent(intent,"$packageName.files")
        val app=application as SubmarineApp
        setContent {
            val state by app.repository.state.collectAsStateWithLifecycle()
            val ready by app.repository.ready.collectAsStateWithLifecycle()
            val signedOut by app.profileSession.signedOut.collectAsStateWithLifecycle()
            val dark=resolvedDark(state)
            SubmarineTheme(dark,state.themePalette,state.fontScale,state.fontStyle,state.boldText) {
                AppLockGate(app.appLock) {
                    if(!ready) Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) { CircularProgressIndicator() }
                    else if(signedOut || !state.profileComplete || content==null) {
                        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
                            verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(if(content==null) R.string.share_invalid else R.string.share_profile))
                            if(content!=null) Button(onClick={startActivity(Intent(this@ShareIntoSubmarine,MainActivity::class.java))}) {
                                Text(stringResource(R.string.share_open_app))
                            }
                            TextButton(onClick=::finish) { Text(stringResource(android.R.string.cancel)) }
                        }
                    } else {
                        val self=app.repository.identity.id
                        val destinations=remember(state.peers,state.groups,state.events,self) {
                            val recent=state.events.groupingBy { it.chatId }.fold(0L) { latest,event -> maxOf(latest,event.timestamp) }
                            (state.peers.map { ShareDestination(it.id,it.displayName,it.avatar,false,recent[it.id] ?: 0) } +
                                state.groups.filter { !it.closed && !it.invited && self in it.members }.map {
                                    ShareDestination(it.id,it.title,"",true,it.lines.maxOfOrNull { line -> line.time } ?: 0)
                                }).sortedWith(compareByDescending<ShareDestination> { it.activity }.thenBy { it.name.lowercase() })
                        }
                        LaunchedEffect(state.shareReceipts) { if(receipt in state.shareReceipts) finish() }
                        val wallpaper=state.effectiveListWallpaper.ifEmpty { "$OCEAN_WALLPAPER/${state.themePalette}" }
                        val backdrop=remember { WallpaperBackdrop() }
                        val blur=state.activeInterfaceBlur()
                        CompositionLocalProvider(LocalCardBackdrop provides backdrop.takeIf { blur>0f },LocalBlurRadius provides blur,
                            LocalGlassStyle provides state.glassStyle.forDevice(),LocalGlassOutline provides state.glassOutline,
                            LocalGlassHighlight provides state.glassHighlight,
                            LocalOceanWallpaperInverse provides (if(dark) state.invertDarkOceanWallpaper else state.invertLightOceanWallpaper)) {
                            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                                SceneWallpaper(app.repository,wallpaper,brightness=state.conversationWallpaperBrightness("list",wallpaper.isOceanWallpaper),
                                    regions=backdrop.takeIf { blur>0f })
                                ShareScreen(content,destinations,send={ id,text,files,progress ->
                                    check(!app.profileSession.signedOut.value)
                                    app.repository.sendShared(id,text,files,receipt,progress)
                                })
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState:Bundle) {
        outState.putString("receipt",receipt)
        super.onSaveInstanceState(outState)
    }

    @Composable private fun ShareScreen(content:SharedContent,destinations:List<ShareDestination>,
        send:suspend (String,String,List<Uri>,(Int)->Unit)->Unit) {
        var target by rememberSaveable { mutableStateOf<String?>(null) }
        var query by rememberSaveable { mutableStateOf("") }
        var text by rememberSaveable { mutableStateOf(content.text) }
        var removed by rememberSaveable { mutableStateOf(arrayListOf<Int>()) }
        var loaded by remember { mutableIntStateOf(0) }
        var job by remember { mutableStateOf<Job?>(null) }
        var error by rememberSaveable { mutableIntStateOf(0) }
        var preview by remember { mutableStateOf<Uri?>(null) }
        val scope=rememberCoroutineScope()
        val selection=destinations.firstOrNull { it.id==target }
        val files=content.files.filterIndexed { index,_ -> index !in removed }
        val metadata by produceState<Map<Uri,Pair<String,String>?>>(emptyMap(),content.files) {
            value=withContext(Dispatchers.IO) { content.files.associateWith(::sharedMetadata) }
        }
        fun back() {
            if(job!=null) job?.cancel()
            else if(selection!=null) target=null
            else finish()
        }
        BackHandler(onBack=::back)
        val recipientsList=rememberLazyListState()
        val reviewList=rememberLazyListState()
        val filtered=remember(destinations,query) { destinations.filter { it.name.contains(query.trim(),ignoreCase=true) } }
        Scaffold(
            modifier=Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
            containerColor=Color.Transparent,contentWindowInsets=WindowInsets(0,0,0,0),
            topBar={
                Row(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    ShareGlass(Modifier,CircleShape) {
                        IconButton(onClick=::back) {
                            val label=if(selection==null) android.R.string.cancel else R.string.ui_get_back
                            Icon(if(selection==null) Icons.Outlined.Close else Icons.AutoMirrored.Outlined.ArrowBack,stringResource(label))
                        }
                    }
                    AnimatedContent(selection,Modifier.weight(1f),label="Share header") { destination ->
                        Column {
                            Text(stringResource(if(destination==null) R.string.share_choose else R.string.share_review),
                                maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleLarge)
                            if(destination!=null) Text(destination.name,maxLines=1,overflow=TextOverflow.Ellipsis,
                                color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            bottomBar={
                AnimatedVisibility(selection!=null) {
                    ShareGlass(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=8.dp)) {
                        Column(Modifier.padding(10.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            if(job!=null) {
                                if(files.isEmpty() || loaded>=files.size) Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) { ShareSendingIndicator() }
                                else {
                                    LinearProgressIndicator(progress={loaded.toFloat()/files.size},modifier=Modifier.fillMaxWidth(),drawStopIndicator={})
                                    Text(stringResource(R.string.share_import_progress,loaded,files.size))
                                }
                            }
                            if(error!=0) Text(stringResource(error),color=MaterialTheme.colorScheme.error)
                            ShareReviewActions(canSend=selection!=null && job==null && (text.isNotBlank() || files.isNotEmpty()) &&
                                (!selection.group || text.length<=3000),onCancel=::back,onSend={
                                val destination=selection ?: return@ShareReviewActions
                                loaded=0; error=0
                                job=scope.launch {
                                    try { send(destination.id,text,files) { loaded=it }; finish() }
                                    catch(e:CancellationException) { throw e }
                                    catch(_:AttachmentTooLarge) { error=R.string.share_large }
                                    catch(_:Exception) { error=R.string.share_failed }
                                    finally { job=null }
                                }
                            })
                        }
                    }
                }
            }
        ) { insets ->
            AnimatedContent(selection,Modifier.fillMaxSize().padding(insets),transitionSpec={
                val distance=if(targetState!=null) 1 else -1
                (fadeIn(tween(190))+slideInHorizontally(tween(225)) { distance*it/10 }) togetherWith
                    (fadeOut(tween(130))+slideOutHorizontally(tween(210)) { -distance*it/12 })
            },label="Share destination") { destination ->
                if(destination==null) {
                    Column(Modifier.fillMaxSize(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        ShareGlass(Modifier.fillMaxWidth().padding(horizontal=20.dp),CircleShape) {
                            TextField(query,{query=it.take(100)},Modifier.fillMaxWidth(),singleLine=true,
                                placeholder={Text(stringResource(R.string.share_search))},
                                leadingIcon={Icon(Icons.Outlined.Search,null)},colors=shareFieldColors())
                        }
                        ShareGlass(Modifier.fillMaxWidth().weight(1f).padding(horizontal=14.dp).padding(bottom=10.dp)) {
                            LazyColumn(Modifier.fillMaxSize().verticalEdgeFade(recipientsList),state=recipientsList,
                                contentPadding=PaddingValues(top=4.dp,bottom=4.dp)) {
                            items(filtered,key={it.id}) { item ->
                                Column(Modifier.fillMaxWidth().animateItem()) {
                                    Row(Modifier.fillMaxWidth().clickable {target=item.id}.padding(horizontal=14.dp,vertical=9.dp),
                                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                        if(item.group) Surface(shape=CircleShape,color=MaterialTheme.colorScheme.secondaryContainer) {
                                            Box(Modifier.size(44.dp),contentAlignment=Alignment.Center) { Icon(Icons.Outlined.Groups,null) }
                                        } else Avatar(item.name,photo=item.avatar,size=44.dp)
                                        Column(Modifier.weight(1f)) {
                                            Text(item.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)
                                            Text(stringResource(if(item.group) R.string.share_group else R.string.share_contact),
                                                color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                    if(item.id!=filtered.lastOrNull()?.id) HorizontalDivider(Modifier.padding(start=68.dp,end=14.dp),
                                        color=MaterialTheme.colorScheme.outlineVariant.copy(alpha=.42f))
                                }
                            }
                            }
                        }
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize().verticalEdgeFade(reviewList),state=reviewList,
                        contentPadding=PaddingValues(start=14.dp,end=14.dp,top=3.dp,bottom=12.dp),
                        verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        item {
                            OutlinedTextField(text,{text=it.take(if(destination.group) 3000 else 16_000)},Modifier.fillMaxWidth(),
                                enabled=job==null,minLines=3,maxLines=8,label={Text(stringResource(R.string.share_caption))},
                                shape=RoundedCornerShape(16.dp),colors=OutlinedTextFieldDefaults.colors(
                                    unfocusedContainerColor=MaterialTheme.colorScheme.surface.copy(alpha=.68f),
                                    focusedContainerColor=MaterialTheme.colorScheme.surface.copy(alpha=.78f)))
                        }
                        items(content.files.indices.filter { it !in removed },key={it}) { index ->
                            val uri=content.files[index]
                            val file=metadata[uri]
                            val image=file?.second?.startsWith("image/")==true
                            val thumbnail by produceState<android.graphics.Bitmap?>(null,uri,image) {
                                if(image) value=withContext(Dispatchers.IO) {
                                    runCatching { if(android.os.Build.VERSION.SDK_INT>=29) contentResolver.loadThumbnail(uri,android.util.Size(120,120),null) else app.submarine.data.legacyBitmap(contentResolver,uri,120) }.getOrNull()
                                }
                            }
                            Column(Modifier.fillMaxWidth().animateItem()) {
                                Row(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=7.dp),
                                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                    Surface(shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.secondaryContainer) {
                                        Box(Modifier.size(44.dp).clickable(enabled=image) { preview=uri },contentAlignment=Alignment.Center) {
                                            thumbnail?.let { Image(it.asImageBitmap(),stringResource(R.string.share_attachment),
                                                Modifier.fillMaxSize(),contentScale=ContentScale.Crop) }
                                                ?: Icon(Icons.Outlined.InsertDriveFile,null,Modifier.size(21.dp))
                                        }
                                    }
                                    Text(file?.first ?: stringResource(R.string.share_attachment),Modifier.weight(1f),maxLines=2)
                                    FilledTonalButton(enabled=job==null,onClick={removed=ArrayList(removed+index)},
                                        contentPadding=PaddingValues(horizontal=10.dp,vertical=6.dp)) {
                                        Icon(Icons.Outlined.Close,null,Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.share_remove))
                                    }
                                }
                                HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant.copy(alpha=.50f))
                            }
                        }
                    }
                }
            }
        }
        preview?.let { uri ->
            val photos=files.filter { metadata[it]?.second?.startsWith("image/")==true }
            ImageViewer(photos,photos.indexOf(uri),{it},{preview=null},
                title={metadata[it]?.first ?: stringResource(R.string.share_attachment)},subtitle={""},
                actions={photo,showInfo -> buildList {
                    add(ImageViewerAction(R.string.ui_information,Icons.Outlined.Info,showInfo))
                    if(job==null) add(ImageViewerAction(R.string.share_remove,Icons.Outlined.Close,{
                        removed=ArrayList(removed+content.files.indexOf(photo))
                    },true))
                } },
                info={ Text(metadata[it]?.first ?: stringResource(R.string.share_attachment)) }) { photo,_,drag,swipe,tap ->
                SharedPhoto(photo,drag,swipe,tap)
            }
        }
    }

    @Composable private fun ShareGlass(modifier:Modifier,shape:androidx.compose.ui.graphics.Shape=RoundedCornerShape(24.dp),content:@Composable ()->Unit) {
        Surface(modifier.clip(shape).cardBackdrop(shape),shape=shape,
            color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh,.80f),content=content)
    }

    @Composable private fun SharedPhoto(uri:Uri,drag:((Float)->Unit)?,swipe:((Int)->Unit)?,tap:()->Unit) {
        var loading by remember(uri) { mutableStateOf(true) }
        val bitmap by produceState<android.graphics.Bitmap?>(null,uri) {
            value=withContext(Dispatchers.IO) {
                runCatching {
                    if(android.os.Build.VERSION.SDK_INT < 28) app.submarine.data.legacyBitmap(contentResolver,uri, 1920) else android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(contentResolver,uri)) { decoder,info,_ ->
                        val scale=(1920f/maxOf(info.size.width,info.size.height)).coerceAtMost(1f)
                        decoder.setTargetSize((info.size.width*scale).toInt().coerceAtLeast(1),(info.size.height*scale).toInt().coerceAtLeast(1))
                    }
                }.getOrNull()
            }
            loading=false
        }
        val image=bitmap
        if(image!=null) AndroidView(factory={ ZoomImageView(it) },modifier=Modifier.fillMaxSize(),update={ view ->
            view.pageDrag=drag
            view.pageSwipe=swipe
            if((view.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap!==image)
                view.replaceImage(android.graphics.drawable.BitmapDrawable(resources,image))
            view.contentDescription=getString(R.string.share_attachment)
            view.setOnClickListener { tap() }
        }) else Box(Modifier.fillMaxSize().viewerPagingFallback(swipe).clickable(onClick=tap),contentAlignment=Alignment.Center) {
            if(loading) CircularProgressIndicator(Modifier.size(24.dp))
            else Text(stringResource(R.string.share_preview_missing),color=Color.White)
        }
    }

    @Composable private fun shareFieldColors()=TextFieldDefaults.colors(focusedContainerColor=Color.Transparent,
        unfocusedContainerColor=Color.Transparent,disabledContainerColor=Color.Transparent,
        focusedIndicatorColor=Color.Transparent,unfocusedIndicatorColor=Color.Transparent,disabledIndicatorColor=Color.Transparent)

    private fun sharedMetadata(uri:Uri):Pair<String,String>? = runCatching {
        val name=contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if(it.moveToFirst()) it.getString(0)?.take(180) else null
        }.orEmpty()
        name.ifBlank { getString(R.string.share_attachment) } to contentResolver.getType(uri).orEmpty()
    }.getOrNull()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ShareReviewActions(canSend:Boolean,onCancel:()->Unit,onSend:()->Unit) {
    val cancel=stringResource(android.R.string.cancel)
    val send=stringResource(R.string.share_send)
    val labelStyle=MaterialTheme.typography.labelLarge
    val measurer=rememberTextMeasurer()
    val labelWidths=with(LocalDensity.current) {
        val cancelWidth=measurer.measure(cancel,labelStyle,maxLines=1,softWrap=false).size.width.toDp()
        val sendWidth=measurer.measure(send,labelStyle,maxLines=1,softWrap=false).size.width.toDp()
        maxOf(cancelWidth,sendWidth+24.dp)
    }
    val spacing=10.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val buttonWidth=maxOf(ButtonDefaults.MinWidth,labelWidths+24.dp)
        FlowRow(Modifier.fillMaxWidth(),maxItemsInEachRow=if(maxWidth>=buttonWidth*2+spacing) 2 else 1,
            horizontalArrangement=Arrangement.spacedBy(spacing),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            val padding=PaddingValues(horizontal=12.dp,vertical=8.dp)
            FilledTonalButton(onClick=onCancel,modifier=Modifier.weight(1f),contentPadding=padding) {
                Text(cancel,softWrap=false,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
            Button(onClick=onSend,enabled=canSend,modifier=Modifier.weight(1f),contentPadding=padding) {
                Icon(Icons.AutoMirrored.Outlined.Send,null,Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(send,softWrap=false,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
        }
    }
}

package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import kotlinx.coroutines.launch
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.submarine.core.Message
import app.submarine.data.Repository

@Composable fun MediaViewer(repo: Repository,message: Message,close: ()->Unit,save: ()->Unit,external: ()->Unit,position:String="",album:List<Message> = emptyList(),onPage:(Message)->Unit={},allowSave:Boolean=true) {
    val file = message.base.attachment ?: return
    val context = androidx.compose.ui.platform.LocalContext.current
    var more by remember(message.base.id) { mutableStateOf(false) }
    var info by remember(message.base.id) { mutableStateOf(false) }
    var controls by remember { mutableStateOf(true) }
    val image = file.mime.startsWith("image/")
    MediaDialogWithAction(close) { active,dismiss ->
        val view=androidx.compose.ui.platform.LocalView.current
        val window=(view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        if(image && window!=null) {
            DisposableEffect(window) {
                WindowCompat.setDecorFitsSystemWindows(window,false)
                window.statusBarColor=android.graphics.Color.TRANSPARENT
                window.navigationBarColor=android.graphics.Color.TRANSPARENT
                window.navigationBarDividerColor=android.graphics.Color.TRANSPARENT
                window.isStatusBarContrastEnforced=false
                window.isNavigationBarContrastEnforced=false
                window.attributes=window.attributes.apply {
                    layoutInDisplayCutoutMode=android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                val controller=WindowCompat.getInsetsController(window,view)
                controller.isAppearanceLightStatusBars=false
                controller.isAppearanceLightNavigationBars=false
                controller.systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) }
            }
            LaunchedEffect(window,controls,active) {
                val controller=WindowCompat.getInsetsController(window,view)
                if(controls || !active) controller.show(WindowInsetsCompat.Type.systemBars()) else controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        Surface(Modifier.fillMaxSize(),color=if(image) Color.Black else MaterialTheme.colorScheme.background,
            contentColor=if(image) Color.White else MaterialTheme.colorScheme.onBackground) {
            Box(if(image) Modifier.fillMaxSize() else Modifier.fillMaxSize().systemBarsPadding()) {
                if(image && album.size>1 && album.any {it.base.id==message.base.id}) {
                    val pager=rememberPagerState(initialPage=album.indexOfFirst {it.base.id==message.base.id}) {album.size}
                    val scope=rememberCoroutineScope()
                    HorizontalPager(pager,modifier=Modifier.fillMaxSize(),userScrollEnabled=false,beyondViewportPageCount=1,key={album[it].base.id}) { page ->
                        val photo=album[page]
                        photo.base.attachment?.let { attachment ->
                            AttachmentPreview(repo,photo.base.origin,attachment,messageId=photo.base.id,large=true,visible=page==pager.currentPage,modifier=Modifier.fillMaxSize(),
                                drag={delta -> pager.dispatchRawDelta(-delta)},
                                swipe={step -> scope.launch {
                                    val target=(page+step).coerceIn(album.indices)
                                    pager.animateScrollToPage(target)
                                    onPage(album[target])
                                }}) { controls=!controls }
                        }
                    }
                } else if(image) key(message.base.id) { AttachmentPreview(repo,message.base.origin,file,messageId=message.base.id,large=true,modifier=Modifier.fillMaxSize()) { controls=!controls } }
                androidx.compose.animation.AnimatedVisibility(controls,modifier=Modifier.align(Alignment.TopStart),
                    enter=androidx.compose.animation.fadeIn(),exit=androidx.compose.animation.fadeOut()) {
                    val inset=if(image) Modifier.background(Brush.verticalGradient(listOf(Color.Black.copy(alpha=.52f),Color.Transparent)))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top+WindowInsetsSides.Horizontal)) else Modifier
                    Row(Modifier.fillMaxWidth().then(inset).padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                        IconButton(onClick={dismiss(null)}) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close_the_view)) }
                        Column(Modifier.weight(1f)) {
                            Text(if(image) stringResource(LocalizedStrings.ui_view_image_1_s, position) else file.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)
                            if(!image) Text(stringResource(LocalizedStrings.ui_1_s_kb, file.size / 1024),style=MaterialTheme.typography.labelMedium)
                        }
                        if(image) Box {
                            IconButton(onClick={more=true}) { Icon(Icons.Outlined.MoreVert,stringResource(LocalizedStrings.ui_more)) }
                            FrostedDropdownMenu(expanded=more,onDismissRequest={more=false}) {
                                if(allowSave) DropdownMenuItem(text={ Text(stringResource(LocalizedStrings.ui_save)) },leadingIcon={ Icon(Icons.Outlined.Download,null) },onClick={more=false;save()})
                                DropdownMenuItem(text={ Text(stringResource(LocalizedStrings.ui_open_in_another_annex)) },leadingIcon={ Icon(Icons.Outlined.OpenInNew,null) },onClick={more=false;external()})
                                DropdownMenuItem(text={ Text(stringResource(LocalizedStrings.ui_information)) },leadingIcon={ Icon(Icons.Outlined.Info,null) },onClick={more=false;info=true})
                            }
                        }
                    }
                }
                if(!image) {
                    Icon(if(file.mime.startsWith("video/")) Icons.Outlined.PlayCircle else Icons.Outlined.InsertDriveFile,null,
                        Modifier.align(Alignment.Center).size(96.dp),tint=MaterialTheme.colorScheme.primary)
                    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(20.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        Button(onClick=save,modifier=Modifier.weight(1f)) { Text(stringResource(LocalizedStrings.ui_save)) }
                        OutlinedButton(onClick=external,modifier=Modifier.weight(1f)) { Text(if(file.mime.startsWith("video/")) stringResource(LocalizedStrings.ui_player) else stringResource(LocalizedStrings.ui_open_in)) }
                    }
                }
            }
        }
    }
    if(info) FrostedAlertDialog(onDismissRequest = { info = false },title = { Text(stringResource(LocalizedStrings.ui_file_information)) },text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { Text(file.name); Text(android.text.format.Formatter.formatFileSize(context,file.size.toLong())) }
    },confirmButton = { TextButton(onClick = { info = false }) { Text(stringResource(LocalizedStrings.ui_close)) } },shape = RoundedCornerShape(24.dp))
}


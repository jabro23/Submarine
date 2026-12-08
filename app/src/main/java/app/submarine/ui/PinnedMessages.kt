package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.submarine.core.*
import kotlinx.coroutines.delay

internal data class PinnedRow(val id:String,val index:Int,val excerpt:String,val time:Long,val order:Long)
internal fun pinExcerpt(text:String,file:Attachment?)=text.ifBlank { file?.name.orEmpty().ifBlank { "Вложение" } }

internal class PinBrowser {
    var favorites by mutableStateOf(false)
        private set
    fun choose(useFavorites:Boolean) {
        close()
        favorites=useFavorites
    }
    var selected by mutableStateOf<String?>(null)
    var listing by mutableStateOf(false)
    var fromList by mutableStateOf(false)
    var request by mutableIntStateOf(0)
    var highlight by mutableStateOf<String?>(null)
    var temporaryTarget by mutableStateOf<PinnedRow?>(null)
        private set
    fun go(row:PinnedRow,listOrigin:Boolean=fromList) {
        temporaryTarget=null; fromList=listOrigin; listing=false; selected=row.id; highlight=null; request++
    }
    fun reveal(id:String,index:Int) {
        close()
        temporaryTarget=PinnedRow(id,index,"",0L,0L)
        request++
    }
    fun finishReveal() { temporaryTarget=null }
    fun close() { selected=null; fromList=false; listing=false; highlight=null; temporaryTarget=null }
    fun back():Boolean {
        if(listing) { close(); return true }
        if(selected==null) return false
        val returnToList=fromList
        close(); listing=returnToList
        return true
    }
}

@Composable internal fun PinJumpEffect(browser:PinBrowser,rows:List<PinnedRow>,list:LazyListState,
    jump:(suspend (Int)->Unit)?=null,stopFollowing:()->Unit) {
    val target=browser.temporaryTarget ?: rows.find { it.id==browser.selected }
    LaunchedEffect(browser.request,target?.id,target?.index) {
        if(target==null) { if(browser.selected!=null) browser.back(); return@LaunchedEffect }
        stopFollowing()
        if(jump==null) list.animateScrollToItem(target.index) else jump(target.index)
        browser.highlight=target.id
        delay(1100)
        browser.highlight=null
        browser.finishReveal()
    }
}

@Composable internal fun Modifier.flashPin(active:Boolean):Modifier {
    val accent=MaterialTheme.colorScheme.primary
    val tint by animateColorAsState(if(active) accent.copy(alpha=.30f) else Color.Transparent,tween(210),label="Pinned highlight")
    return drawWithContent { drawContent(); if(tint.alpha>0f) drawRect(tint) }
}

@Composable internal fun PinQuickAction(active:Boolean,change:()->Unit) =
    QuickCommand(if(active) stringResource(LocalizedStrings.ui_hold_off) else stringResource(LocalizedStrings.ui_secure),Icons.Outlined.PushPin,action=change)

@Composable internal fun PinButtonsVisibility(visible:Boolean,content:@Composable ()->Unit) {
    AnimatedVisibility(visible=visible,
        enter=androidx.compose.animation.expandHorizontally(tween(230),expandFrom=Alignment.End)+androidx.compose.animation.fadeIn(tween(180)),
        exit=androidx.compose.animation.shrinkHorizontally(tween(210),shrinkTowards=Alignment.End)+androidx.compose.animation.fadeOut(tween(190))) { content() }
}

@Composable internal fun LatestPinButton(rows:List<PinnedRow>,browser:PinBrowser,favorites:Boolean=false,openChat:()->Unit={}) {
    IconButton(onClick={
        rows.maxWithOrNull(compareBy<PinnedRow> { it.order }.thenBy { it.id })?.let { latest ->
            openChat()
            browser.choose(favorites)
            browser.go(latest,false)
        }
    }) { Icon(if(favorites) Icons.Outlined.Star else Icons.Outlined.PushPin,if(favorites) stringResource(LocalizedStrings.ui_to_the_last_selected_message) else stringResource(LocalizedStrings.ui_to_the_final_fixation)) }
}
@Composable internal fun PinNavigation(browser:PinBrowser,rows:List<PinnedRow>,scrolledBackdrop:ScrolledBackdrop?=null,openChat:()->Unit={}) {
    val title=if(browser.favorites) "Избранное" else "Закрепления"
    val index=rows.indexOfFirst { it.id==browser.selected }
    AnimatedVisibility(index>=0,modifier=Modifier.zIndex(1f)) {
        val shape=RoundedCornerShape(18.dp)
        Surface(Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=3.dp).popupBackdrop(shape,scrolledBackdrop),
            shape=shape,color=frostedTint(MaterialTheme.colorScheme.secondaryContainer)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable { browser.listing=true }.padding(start=14.dp,top=6.dp,bottom=6.dp)) {
                    Text(stringResource(LocalizedStrings.ui_1_s_2_s_of_3_s, title, index+1, rows.size),style=MaterialTheme.typography.labelMedium)
                    Crossfade(rows.getOrNull(index)?.excerpt.orEmpty(),label="Pinned excerpt") { Text(it,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodySmall) }
                }
                IconButton(enabled=index>0,onClick={rows.getOrNull(index-1)?.let { browser.go(it) }}) { Icon(Icons.Outlined.KeyboardArrowUp,if(browser.favorites) stringResource(LocalizedStrings.ui_previous_selected_communication) else stringResource(LocalizedStrings.ui_previous_consolidation)) }
                IconButton(enabled=index in 0 until rows.lastIndex,onClick={rows.getOrNull(index+1)?.let { browser.go(it) }}) { Icon(Icons.Outlined.KeyboardArrowDown,if(browser.favorites) stringResource(LocalizedStrings.ui_next_selected_message) else stringResource(LocalizedStrings.ui_next_fixation)) }
                IconButton(onClick=browser::close) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_shut_down_navigation)) }
            }
        }
    }
    if(browser.listing) MediaDialogWithAction(browser::close,blurBehind=false) { _,dismiss ->
        val shape=RoundedCornerShape(24.dp)
        Surface(Modifier.padding(horizontal=24.dp).widthIn(max=480.dp).popupBackdrop(shape,scrolledBackdrop,8.dp),
            shape=shape,color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Icon(if(browser.favorites) Icons.Outlined.Star else Icons.Outlined.PushPin,null,tint=MaterialTheme.colorScheme.primary)
                    Text(title,Modifier.weight(1f).padding(start=10.dp),style=MaterialTheme.typography.titleLarge)
                    IconButton(onClick={dismiss(null)}) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close_the_list)) }
                }
                if(rows.isEmpty()) Text(if(browser.favorites) stringResource(LocalizedStrings.ui_there_are_no_messages_in_the_chosen) else stringResource(LocalizedStrings.ui_secure_the_message_through_the_reaction_menu),style=MaterialTheme.typography.bodyMedium)
                LazyColumn(Modifier.heightIn(max=420.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    items(rows.asReversed(),key={it.id}) { row ->
                        Surface(onClick={dismiss {openChat();browser.go(row,true)}},shape=RoundedCornerShape(15.dp),color=MaterialTheme.colorScheme.surface) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Text(remember(row.time) { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(row.time)) },style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
                                Text(row.excerpt,maxLines=2,overflow=TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
    BackHandler(browser.selected!=null && !browser.listing) { browser.back() }
}

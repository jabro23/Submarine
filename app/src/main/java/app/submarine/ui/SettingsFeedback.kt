package app.submarine.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.submarine.R.string as Strings
import app.submarine.net.YandexAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val LocalSettingsFeedback = staticCompositionLocalOf<(String,Boolean)->Unit> { { _,_ -> } }
internal val LocalSettingsActionFeedback = staticCompositionLocalOf<(String,String,()->Unit)->Unit> { { _,_,_ -> } }
private class Notice(val text:String,val success:Boolean,val actionLabel:String?=null,val action:(()->Unit)?=null)

@Composable internal fun CallFeedbackHost(content:@Composable ()->Unit) {
    // The full-screen call owns its background, including notifications above its controls.
    CompositionLocalProvider(LocalCardBackdrop provides null,LocalScrolledBackdrop provides null) {
        SettingsFeedbackHost(noticeModifier=Modifier.statusBarsPadding(),captureContentBackdrop=true,content=content)
    }
}

@Composable internal fun SettingsFeedbackHost(lowerNotice:Boolean=false,noticeModifier:Modifier=Modifier,captureContentBackdrop:Boolean=false,content:@Composable ()->Unit) {
    val scope=rememberCoroutineScope()
    val exitDuration=180
    var notice by remember { mutableStateOf<Notice?>(null) }
    var visible by remember { mutableStateOf(false) }
    val show = remember { { text:String,success:Boolean -> notice=Notice(text,success); visible=true } }
    val showAction = remember { { text:String,label:String,action:()->Unit ->
        notice=Notice(text,false,label,action)
        visible=true
    } }
    val accessibility=LocalAccessibilityManager.current
    LaunchedEffect(notice) {
        val current=notice ?: return@LaunchedEffect
        val timeout=if(current.success) 4000L else 6500L
        delay(accessibility?.calculateRecommendedTimeoutMillis(timeout,containsIcons=true,containsText=true,containsControls=true) ?: timeout)
        visible=false
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val contentBackdrop=rememberScrolledBackdrop(captureContentBackdrop && LocalBlurRadius.current>0f)
        Box(Modifier.fillMaxSize().captureScrolledBackdrop(contentBackdrop.takeIf { visible })) {
            CompositionLocalProvider(LocalSettingsFeedback provides show,LocalSettingsActionFeedback provides showAction) { content() }
        }
        AnimatedVisibility(visible,Modifier.align(Alignment.TopCenter).then(noticeModifier).offset(y=if(lowerNotice) maxHeight*.17f else 0.dp).padding(horizontal=16.dp,vertical=8.dp),
            enter=fadeIn(tween(180))+slideInVertically(tween(220)) { -it/4 },
            exit=fadeOut(tween(exitDuration))+slideOutVertically(tween(exitDuration)) { -it/4 }) {
            notice?.let { item ->
                val accent=LocalConversationAccentStrength.current
                val colors=MaterialTheme.colorScheme
                val successColor=androidx.compose.ui.graphics.lerp(Color(0xff174b37),colors.primaryContainer,accent)
                Surface(modifier=Modifier.cardBackdrop(RoundedCornerShape(18.dp),scroll=contentBackdrop ?: LocalScrolledBackdrop.current).then(if(item.action==null) Modifier.clickable { visible=false } else Modifier),
                    shape=RoundedCornerShape(18.dp),shadowElevation=6.dp,
                    color=frostedTint(if(item.success) successColor else colors.errorContainer),
                    contentColor=if(item.success) androidx.compose.ui.graphics.lerp(Color.White,colors.onPrimaryContainer,accent)
                        else colors.onErrorContainer) {
                    Row(Modifier.semantics {liveRegion=LiveRegionMode.Polite}.padding(horizontal=16.dp,vertical=12.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Icon(if(item.success) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,null,
                            tint=if(item.success) androidx.compose.ui.graphics.lerp(Color(0xff80e5a8),colors.primary,accent) else colors.error)
                        if(item.actionLabel!=null && item.action!=null) {
                            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                Text(item.text,style=MaterialTheme.typography.bodyMedium)
                                FilledTonalButton(
                                    onClick={
                                        visible=false
                                        scope.launch { delay(exitDuration.toLong()); item.action.invoke() }
                                    },
                                    enabled=visible,
                                    shape=RoundedCornerShape(14.dp),
                                    modifier=Modifier.align(Alignment.End)
                                ) { Text(item.actionLabel) }
                            }
                        } else Text(item.text,style=MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

internal suspend fun diskExchangeWarning(account: YandexAccount, diskConfigured: Boolean): Int? {
    val signedIn = try { account.isSignedIn() }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { false }
    return when {
        !signedIn -> Strings.disk_sign_in_missing_notice
        !diskConfigured -> Strings.disk_exchange_setup_missing_notice
        else -> null
    }
}

@Composable internal fun rememberDiskSignInReminder(openSignIn: (() -> Unit)?, diskConfigured: Boolean = true): () -> Unit {
    val context=LocalContext.current
    val account=remember(context) { YandexAccount(context) }
    val scope=rememberCoroutineScope()
    val notice=LocalSettingsActionFeedback.current
    val configured by rememberUpdatedState(diskConfigured)
    val open by rememberUpdatedState(openSignIn)
    return {
        if(open!=null) scope.launch {
            val warning=diskExchangeWarning(account,configured)
            if(warning!=null) open?.let { action ->
                val label=if(warning==Strings.disk_sign_in_missing_notice) Strings.disk_sign_in_open_action
                    else Strings.disk_exchange_setup_open_action
                notice(context.getString(warning),context.getString(label),action)
            }
        }
    }
}

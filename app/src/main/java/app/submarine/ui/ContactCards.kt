package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.submarine.Avatar
import app.submarine.core.ContactIntroduction
import app.submarine.core.Peer
import app.submarine.core.contactCard
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ChooseContactToShare(contacts: List<Peer>, close: () -> Unit,
    backdrop:ScrolledBackdrop?=null,share: suspend (String) -> Unit) {
    val scope=rememberCoroutineScope()
    var pending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    MediaDialogWithAction(close,blurBehind=false) { interactive,dismiss ->
        val shape=RoundedCornerShape(28.dp)
        Surface(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal=20.dp,vertical=12.dp)
            .widthIn(max=450.dp).fillMaxWidth().popupBackdrop(shape,backdrop,8.dp),shape=shape,
            color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                val list=rememberLazyListState()
                LazyColumn(Modifier.weight(1f,fill=false).fillMaxWidth().heightIn(max=420.dp).verticalEdgeFade(list),state=list,
                    verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    item { Text(stringResource(LocalizedStrings.ui_share_the_contact),style=MaterialTheme.typography.titleLarge) }
                    item { Text(stringResource(LocalizedStrings.ui_the_keys_are_transmitted_through_you_and),style=MaterialTheme.typography.bodyMedium) }
                    if(contacts.isEmpty()) item { Text(stringResource(LocalizedStrings.ui_no_contacts_connected_via_yandex_disk)) }
                    items(contacts,key={it.id}) { peer ->
                        val isSelected=selected==peer.id
                        Surface(
                            Modifier.fillMaxWidth().selectable(selected=isSelected,enabled=interactive && !pending,
                                role=androidx.compose.ui.semantics.Role.RadioButton) { selected=peer.id; error=null },
                            shape=RoundedCornerShape(16.dp),
                            color=if(isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer
                        ) {
                            Row(Modifier.padding(9.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                Avatar(peer.displayName,photo=peer.avatar,size=36.dp)
                                Text(peer.displayName,Modifier.weight(1f))
                                RadioButton(selected=isSelected,onClick=null)
                            }
                        }
                    }
                }
                error?.let { Text(it,color=MaterialTheme.colorScheme.error,maxLines=2,
                    overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
                val recipient=selected?.takeIf { id -> contacts.any { it.id==id } }
                FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End)) {
                    FilledTonalButton(onClick={dismiss(null)},colors=popupButtonColors()) {
                        Text(stringResource(LocalizedStrings.ui_close))
                    }
                    Button(enabled=interactive && !pending && recipient!=null,onClick={
                        val id=recipient ?: return@Button
                        pending=true
                        error=null
                        scope.launch {
                            try { share(id); dismiss(null) }
                            catch(e:CancellationException) { throw e }
                            catch(e:Exception) { error=e.message ?: "Не удалось поделиться контактом" }
                            finally { pending=false }
                        }
                    }) { Text(stringResource(LocalizedStrings.contact_share_confirm)) }
                }
            }
        }
    }
}

@Composable internal fun SharedContactCard(repo: Repository, text: String, actor: String, thread: String, selecting: Boolean, select: () -> Unit) {
    val card=contactCard(text) ?: return
    val state=repo.state.collectAsState().value
    val scope=rememberCoroutineScope()
    var submitting by remember(card.token) { mutableStateOf(false) }
    var error by remember(card.token) { mutableStateOf<String?>(null) }
    val added=state.peers.any { it.id==card.contact }
    val ownCard=actor==repo.identity.id
    val ownContact=card.contact==repo.identity.id
    val requestId=remember(repo,state.events,card) { repo.sharedContactRequest(state.events,card)?.id }
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(16.dp), color=MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.then(if(selecting) Modifier.clickable(onClick=select) else Modifier).padding(10.dp),
            verticalArrangement=Arrangement.spacedBy(5.dp)) {
            Text(card.name,style=MaterialTheme.typography.titleSmall)
            val status=when {
                ownCard -> "Получатель может запросить обмен ключами через вас."
                ownContact -> "Это ваша карточка контакта."
                added -> "Контакт уже добавлен."
                requestId!=null && requestId in state.outbox -> "Запрос в очереди на отправку."
                requestId!=null -> "Ожидает согласия на обмен ключами."
                else -> "Ключи передаст тот, кто поделился контактом."
            }
            Text(status,style=MaterialTheme.typography.labelSmall)
            if(!selecting && !ownCard && !ownContact && !added && requestId==null) {
                FilledTonalButton(enabled=!submitting,onClick={
                    submitting=true
                    error=null
                    scope.launch {
                        try { repo.requestSharedContact(thread,actor,card) }
                        catch(e:CancellationException) { throw e }
                        catch(e:Exception) { error=e.message ?: "Не удалось отправить запрос" }
                        finally { submitting=false }
                    }
                }) { Icon(Icons.Outlined.PersonAdd,null); Spacer(Modifier.width(6.dp)); Text(stringResource(LocalizedStrings.ui_exchange_keys)) }
            }
            error?.let { Text(it,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable internal fun ContactIntroductionNotice(repo: Repository, request: ContactIntroduction) {
    val scope=rememberCoroutineScope()
    var visible by remember(request.id) { mutableStateOf(true) }
    var busy by remember(request.id) { mutableStateOf(false) }
    var error by remember(request.id) { mutableStateOf<String?>(null) }
    val name=remember(request.id) { runCatching {repo.parseInvitation(request.invitation).name}.getOrDefault("Пользователь") }
    if(visible) MediaDialogWithAction({visible=false},blurBehind=false) { interactive,dismiss ->
        val shape=RoundedCornerShape(28.dp)
        Surface(Modifier.padding(20.dp).widthIn(max=440.dp).fillMaxWidth().popupBackdrop(shape),shape=shape,
            color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            fun answer(accept: Boolean) {
                busy=true
                scope.launch {
                    try { repo.answerSharedContact(request.id,accept); dismiss(null) }
                    catch(e:CancellationException) { throw e }
                    catch(e:Exception) { error=e.message ?: "Не удалось ответить" }
                    finally { busy=false }
                }
            }
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text(stringResource(LocalizedStrings.ui_request_for_key_exchange),style=MaterialTheme.typography.titleLarge)
                Text(stringResource(LocalizedStrings.ui_1_s_wants_to_add_you_through, name))
                error?.let {Text(it,color=MaterialTheme.colorScheme.error)}
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End)) {
                    FilledTonalButton(enabled=!busy,onClick={if(interactive) answer(false)}) { Text(stringResource(LocalizedStrings.ui_reject)) }
                    Button(enabled=!busy,onClick={if(interactive) answer(true)}) { Text(stringResource(LocalizedStrings.ui_exchange_keys)) }
                }
            }
        }
    }
}

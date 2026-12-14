package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.core.*
import app.submarine.net.DiskTransport
import kotlinx.coroutines.delay

private data class QueueData(val type: String, val content: String)

private fun describe(context: android.content.Context, event: Event, groups: Map<String, String>): QueueData {
    val reference = context.getString(LocalizedStrings.extra_communication_no) + event.messageId.take(8)
    val file = event.attachment?.name
    return when (event.kind) {
        Kind.MESSAGE -> QueueData(if (file == null) context.getString(LocalizedStrings.extra_message) else context.getString(LocalizedStrings.extra_attachment),
            listOfNotNull(file, event.text.takeIf { it.isNotBlank() }).joinToString(" · ").ifBlank { reference })
        Kind.EDIT -> QueueData(context.getString(LocalizedStrings.extra_correction_of_the_communication), event.text.ifBlank { reference })
        Kind.DELETE -> QueueData(context.getString(LocalizedStrings.extra_deletion_of_the_message), reference)
        Kind.READ -> QueueData(context.getString(LocalizedStrings.extra_reading_mark), reference)
        Kind.REACTION -> QueueData(context.getString(LocalizedStrings.extra_reaction), listOf(event.reactionSelection(), reference).filter { it.isNotBlank() }.joinToString(" · "))
        Kind.GROUP -> {
            val wire = runCatching { codec.decodeFromString(GroupWire.serializer(), event.text) }.getOrNull()
            val type = when (wire?.op) {
                "directPin", "pinState", "pin" -> context.getString(LocalizedStrings.extra_consolidation_of_the_message)
                "invite" -> context.getString(LocalizedStrings.extra_group_invitation)
                "line", "say" -> context.getString(LocalizedStrings.extra_communication_by_the_team)
                "mark", "react" -> context.getString(LocalizedStrings.extra_reaction_in_the_group)
                "editLine" -> context.getString(LocalizedStrings.extra_correction_of_the_team_s_communication)
                "removeLine" -> context.getString(LocalizedStrings.extra_deletion_of_the_team_s_communication)
                "roster", "join", "leave", "kick" -> context.getString(LocalizedStrings.extra_composition_of_the_group)
                "avatar" -> context.getString(LocalizedStrings.exchange_group_logo)
                "wallpaper" -> context.getString(LocalizedStrings.extra_the_background_of_the_group)
                "status" -> context.getString(LocalizedStrings.extra_group_status)
                else -> context.getString(LocalizedStrings.extra_renewal_of_the_team)
            }
            val content = when (wire?.op) {
                "say", "editLine", "invite", "status" -> wire.value
                "line" -> wire.line?.text
                else -> null
            }
            QueueData(type, listOfNotNull(wire?.let { groups[it.group] }, file, content)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ").ifBlank { type })
        }
    }
}

@Composable
internal fun ExchangeDetails(state: VaultState, pending: List<Event>, uploaded: Set<String>, disk: DiskTransport,
                            onClose: () -> Unit, onRetry: (String) -> Unit, onCancel: (String) -> Unit) {
    val context=androidx.compose.ui.platform.LocalContext.current
    var service by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val snapshot by produceState(disk.queueSnapshot(), disk) {
        while (true) { value = disk.queueSnapshot(); delay(2000) }
    }
    val contacts = remember(state.peers) { state.peers.associate { it.id to it.displayName } }
    val groups = remember(state.groups) { state.groups.associate { it.id to it.title } }
    fun recipient(id: String) = contacts[id] ?: context.getString(LocalizedStrings.extra_contact) + id.take(8)
    fun stage(event: Event) = when {
        event.id in uploaded -> context.getString(LocalizedStrings.extra_on_the_disk_awaiting_confirmation)
        event.chatId + ":" + event.id in snapshot.attachments -> context.getString(LocalizedStrings.extra_the_attachment_is_being_transferred)
        event.id in snapshot.errors -> context.getString(LocalizedStrings.extra_sending_error)
        else -> context.getString(LocalizedStrings.extra_waiting_to_be_shipped)
    }
    FrostedAlertDialog(onDismissRequest = onClose, title = { Text(stringResource(LocalizedStrings.ui_exchange_details)) }, text = {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.65f)) {
            ExchangeTabs(service) { service = it }
            Crossfade(service, modifier = Modifier.weight(1f), animationSpec = tween(150), label = "Вкладка обмена") { serviceTab ->
                Column(Modifier.fillMaxSize()) {
                    if (serviceTab) {
                        val status by disk.status.collectAsStateWithLifecycle()
                        val peers = (snapshot.acknowledgements.keys + snapshot.signals.keys + snapshot.profiles)
                            .sortedWith(compareBy({ recipient(it) }, { it }))
                        val list = rememberLazyListState()
                        LazyColumn(state = list, modifier = Modifier.verticalEdgeFade(list)) {
                            item { Text(stringResource(LocalizedStrings.ui_transfer_of_investments) + snapshot.attachments.size, Modifier.padding(vertical = 12.dp)) }
                            if (peers.isEmpty()) item { Text(stringResource(LocalizedStrings.ui_there_are_no_service_packages_in_line)) }
                            items(peers, key = { it }) { id ->
                                Column(Modifier.padding(vertical = 8.dp)) {
                                    Text(recipient(id), style = MaterialTheme.typography.titleSmall)
                                    snapshot.acknowledgements[id]?.let { Text(stringResource(LocalizedStrings.ui_confirmation_of_receipt) + it) }
                                    snapshot.signals[id]?.let { Text(stringResource(LocalizedStrings.ui_call_signals) + it) }
                                    if (id in snapshot.profiles) Text(stringResource(LocalizedStrings.ui_profile_transmitted))
                                }
                                HorizontalDivider()
                            }
                            item { Text(status, Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodySmall) }
                        }
                    } else {
                        val deliveredToDisk = pending.count { it.id in uploaded }
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            QueueCount(stringResource(LocalizedStrings.ui_waiting_to_send), pending.size - deliveredToDisk)
                            QueueCount(stringResource(LocalizedStrings.ui_waiting_for_delivery), deliveredToDisk)
                            if(pending.size>=10) {
                                val largest=remember(pending) { pending.groupingBy { it.chatId }.eachCount().maxByOrNull { it.value } }
                                largest?.let { Text("Больше всего пакетов · ${recipient(it.key)} · ${it.value}",
                                    style=MaterialTheme.typography.bodySmall,maxLines=2,overflow=TextOverflow.Ellipsis) }
                            }
                        }
                        val list = rememberLazyListState()
                        LazyColumn(state = list, modifier = Modifier.verticalEdgeFade(list)) {
                            if (pending.isEmpty()) item { Text(stringResource(LocalizedStrings.ui_no_data_awaiting_delivery)) }
                            items(pending, key = { it.id }) { event ->
                                val data = remember(event, groups) { describe(context, event, groups) }
                                Column(Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(MaterialTheme.shapes.medium)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                    .clickable { selected = event.id }.padding(12.dp)) {
                                    Text(recipient(event.chatId) + " · " + data.type, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelLarge)
                                    Text(data.content.replace('\n', ' '), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Crossfade(stage(event), animationSpec = tween(150), label = "Этап доставки") { status ->
                                    Text(status, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }, confirmButton = { SettingsActionButton(stringResource(LocalizedStrings.ui_close), onClick=onClose) })
    val event = selected?.let { id -> pending.find { it.id == id } }
    if (event != null) {
        val data = remember(event, groups) { describe(context, event, groups) }
        FrostedAlertDialog(onDismissRequest = { selected = null }, title = { Text(data.type) }, text = {
            val scroll = rememberScrollState()
            Column(Modifier.verticalEdgeFade(scroll).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(recipient(event.chatId), style = MaterialTheme.typography.titleSmall)
                Text(data.content)
                Text(stage(event))
                if (event.id !in uploaded) {
                    snapshot.errors[event.id]?.let { Text(it) }
                    if (event.kind == Kind.MESSAGE) {
                        SettingsActionButton(stringResource(LocalizedStrings.ui_re_sending)) { onRetry(event.id) }
                        SettingsActionButton(stringResource(LocalizedStrings.ui_cancel_shipment)) { onCancel(event.id) }
                    }
                }
            }
        }, confirmButton = { SettingsActionButton(stringResource(LocalizedStrings.ui_get_back)) { selected = null } })
    }
}

@Composable
private fun ExchangeTabs(service: Boolean, select: (Boolean) -> Unit) {
    val labels = listOf(stringResource(LocalizedStrings.extra_data), stringResource(LocalizedStrings.extra_control))
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val widths = labels.map { with(density) { measurer.measure(it, style).size.width.toDp() + 16.dp } }
    BoxWithConstraints(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge)
        .background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(4.dp).selectableGroup()) {
        val stacked = widths[0] + widths[1] > maxWidth
        val segments: @Composable () -> Unit = {
            labels.forEachIndexed { index, label ->
                val active = service == (index == 1)
                val background by animateColorAsState(if (active) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceContainerHighest, tween(160), label = "Фон вкладки")
                val foreground by animateColorAsState(if (active) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant, tween(160), label = "Текст вкладки")
                val width = if (stacked) maxWidth else widths[index] + (maxWidth - widths[0] - widths[1]) / 2
                Box(Modifier.width(width).heightIn(min = 48.dp).clip(CircleShape).background(background)
                    .selectable(active, role = Role.Tab, onClick = { select(index == 1) }).padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center) {
                    Text(label, color = foreground, style = style, maxLines = 1, softWrap = false)
                }
            }
        }
        if (stacked) Column { segments() } else Row { segments() }
    }
}

@Composable
internal fun QueueCount(label: String, count: Int) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall)
        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
            Text(count.toString(), Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelLarge)
        }
    }
}

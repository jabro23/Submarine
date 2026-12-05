package app.submarine.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.submarine.Avatar
import app.submarine.R.string as LocalizedStrings
import app.submarine.core.Peer

@Composable internal fun VkShareContactsDialog(
    contacts: List<Peer>,
    selectedIds: Set<String>,
    close: () -> Unit,
    save: (Set<String>) -> Unit
) {
    val contactIds = remember(contacts) { contacts.mapTo(mutableSetOf()) { it.id } }
    var picks by remember(selectedIds) { mutableStateOf(selectedIds intersect contactIds) }
    val visiblePicks = picks intersect contactIds
    MediaDialogWithAction(close) { active, dismiss ->
        Surface(
            Modifier.padding(20.dp).widthIn(max = 460.dp).fillMaxWidth().cardBackdrop(28.dp),
            shape = RoundedCornerShape(28.dp),
            color = frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Outlined.PersonAdd, null, tint = MaterialTheme.colorScheme.primary)
                    Text(stringResource(LocalizedStrings.ui_vk_trusted_contacts), style = MaterialTheme.typography.titleLarge)
                }
                Text(
                    stringResource(LocalizedStrings.ui_vk_trusted_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (contacts.isEmpty()) {
                    Text(stringResource(LocalizedStrings.ui_vk_no_contacts), style = MaterialTheme.typography.bodyMedium)
                } else {
                    val list = rememberLazyListState()
                    LazyColumn(
                        Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 380.dp)
                            .scrollDecoration(list, transparentEdges = true),
                        state = list,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(contacts, key = { it.id }) { peer ->
                            val checked = peer.id in picks
                            FilledTonalButton(
                                onClick = {
                                    picks = if (checked) picks - peer.id else picks + peer.id
                                },
                                modifier = Modifier.fillMaxWidth().animateItem().semantics { selected = checked },
                                enabled = active,
                                shape = RoundedCornerShape(18.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = if (checked) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurface
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)
                            ) {
                                Avatar(peer.displayName, photo = peer.avatar, size = 38.dp)
                                Spacer(Modifier.width(10.dp))
                                Text(peer.displayName, Modifier.weight(1f), maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Start)
                                if (checked) Icon(Icons.Outlined.Check, null)
                            }
                        }
                    }
                }
                Text(
                        when {
                            visiblePicks.isEmpty() -> stringResource(LocalizedStrings.ui_vk_nobody)
                            visiblePicks.size == 1 -> stringResource(LocalizedStrings.ui_vk_one_selected)
                            else -> stringResource(LocalizedStrings.ui_vk_selected_count, visiblePicks.size)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    FilledTonalButton(onClick = { dismiss(null) }, enabled = active, shape = RoundedCornerShape(18.dp)) {
                        Text(stringResource(LocalizedStrings.ui_cancel))
                    }
                    Button(
                        onClick = { dismiss { save(visiblePicks) } },
                        enabled = active,
                        shape = RoundedCornerShape(18.dp)
                    ) { Text(stringResource(LocalizedStrings.ui_done)) }
                }
            }
        }
    }
}

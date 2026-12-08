package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class HistorySearchRow(val id: String, val text: String, val file: String, val time: Long)

internal fun findHistoryRows(rows: List<HistorySearchRow>, query: String): List<HistorySearchRow> {
    val words = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    if (words.isEmpty()) return emptyList()
    return rows.asReversed().filter { row ->
        words.all { row.text.contains(it, ignoreCase = true) || row.file.contains(it, ignoreCase = true) }
    }
}

@Composable
internal fun MessageHistorySearch(rows: List<HistorySearchRow>, onClose: () -> Unit,
    backdrop:ScrolledBackdrop?=null,onResult: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val requestedQuery=query
    val result by produceState("" to emptyList<HistorySearchRow>(),rows,requestedQuery) {
        value=requestedQuery to withContext(Dispatchers.Default) { findHistoryRows(rows,requestedQuery) }
    }
    val matches=if(query.isBlank()) emptyList() else result.second
    val list = rememberLazyListState()
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    LaunchedEffect(result.first) { if (matches.isNotEmpty()) list.scrollToItem(0) }
    MediaDialogWithAction(onClose,topAligned=true,blurBehind=false) { _,dismiss ->
        val shape=RoundedCornerShape(28.dp)
        Surface(Modifier.padding(20.dp).widthIn(max = 480.dp).fillMaxWidth().popupBackdrop(shape,backdrop,8.dp),shape=shape,
            color = frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(LocalizedStrings.ui_search_messages), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    FilledTonalIconButton(onClick = { dismiss(null) }) { Icon(Icons.Outlined.Close, stringResource(LocalizedStrings.ui_close_the_search)) }
                }
                OutlinedTextField(query, { query = it.take(160) }, Modifier.fillMaxWidth(), singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, null) }, placeholder = { Text(stringResource(LocalizedStrings.ui_text_or_file_name)) },
                    shape = RoundedCornerShape(18.dp))
                Column(Modifier.fillMaxWidth().animateContentSize(tween(120),alignment=Alignment.TopStart)) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalEdgeFade(list),
                    state = list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if(query.isNotBlank() && result.first==query && matches.isEmpty()) item(key="empty-search") {
                        Text(stringResource(LocalizedStrings.ui_no_match),Modifier.fillMaxWidth().padding(8.dp),
                            textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                    }
                    items(matches, key = { it.id }) { row ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Column(Modifier.clickable { dismiss { onResult(row.id) } }.padding(12.dp)) {
                                Text(row.text.ifBlank { row.file }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(date.format(Date(row.time)), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                }
            }
        }
    }
}

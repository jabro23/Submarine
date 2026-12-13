package app.submarine.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.submarine.R
import app.submarine.core.Peer

internal fun searchMatches(query: String, vararg fields: String): Boolean {
    val words = query.replace('ё', 'е', ignoreCase = true).split(Regex("\\s+")).filter(String::isNotEmpty)
    val candidates = fields.map { it.replace('ё', 'е', ignoreCase = true) }
    return words.all { word -> candidates.any { it.contains(word, ignoreCase = true) } }
}

@Composable
internal fun AppSearchField(value: String, change: (String) -> Unit, label: String) {
    OutlinedTextField(
        value = value,
        onValueChange = { change(it.take(160)) },
        label = { Text(label) },
        leadingIcon = { Icon(Icons.Outlined.Search, null) },
        trailingIcon = if (value.isEmpty()) null else {
            { IconButton(onClick = { change("") }) { Icon(Icons.Outlined.Close, stringResource(R.string.search_clear)) } }
        },
        singleLine = true,
        shape = RoundedCornerShape(20.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
internal fun ContactSearchDialog(contacts: List<Peer>, close: () -> Unit, select: (Peer) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val results = remember(contacts, query) {
        contacts.filter { searchMatches(query, it.displayName, it.name) }.sortedBy { it.displayName.lowercase() }
    }
    FrostedAlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.search_contacts)) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AppSearchField(query, { query = it }, stringResource(R.string.search_contact_name))
                Crossfade(results.isEmpty(), animationSpec = tween(160), label = "Contact search results") { empty ->
                    if (empty) {
                        SettingsHint(stringResource(R.string.search_no_results))
                    } else {
                        val list = rememberLazyListState()
                        LazyColumn(
                            modifier = Modifier.heightIn(max = 300.dp).verticalEdgeFade(list),
                            state = list,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(results, key = { it.id }) { contact ->
                                Surface(
                                    onClick = { select(contact) }, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().animateItem()
                                ) {
                                    Text(contact.displayName, Modifier.padding(14.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { SettingsActionButton(stringResource(R.string.ui_close), onClick = close) }
    )
}

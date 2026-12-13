package app.submarine.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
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
internal fun AppSearchField(
    value: String,
    change: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    inDialog: Boolean = false
) {
    val shape = RoundedCornerShape(24.dp)
    val colors = MaterialTheme.colorScheme
    val hasGlass = !inDialog && LocalBlurRadius.current > 0f &&
        (LocalCardBackdrop.current != null || LocalScrolledBackdrop.current != null)
    val fill = when {
        inDialog -> paletteGlassColor(colors.surfaceContainerHighest)
        hasGlass -> frostedTint(colors.surfaceContainerHigh, .82f)
        else -> paletteGlassColor(colors.surfaceContainerHigh).copy(alpha = .92f)
    }
    val coating = Brush.verticalGradient(listOf(
        androidx.compose.ui.graphics.lerp(fill, colors.onSurface.copy(alpha = fill.alpha), .08f),
        fill
    ))
    val edge = Brush.verticalGradient(listOf(
        colors.outline.copy(alpha = .52f),
        colors.outlineVariant.copy(alpha = .28f)
    ))
    val glassBackdrop = if (hasGlass) Modifier.cardBackdrop(shape) else Modifier
    TextField(
        value = value,
        onValueChange = { change(it.take(160)) },
        placeholder = { Text(label) },
        leadingIcon = { Icon(Icons.Outlined.Search, null) },
        trailingIcon = if (value.isEmpty()) null else {
            { IconButton(onClick = { change("") }) { Icon(Icons.Outlined.Close, stringResource(R.string.search_clear)) } }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        shape = shape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent
        ),
        modifier = modifier.fillMaxWidth()
            .clip(shape)
            .then(glassBackdrop)
            .background(coating)
            .border(1.dp, edge, shape)
            .semantics { contentDescription = label }
    )
}

@Composable
internal fun ContactSearchDialog(contacts: List<Peer>, close: () -> Unit, select: (Peer) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val results = remember(contacts, query) {
        contacts.filter { searchMatches(query, it.displayName, it.name) }.sortedBy { it.displayName.lowercase() }
    }
    // The window blur is independent of the dialog size. Do not capture the chat wallpaper
    // inside the dialog or recalculate a card backdrop for each animated height.
    CompositionLocalProvider(LocalCardBackdrop provides null, LocalScrolledBackdrop provides null) {
    FrostedAlertDialog(
        onDismissRequest = close,
        minimumContainerOpacity = .96f,
        title = { Text(stringResource(R.string.search_contacts)) },
        text = {
            Column(Modifier.fillMaxWidth().animateContentSize(tween(135)), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AppSearchField(query, { query = it }, stringResource(R.string.search_contact_name), inDialog = true)
                val list = rememberLazyListState()
                LaunchedEffect(query) { list.scrollToItem(0) }
                LazyColumn(
                    modifier = Modifier.heightIn(max = 300.dp).verticalEdgeFade(list),
                    state = list,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (results.isEmpty()) {
                        item(key = "empty") {
                            Box(Modifier.animateItem(fadeInSpec = tween(120), fadeOutSpec = tween(80))) {
                                SettingsHint(stringResource(R.string.search_no_results))
                            }
                        }
                    }
                    items(results, key = { it.id }) { contact ->
                        Surface(
                            onClick = { select(contact) },
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth().animateItem(
                                fadeInSpec = tween(140), placementSpec = tween(140), fadeOutSpec = tween(90)
                            )
                        ) {
                            Text(contact.displayName, Modifier.padding(14.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = { SettingsActionButton(stringResource(R.string.ui_close), useGlass = false, onClick = close) }
    )
    }
}

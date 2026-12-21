package app.submarine.port

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

data class SettingsDestination(
    val key: String,
    val title: String,
    val subtitle: String,
    val searchTerms: String,
    val root: Boolean
)

private fun searchMatches(query: String, vararg fields: String): Boolean {
    val words = query.replace('ё', 'е', ignoreCase = true).split(Regex("\\s+")).filter(String::isNotEmpty)
    val candidates = fields.map { it.replace('ё', 'е', ignoreCase = true) }
    return words.all { word -> candidates.any { it.contains(word, ignoreCase = true) } }
}

// Screen structure, spacing and transitions from Android 0.3.106 SettingsHome.
@Composable
internal fun SettingsHome(
    palette: String,
    destinations: List<SettingsDestination>,
    open: (String) -> Unit,
    back: () -> Unit
) {
    val scroll = rememberScrollState()
    var query by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun closeSearch() {
        focusManager.clearFocus()
        keyboard?.hide()
        searchOpen = false
    }

    SubmarinePortTheme(palette) {
        val scheme = MaterialTheme.colorScheme
        val cardColor = if (isSystemInDarkTheme()) scheme.surfaceContainerHigh
                        else lerp(scheme.surfaceContainerHigh, scheme.primary, 0.05f)
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(scroll)
                .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 44.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalIconButton(onClick = {
                        if (searchOpen) closeSearch() else back()
                    }) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Назад")
                    }
                    Text("Настройки", Modifier.weight(1f).padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.headlineLarge)
                    FilledTonalIconButton(onClick = {
                        if (searchOpen) closeSearch()
                        else {
                            query = ""
                            searchOpen = true
                        }
                    }) {
                        Crossfade(searchOpen, animationSpec = tween(120), label = "Settings search icon") { expanded ->
                            Icon(if (expanded) Icons.Outlined.Close else Icons.Outlined.Search,
                                if (expanded) "Закрыть поиск" else "Поиск по настройкам")
                        }
                    }
                }
                AnimatedVisibility(
                    visible = searchOpen,
                    enter = expandVertically(animationSpec = tween(180), expandFrom = Alignment.Top) + fadeIn(tween(130)),
                    exit = shrinkVertically(animationSpec = tween(150), shrinkTowards = Alignment.Top) + fadeOut(tween(105))
                ) {
                    AppSettingsSearch(query, { query = it }, Modifier.padding(top = 16.dp).focusRequester(focusRequester)) {
                        focusManager.clearFocus()
                        keyboard?.hide()
                    }
                    LaunchedEffect(Unit) {
                        withFrameNanos { }
                        focusRequester.requestFocus()
                        keyboard?.show()
                    }
                }
            }

            val results = if (!searchOpen || query.isBlank()) destinations.filter { it.root }
                else destinations.filter { searchMatches(query, it.title, it.subtitle, it.searchTerms) }
            AnimatedContent(results, label = "Settings search results", transitionSpec = {
                (fadeIn(tween(150)) togetherWith fadeOut(tween(100))).using(SizeTransform(clip = true) { _, _ ->
                    tween(150)
                })
            }) { items ->
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (items.isEmpty()) Text("Ничего не найдено", style = MaterialTheme.typography.bodySmall)
                    items.forEach { destination ->
                        Surface(
                            onClick = {
                                focusManager.clearFocus()
                                keyboard?.hide()
                                open(destination.key)
                            },
                            shape = RoundedCornerShape(24.dp),
                            color = cardColor.copy(alpha = 0.94f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Box(
                                    Modifier.size(42.dp).background(
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                        RoundedCornerShape(14.dp)
                                    ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(settingsIcon(destination.key), null, Modifier.size(22.dp),
                                        tint = MaterialTheme.colorScheme.primary)
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(destination.title, style = MaterialTheme.typography.titleMedium)
                                    if (destination.subtitle.isNotEmpty()) {
                                        Text(destination.subtitle, style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppSettingsSearch(query: String, update: (String) -> Unit, modifier: Modifier, submit: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    TextField(
        query, { update(it.take(160)) },
        modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh),
        placeholder = { Text("Поиск по настройкам") },
        leadingIcon = { Icon(Icons.Outlined.Search, null) },
        trailingIcon = if (query.isEmpty()) null else {
            { IconButton(onClick = { update("") }) { Icon(Icons.Outlined.Close, "Очистить поиск") } }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { submit() }),
        shape = shape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
        )
    )
}

private fun settingsIcon(key: String) = when (key) {
    "profile" -> Icons.Outlined.PersonOutline
    "quick" -> Icons.Outlined.Checklist
    "appearance", "wallpapers" -> Icons.Outlined.Palette
    "notifications" -> Icons.Outlined.Notifications
    "general", "macros" -> Icons.Outlined.Tune
    "privacy" -> Icons.Outlined.Lock
    "calls" -> Icons.Outlined.Call
    "about" -> Icons.Outlined.Info
    else -> Icons.Outlined.CellTower
}

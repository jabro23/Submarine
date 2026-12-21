package app.submarine.port

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeUIViewController

interface SettingsActions {
    fun open(key: String)
    fun back()
}

@OptIn(ExperimentalComposeUiApi::class)
fun settingsViewController(palette: String, destinations: List<SettingsDestination>, actions: SettingsActions) =
    ComposeUIViewController(configure = { opaque = false }) {
        SettingsHome(palette, destinations, actions::open, actions::back)
    }

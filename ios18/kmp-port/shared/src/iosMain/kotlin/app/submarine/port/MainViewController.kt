package app.submarine.port

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.window.ComposeUIViewController
import androidx.compose.ui.uikit.OnFocusBehavior
import kotlin.io.encoding.Base64
import org.jetbrains.skia.Image

interface WelcomeActions {
    fun createProfile()
}

@OptIn(ExperimentalComposeUiApi::class)
fun mainViewController(palette: String, actions: WelcomeActions? = null) = ComposeUIViewController(configure = { opaque = false }) {
    SubmarinePortApp(palette, actions?.let { it::createProfile })
}

interface ProfileActions {
    fun edit(name: String, status: String)
    fun save(name: String, status: String)
    fun pickPhoto()
    fun removePhoto()
    fun back()
}

class AppleProfileState {
    internal data class Snapshot(val photoBase64: String, val saving: Boolean, val loadingPhoto: Boolean, val issue: String?)
    internal var snapshot by mutableStateOf(Snapshot("", false, false, null))
        private set

    fun update(photoBase64: String, saving: Boolean, loadingPhoto: Boolean, issue: String?) {
        snapshot = Snapshot(photoBase64, saving, loadingPhoto, issue)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
fun profileViewController(palette: String, initialName: String, initialStatus: String, state: AppleProfileState, actions: ProfileActions) =
    ComposeUIViewController(configure = {
        opaque = false
        onFocusBehavior = OnFocusBehavior.DoNothing
    }) {
        val snapshot = state.snapshot
        val avatar = remember(snapshot.photoBase64) {
            snapshot.photoBase64.takeIf { it.isNotEmpty() }?.let {
                runCatching { Image.makeFromEncoded(Base64.decode(it)).toComposeImageBitmap() }.getOrNull()
            }
        }
        ProfileSetup(palette, initialName, initialStatus, avatar, snapshot.saving, snapshot.loadingPhoto, snapshot.issue,
            actions::edit, actions::pickPhoto, actions::removePhoto, actions::save, actions::back)
    }

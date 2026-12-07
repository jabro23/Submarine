package app.submarine.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import app.submarine.PushClient
import app.submarine.PushRegistration
import app.submarine.R
import app.submarine.pushRelayAddress

@Composable
internal fun PushRelaySettings(push:PushClient) {
    val settings by push.settings.collectAsState()
    val registration by push.registration.collectAsState()
    var address by rememberSaveable(settings.address) { mutableStateOf(settings.address) }
    var custom by rememberSaveable(settings.address) { mutableStateOf(push.defaultAddress.isEmpty() || settings.address!=push.defaultAddress) }
    val invalid=address.isNotBlank() && pushRelayAddress(address)==null
    SettingsHeading(stringResource(R.string.push_relay_title))
    if(push.defaultAddress.isNotEmpty()) {
        RadioSetting(stringResource(R.string.push_relay_default),!custom) {
            if(settings.address!=push.defaultAddress) push.setAddress(push.defaultAddress)
            custom=false
        }
        if(!custom) SettingsHint(push.defaultAddress)
        RadioSetting(stringResource(R.string.push_relay_custom),custom) { custom=true }
    }
    AnimatedVisibility(custom) {
        Column {
            OutlinedTextField(
                value=address,
                onValueChange={ address=it.take(512) },
                label={ Text(stringResource(R.string.push_relay_address)) },
                placeholder={ Text("https://push.example.org") },
                singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri),
                isError=invalid,
                supportingText=if(invalid) {{ Text(stringResource(R.string.push_relay_address_error)) }} else null,
                modifier=Modifier.fillMaxWidth()
            )
            SettingsHint(stringResource(R.string.push_relay_hint))
            AnimatedVisibility(!invalid && pushRelayAddress(address).orEmpty()!=settings.address) {
                SettingsActionButton(
                    stringResource(if(address.isBlank()) R.string.push_relay_disconnect else R.string.push_relay_connect),
                    Modifier.fillMaxWidth()
                ) { push.setAddress(address) }
            }
        }
    }
    if(settings.address.isNotEmpty()) {
        Toggle(stringResource(R.string.push_wake_toggle),settings.active,change=push::setEnabled)
        if(settings.active) SettingsHint(stringResource(when(registration) {
            PushRegistration.CONNECTING -> R.string.push_relay_connecting
            PushRegistration.CONNECTED -> R.string.push_relay_connected
            PushRegistration.RETRYING -> R.string.push_relay_retrying
        }))
    }
}

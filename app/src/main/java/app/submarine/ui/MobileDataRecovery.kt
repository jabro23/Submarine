package app.submarine.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.BackgroundConnection
import app.submarine.R
import app.submarine.net.NetworkStatus
import kotlinx.coroutines.delay

@Composable internal fun MobileDataRecovery(status:NetworkStatus) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    if(!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) return
    val networkSettings=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        BackgroundConnection.recheckDirectAccess()
    }
    val telephony=remember(context) { context.getSystemService(TelephonyManager::class.java) }
    val enabled by produceState<Boolean?>(null,telephony,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while(true) {
                value=runCatching { telephony?.isDataEnabled }.getOrNull()
                delay(1_000)
            }
        }
    }
    val unavailable=status.google?.available==false && status.disk?.available==false
    Box(Modifier.height(64.dp),contentAlignment=Alignment.Center) {
        AnimatedVisibility(unavailable && enabled!=null,enter=fadeIn(),exit=fadeOut()) {
            Button(shape=RoundedCornerShape(16.dp),contentPadding=PaddingValues(horizontal=12.dp,vertical=8.dp),onClick={
                try { networkSettings.launch(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)) }
                catch(_:android.content.ActivityNotFoundException) {
                    networkSettings.launch(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                }
            }) {
                Text(stringResource(if(enabled==false) R.string.network_enable_data else R.string.network_restart_data),
                    maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
            }
        }
    }
}

package app.submarine.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.submarine.R.string as Strings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun CallVpnNoticePane(
    callId: String, enabled: Boolean, modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit
) {
    val context = LocalContext.current
    val connectivity = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    var dismissed by rememberSaveable(callId) { mutableStateOf(false) }
    val monitor = enabled && !dismissed
    val vpnActive by produceState(false, callId, connectivity, monitor) {
        val manager = connectivity
        if (!monitor || manager == null) {
            value = false
            return@produceState
        }
        while (true) {
            value = manager.hasVisibleVpn()
            delay(1_000)
        }
    }
    var noticeHeight by remember(callId) { mutableIntStateOf(0) }
    val visible = monitor && vpnActive
    val backdrop = rememberScrolledBackdrop((visible || noticeHeight > 0) && LocalBlurRadius.current > 0f)
    val topInset = with(LocalDensity.current) { noticeHeight.toDp() }
    val background = MaterialTheme.colorScheme.surface
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Box(Modifier.fillMaxSize().captureScrolledBackdrop(backdrop).background(background)) {
            content(Modifier.padding(top = if (noticeHeight > 0) topInset + 8.dp else topInset))
        }
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth().onSizeChanged { noticeHeight = it.height },
            enter = fadeIn(tween(190)) + slideInVertically(tween(220)) { -it / 4 } + expandVertically(expandFrom = Alignment.Top),
            exit = fadeOut(tween(150)) + shrinkVertically(shrinkTowards = Alignment.Top)
        ) {
            DisposableEffect(Unit) { onDispose { noticeHeight = 0 } }
            CompositionLocalProvider(LocalCardBackdrop provides null) {
                CallVpnNoticeCard(backdrop, onDismiss = { dismissed = true })
            }
        }
    }
}

@Composable
private fun CallVpnNoticeCard(backdrop: ScrolledBackdrop?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val feedback = LocalSettingsFeedback.current
    val openManually = stringResource(Strings.call_vpn_settings_unavailable)
    val clients by produceState<List<VpnClient>?>(null, context) {
        value = withContext(Dispatchers.IO) { vpnClients(context.packageManager) }
    }
    val shortcuts = remember(context) { context.getSharedPreferences("vpn-shortcuts", Context.MODE_PRIVATE) }
    var lastPackage by remember(shortcuts) { mutableStateOf(shortcuts.getString("last-opened-package", null)) }
    val lastClient = clients?.find { it.packageName == lastPackage }
    var chooseClient by remember { mutableStateOf(false) }
    fun openVpnSettings() {
        if (!context.tryOpenVpn(Intent(Settings.ACTION_VPN_SETTINGS))) feedback(openManually, false)
    }
    fun openClient(client: VpnClient) {
        chooseClient = false
        if (context.tryOpenVpn(client.launch)) {
            lastPackage = client.packageName
            shortcuts.edit().putString("last-opened-package", client.packageName).apply()
        } else {
            if (lastPackage == client.packageName) {
                lastPackage = null
                shortcuts.edit().remove("last-opened-package").apply()
            }
            openVpnSettings()
        }
    }
    val colors = MaterialTheme.colorScheme
    val controlFill = popupControlFill(colors.surfaceContainerHigh, colors.onSurface)
    val shape = RoundedCornerShape(20.dp)
    Surface(
        modifier = Modifier.cardBackdrop(shape, scroll = backdrop).semantics { liveRegion = LiveRegionMode.Polite },
        shape = shape,
        color = if (backdrop != null) frostedTint(colors.surfaceContainerHigh, .90f) else colors.surfaceContainerHigh,
        contentColor = colors.onSurface
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.VpnKey, null, Modifier.size(20.dp), tint = colors.primary)
                Text(stringResource(Strings.call_vpn_title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                FilledTonalIconButton(onClick = onDismiss, modifier = Modifier.size(44.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = controlFill, contentColor = colors.onSurface)) {
                    Icon(Icons.Outlined.Close, stringResource(Strings.ui_close), Modifier.size(18.dp))
                }
            }
            Text(stringResource(Strings.call_vpn_message), style = MaterialTheme.typography.bodyMedium)
            clients?.let { discovered ->
                FilledTonalButton(onClick = {
                    if (discovered.isEmpty()) openVpnSettings() else chooseClient = true
                }, modifier = Modifier.align(Alignment.End), colors = popupButtonColors()) {
                    Text(stringResource(if (discovered.isEmpty()) Strings.call_vpn_settings else Strings.call_vpn_open_app))
                }
            }
        }
    }
    if (chooseClient) {
        val pickerButtonColors = ButtonDefaults.filledTonalButtonColors(
            containerColor = lerp(colors.inverseSurface, colors.primary, .38f),
            contentColor = colors.inverseOnSurface
        )
        val settingsButtonColors = ButtonDefaults.filledTonalButtonColors(
            containerColor = colors.primary,
            contentColor = colors.onPrimary
        )
        FrostedAlertDialog(
            onDismissRequest = { chooseClient = false },
            containerColor = colors.surfaceContainerHigh,
            title = { Text(stringResource(Strings.call_vpn_choose_app)) },
            text = {
                val scroll = rememberLazyListState()
                val ordered = clients.orEmpty().sortedBy { it.packageName != lastPackage }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)
                        .scrollDecoration(scroll, transparentEdges = true, topFade = 20.dp, bottomFade = 20.dp),
                    state = scroll,
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(ordered, key = VpnClient::packageName) { client ->
                        val recent = stringResource(Strings.call_vpn_last_opened).takeIf { client == lastClient }
                        FilledTonalButton(onClick = { openClient(client) },
                            modifier = Modifier.fillMaxWidth().semantics { recent?.let { stateDescription = it } },
                            shape = RoundedCornerShape(14.dp), colors = pickerButtonColors) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(client.name)
                                if (recent != null) {
                                    Text(recent, Modifier.clearAndSetSemantics {},
                                        style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                FilledTonalButton(onClick = { chooseClient = false; openVpnSettings() }, colors = settingsButtonColors) {
                    Text(stringResource(Strings.call_vpn_settings))
                }
            },
            dismissButton = {
                FilledTonalButton(onClick = { chooseClient = false }, colors = pickerButtonColors) {
                    Text(stringResource(Strings.ui_close))
                }
            }
        )
    }
}

internal data class VpnClient(val packageName: String, val name: String, val launch: Intent)

@Suppress("DEPRECATION")
private fun ConnectivityManager.hasVisibleVpn(): Boolean = try {
    // Include VPNs visible alongside the app's default network.
    allNetworks.any { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
} catch (_: SecurityException) {
    false
}

@Suppress("DEPRECATION")
internal fun vpnClients(packages: PackageManager): List<VpnClient> =
    packages.getInstalledPackages(PackageManager.GET_SERVICES)
        .filter { app -> app.services.orEmpty().any { it.permission == android.Manifest.permission.BIND_VPN_SERVICE } }
        .mapNotNull { app ->
            val launch = packages.getLaunchIntentForPackage(app.packageName) ?: return@mapNotNull null
            val label = app.applicationInfo?.loadLabel(packages)?.toString() ?: app.packageName
            VpnClient(app.packageName, label, launch)
        }.sortedBy { it.name.lowercase() }

private fun Context.tryOpenVpn(intent: Intent): Boolean =
    try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

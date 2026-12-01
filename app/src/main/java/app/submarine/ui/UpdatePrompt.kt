package app.submarine.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import app.submarine.BuildConfig
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal const val UPDATE_REPOSITORY = "https://github.com/jabro23/Submarine"
private const val RELEASE_API = "https://api.github.com/repos/jabro23/Submarine/releases/latest"

internal fun updatePermissionIntent(context: Context) = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
    Uri.fromParts("package", context.packageName, null))

internal fun compatibleAsset(version: String, names: Set<String>, abis: List<String>): String? {
    val prefix = "submarine-$version"
    return (abis.map { "$prefix-$it.apk" } + "$prefix.apk").firstOrNull { it in names }
}

private data class Release(val version: String, val code: Int, val url: String, val size: Long, val digest: String)

private fun connection(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
    connectTimeout = 10000
    readTimeout = 30000
    setRequestProperty("User-Agent", "Submarine/" + BuildConfig.VERSION_NAME)
}

private suspend fun latest(): Release? = withContext(Dispatchers.IO) {
    val http = connection(RELEASE_API)
    val json = try {
        if (http.responseCode == 404) return@withContext null
        JSONObject(http.inputStream.bufferedReader().use { it.readText() })
    } finally { http.disconnect() }
    if (json.optBoolean("draft") || json.optBoolean("prerelease")) return@withContext null
    val tag = json.getString("tag_name")
    val version = tag.removePrefix("v")
    val code = Regex("""0\.1\.(\d+)""").matchEntire(version)?.groupValues?.get(1)?.toIntOrNull() ?: return@withContext null
    if (code <= BuildConfig.VERSION_CODE) return@withContext null
    val assets = json.getJSONArray("assets")
    val available = (0 until assets.length()).map { assets.getJSONObject(it) }.associateBy { it.getString("name") }
    val name = compatibleAsset(version, available.keys, Build.SUPPORTED_ABIS.toList()) ?: return@withContext null
    val asset = available.getValue(name)
    val url = "$UPDATE_REPOSITORY/releases/download/$tag/$name"
    if (asset.getString("browser_download_url") != url) return@withContext null
    Release(version, code, url, asset.getLong("size"), asset.optString("digest"))
}

private suspend fun download(context: Context, release: Release, progress: suspend (Float) -> Unit): File = withContext(Dispatchers.IO) {
    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
    val file = File.createTempFile("update-", ".apk", dir)
    val http = connection(release.url)
    try {
        require(release.size in 1..256L * 1024 * 1024)
        val hash = MessageDigest.getInstance("SHA-256")
        var count = 0L
        var percent = -1
        http.inputStream.use { input -> file.outputStream().use { output ->
            val buffer = ByteArray(65536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                require(count <= release.size)
                output.write(buffer, 0, n)
                hash.update(buffer, 0, n)
                val value = (100 * count / release.size).toInt()
                if (percent != value) { percent = value; progress(value / 100f) }
            }
        } }
        require(count == release.size) { "Загрузка прервалась" }
        if (release.digest.startsWith("sha256:")) {
            require(hash.digest().joinToString("") { "%02x".format(it) } == release.digest.substringAfter(':')) { "Контрольная сумма APK не совпала" }
        }
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        require(archive != null && archive.packageName == context.packageName && archive.longVersionCode == release.code.toLong()
            && archive.longVersionCode > installed.longVersionCode) { "Версия или пакет APK не совпадает" }
        val signers = installed.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        require(signers.isNotEmpty() && signers == archive.signingInfo?.apkContentsSigners?.toSet()) { "Подпись APK не совпадает" }
        file
    } catch (e: Exception) { file.delete(); throw e }
    finally { http.disconnect() }
}

@Composable
internal fun UpdatePrompt() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var launch by remember { mutableIntStateOf(0) }
    var release by remember { mutableStateOf<Release?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var error by remember { mutableStateOf("") }
    var apk by remember { mutableStateOf<File?>(null) }
    DisposableEffect(Unit) {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_START) launch++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(launch) {
        if (launch > 0 && release == null) {
            try { release = latest() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }
    val update = release ?: return
    fun install() {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                val file = apk?.takeIf { it.isFile } ?: download(context, update) { withContext(Dispatchers.Main) { progress = it } }.also { apk = it }
                val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.localizedMessage ?: "Не удалось установить обновление" }
            finally { busy = false }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) install()
        else error = "Для установки разрешите обновления из Submarine."
    }
    fun skip() { if (!busy) { release = null; apk = null; progress = 0f; error = "" } }
    AlertDialog(onDismissRequest = ::skip, title = { Text("Доступна версия " + update.version) },
        text = { Crossfade(busy, label = "Загрузка обновления") { loading ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (loading) {
                    val animated by animateFloatAsState(progress, label = "Прогресс")
                    Text("Загрузка · " + (progress * 100).toInt() + "%")
                    LinearProgressIndicator(
                        progress = { animated },
                        modifier = Modifier.fillMaxWidth(),
                        gapSize = 0.dp,
                        drawStopIndicator = {}
                    )
                } else Text(error.ifEmpty { "Обновление Submarine из GitHub Releases" })
            }
        } }, confirmButton = { if (!busy) SettingsActionButton("Обновить") {
            if (context.packageManager.canRequestPackageInstalls()) install()
            else runCatching { permission.launch(updatePermissionIntent(context)) }.onFailure { error = "Не удалось открыть настройки установки" }
        } }, dismissButton = { if (!busy) SettingsActionButton("Пропустить", ::skip) })
}

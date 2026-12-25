package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Toast
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal const val UPDATE_REPOSITORY = "https://github.com/jabro23/Submarine"
private const val RELEASE_API = "https://api.github.com/repos/jabro23/Submarine/releases/latest"
private const val MAX_RELEASE_JSON = 1024 * 1024
private val DOWNLOAD_HOSTS = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

internal fun updatePermissionIntent(context: Context) = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
    Uri.fromParts("package", context.packageName, null))

internal fun compatibleAsset(version: String, names: Set<String>, abis: List<String>): String? {
    val prefix = "submarine-$version"
    return (abis.map { "$prefix-$it.apk" } + listOf("$prefix.apk", "$prefix-universal.apk")).firstOrNull { it in names }
}

internal fun releaseTagVersion(tag:String):String? {
    val version=tag.removePrefix("v.").removePrefix("v")
    return version.takeIf { releaseVersionCode(it)!=null }
}

private val releaseVersionPattern=Regex("""0\.([1-9]\d*)\.(0|[1-9]\d*)""")

internal fun releaseVersionCode(version:String):Int? {
    val match=releaseVersionPattern.matchEntire(version) ?: return null
    val series=(match.groupValues[1].toIntOrNull()?.toLong() ?: return null)
    val patch=(match.groupValues[2].toIntOrNull()?.toLong() ?: return null)
    if(series<3L && patch==0L) return null
    val offset=when(series) {
        1L -> 0L
        2L -> BuildConfig.VERSION_0_2_BASE.toLong()
        else -> BuildConfig.VERSION_0_2_BASE.toLong()+(series-2L)*1000L
    }
    return (offset+patch).takeIf { it<=Int.MAX_VALUE }?.toInt()
}

internal data class Release(val version: String, val code: Int, val url: String, val size: Long, val digest: String, val notes: String)

private fun connection(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
    connectTimeout = 10000
    readTimeout = 30000
    instanceFollowRedirects = false
    setRequestProperty("User-Agent", "Submarine/" + BuildConfig.VERSION_NAME)
}

private fun assetConnection(url: String): HttpURLConnection {
    var current=URL(url)
    repeat(5) {
        require(current.protocol=="https" && current.host.lowercase(java.util.Locale.ROOT) in DOWNLOAD_HOSTS &&
            current.userInfo==null && current.port in listOf(-1,443)) { "Недопустимый адрес загрузки APK" }
        val http=connection(current.toExternalForm())
        try {
            when(val status=http.responseCode) {
                200 -> return http
                301,302,303,307,308 -> {
                    val location=checkNotNull(http.getHeaderField("Location")) { "GitHub не указал адрес загрузки" }
                    current=URL(current,location)
                }
                else -> error("GitHub вернул HTTP $status при загрузке APK")
            }
        } catch(e:Exception) {
            http.disconnect()
            throw e
        }
        http.disconnect()
    }
    error("Слишком много перенаправлений при загрузке APK")
}

private const val UPDATE_LOG = "SubmarineUpdate"

private suspend fun latest(reason: String): Release? = withContext(Dispatchers.IO) {
    if (Build.VERSION.SDK_INT < 29) return@withContext null
    val http = connection(RELEASE_API)
    http.useCaches = false
    http.setRequestProperty("Cache-Control", "no-cache")
    Log.i(UPDATE_LOG, "check=$reason url=$RELEASE_API installed=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE} localCache=false")
    val json = try {
        val status = http.responseCode
        Log.i(UPDATE_LOG, "HTTP $status age=${http.getHeaderField("Age")} rateRemaining=${http.getHeaderField("X-RateLimit-Remaining")}")
        check(status == 200) { "GitHub вернул HTTP $status" }
        val bytes=http.inputStream.use { input ->
            val output=ByteArrayOutputStream()
            val buffer=ByteArray(8192)
            while(true) {
                val count=input.read(buffer)
                if(count<0) break
                check(output.size()+count<=MAX_RELEASE_JSON) { "Описание релиза слишком велико" }
                output.write(buffer,0,count)
            }
            output.toByteArray()
        }
        JSONObject(bytes.toString(Charsets.UTF_8))
    } finally { http.disconnect() }
    val tag = json.getString("tag_name")
    Log.i(UPDATE_LOG, "received=$tag draft=${json.optBoolean("draft")} prerelease=${json.optBoolean("prerelease")}")
    check(!json.optBoolean("draft") && !json.optBoolean("prerelease")) { "Релиз не является стабильным" }
    val version=releaseTagVersion(tag) ?: error("Неизвестный формат версии $tag")
    val code=checkNotNull(releaseVersionCode(version))
    if (code <= BuildConfig.VERSION_CODE) {
        Log.i(UPDATE_LOG, "up to date: installed=${BuildConfig.VERSION_CODE} received=$code")
        return@withContext null
    }
    val assets = json.getJSONArray("assets")
    val available = (0 until assets.length()).map { assets.getJSONObject(it) }.associateBy { it.getString("name") }
    val name = compatibleAsset(version, available.keys, Build.SUPPORTED_ABIS.toList())
        ?: error("Нет APK для ${Build.SUPPORTED_ABIS.joinToString()}")
    val asset = available.getValue(name)
    val url = "$UPDATE_REPOSITORY/releases/download/$tag/$name"
    check(asset.getString("browser_download_url") == url) { "Адрес APK не соответствует релизу" }
    Log.i(UPDATE_LOG, "selected=$name url=$url")
    Release(version, code, url, asset.getLong("size"), asset.optString("digest"), json.optString("body", "").takeUnless { json.isNull("body") }.orEmpty())
}

@androidx.annotation.RequiresApi(29)
private suspend fun download(context: Context, release: Release, progress: suspend (Float) -> Unit): File = withContext(Dispatchers.IO) {
    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
    val file = File.createTempFile("update-", ".apk", dir)
    var http:HttpURLConnection?=null
    try {
        require(release.size in 1..256L * 1024 * 1024)
        val response=assetConnection(release.url).also { http=it }
        val hash = MessageDigest.getInstance("SHA-256")
        var count = 0L
        var percent = -1
        Log.i(UPDATE_LOG, "download url=${release.url} HTTP ${response.responseCode}")
        response.inputStream.use { input -> file.outputStream().use { output ->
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
        require(archive != null && archive.packageName == context.packageName &&
            archive.versionName == release.version && archive.longVersionCode > installed.longVersionCode) { "Версия или пакет APK не совпадает" }
        val signers = installed.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        require(signers.isNotEmpty() && signers == archive.signingInfo?.apkContentsSigners?.toSet()) { "Подпись APK не совпадает" }
        file
    } catch (e: Exception) { file.delete(); throw e }
    finally { http?.disconnect() }
}

@Composable
internal fun UpdatePrompt(automatic: Boolean, manualRequest: Int, presentationReady:Boolean,
    sceneBackdrop:ScrolledBackdrop?=null,sceneBlur:Float=0f,onVisibilityChanged:(Boolean)->Unit={},
    checkRelease:suspend (String)->Release?=::latest) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var launch by remember(automatic) { mutableIntStateOf(0) }
    var release by remember { mutableStateOf<Release?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var error by remember { mutableStateOf("") }
    var handled by remember { mutableIntStateOf(0) }
    DisposableEffect(automatic) {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        val observer = LifecycleEventObserver { _, event -> if (automatic && event == Lifecycle.Event.ON_START) launch++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val foregroundRequest = launch
    LaunchedEffect(foregroundRequest, manualRequest, automatic) {
        val manual = manualRequest > handled
        if (!manual && (!automatic || foregroundRequest == 0 || release != null)) return@LaunchedEffect
        try {
            release = checkRelease(if (manual) "manual" else "foreground")
            if (manual && release == null) Toast.makeText(context, "Установлена актуальная версия", Toast.LENGTH_SHORT).show()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(UPDATE_LOG, "Release check failed", e)
            if (manual) Toast.makeText(context, "Ошибка проверки: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
        if (manual) handled = manualRequest
    }
    SideEffect { onVisibilityChanged(presentationReady && release!=null) }
    val update = release ?: return
    var apk by remember(update) { mutableStateOf<File?>(null) }
    fun install() {
        if(Build.VERSION.SDK_INT < 29) return
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                val cached = apk?.takeIf { it.isFile }
                Log.i(UPDATE_LOG, "install version=${update.version} cachedDownload=${cached != null}")
                val file = cached ?: download(context, update) { withContext(Dispatchers.Main) { progress = it } }.also { apk = it }
                val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w(UPDATE_LOG, "Install or download failed", e); error = e.localizedMessage ?: "Не удалось установить обновление" }
            finally { busy = false }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) install()
        else error = "Для установки разрешите обновления из Submarine."
    }
    fun skip() { if (!busy) { release = null; apk = null; progress = 0f; error = "" } }
    if(!presentationReady) return
    UpdateReleaseDialog(update.version,update.notes,busy,progress,error,onSkip=::skip,
        sceneBackdrop=sceneBackdrop,sceneBlur=sceneBlur) {
        if (context.packageManager.canRequestPackageInstalls()) install()
        else runCatching { permission.launch(updatePermissionIntent(context)) }.onFailure { error = "Не удалось открыть настройки установки" }
    }
}

@Composable
internal fun UpdateReleaseDialog(version:String,notes:String,busy:Boolean,progress:Float,error:String,
    onSkip:()->Unit,sceneBackdrop:ScrolledBackdrop?=null,sceneBlur:Float=0f,onUpdate:()->Unit) {
    val context=LocalContext.current
    CompositionLocalProvider(LocalCardBackdrop provides null,LocalBlurRadius provides sceneBlur) {
    val shape=AlertDialogDefaults.shape
    val backdrop=if(sceneBackdrop!=null) Modifier.cardBackdrop(shape,sceneBackdrop,minimumBlur=10.dp) else Modifier
    FrostedAlertDialog(onDismissRequest = { if(!busy) onSkip() }, minimumContainerOpacity=.82f,
        shape=shape,modifier=backdrop,useWindowFrost=false,
        containerColor=AlertDialogDefaults.containerColor.copy(alpha=if(sceneBackdrop!=null) .82f else 1f),
        title = { Text(stringResource(LocalizedStrings.ui_available_version) + version) },
        text = { Crossfade(busy, label = "Загрузка обновления") { loading ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (loading) {
                    val animated by animateFloatAsState(progress, label = "Прогресс")
                    Text(stringResource(LocalizedStrings.ui_loading) + (progress * 100).toInt() + "%")
                    LinearProgressIndicator(
                        progress = { animated },
                        modifier = Modifier.fillMaxWidth(),
                        gapSize = 0.dp,
                        drawStopIndicator = {}
                    )
                } else {
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    if (notes.isBlank()) Text(stringResource(LocalizedStrings.ui_submarine_update_from_github_releases))
                    else {
                        Text(stringResource(LocalizedStrings.ui_what_s_new), style = MaterialTheme.typography.titleSmall)
                        val notesScroll=rememberScrollState()
                        val notesScope=rememberCoroutineScope()
                        Box(Modifier.fillMaxWidth()) {
                            Text(notes, Modifier.fillMaxWidth().padding(end=38.dp).heightIn(max=160.dp)
                                .verticalEdgeFade(notesScroll).verticalScroll(notesScroll),style=MaterialTheme.typography.bodyMedium)
                            androidx.compose.animation.AnimatedVisibility(notesScroll.canScrollForward,Modifier.align(Alignment.BottomEnd),
                                enter=fadeIn(tween(160)),exit=fadeOut(tween(160))) {
                                FilledTonalIconButton(
                                    modifier=Modifier.size(34.dp),
                                    onClick={
                                        notesScope.launch {
                                            val next=notesScroll.value+(notesScroll.viewportSize*.8f).toInt()
                                            notesScroll.animateScrollTo(minOf(next,notesScroll.maxValue),tween(300))
                                        }
                                    }
                                ) { Icon(Icons.Rounded.KeyboardArrowDown,stringResource(LocalizedStrings.ui_flick_through_the_description_below)) }
                            }
                        }
                        FilledTonalButton(onClick = {
                            context.getSystemService(android.content.ClipboardManager::class.java)
                                .setPrimaryClip(android.content.ClipData.newPlainText("Submarine $version", notes))
                            if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Описание скопировано", Toast.LENGTH_SHORT).show()
                        }) { Text(stringResource(LocalizedStrings.ui_copy_the_changes)) }
                    }
                }
            }
        } }, confirmButton = { if (!busy) SettingsActionButton(stringResource(LocalizedStrings.ui_update),useGlass=false,onClick=onUpdate) },
        dismissButton = { if (!busy) SettingsActionButton(stringResource(LocalizedStrings.ui_skip),useGlass=false,onClick=onSkip) })
    }
}

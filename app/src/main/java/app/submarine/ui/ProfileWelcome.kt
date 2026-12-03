package app.submarine.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.submarine.Avatar
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable fun ProfileWelcome(repo:Repository, offerSetup:(Boolean)->Unit) {
    val scope=rememberCoroutineScope()
    var creating by rememberSaveable {mutableStateOf(false)}
    var name by rememberSaveable {mutableStateOf("")}
    var status by rememberSaveable {mutableStateOf("")}
    var photo by rememberSaveable {mutableStateOf<Uri?>(null)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {if(it!=null) photo=it}
    val avatar by produceState("",photo) {
        value=""
        try {value=repo.avatarImage(photo)} catch(e:CancellationException){throw e} catch(e:Exception){error=e.localizedMessage.orEmpty();photo=null}
    }
    BackHandler(creating && !busy) {creating=false}
    Surface(Modifier.fillMaxSize()) {
        AnimatedContent(creating,Modifier.fillMaxSize(),transitionSpec={
            val direction=if(targetState) 1 else -1
            (fadeIn(tween(230))+slideInHorizontally(tween(300)) { direction*it/10 }) togetherWith
                (fadeOut(tween(190))+slideOutHorizontally(tween(260)) { -direction*it/12 })
        },label="Создание профиля") { showProfile ->
        if(!showProfile) {
            BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding(),contentAlignment=Alignment.Center) {
                val available=maxHeight
                Column(Modifier.widthIn(max=480.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .heightIn(min=available).padding(horizontal=24.dp,vertical=24.dp),
                    verticalArrangement=Arrangement.Center) {
                    WelcomeOcean()
                    Spacer(Modifier.height(26.dp))
                    Text("Добро пожаловать на\u00a0борт",style=MaterialTheme.typography.headlineLarge,fontWeight=FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text("Создайте профиль или перенесите свой с другого телефона.",style=MaterialTheme.typography.bodyLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(26.dp))
                    Button(modifier=Modifier.fillMaxWidth().heightIn(min=58.dp),shape=RoundedCornerShape(19.dp),onClick={creating=true}) {
                        Icon(Icons.Outlined.PersonAdd,null); Spacer(Modifier.width(12.dp))
                        Text("Создать профиль",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
                        Icon(Icons.AutoMirrored.Outlined.ArrowForward,null)
                    }
                    Spacer(Modifier.height(10.dp))
                    ProfileTransferButton(repo,importing=true)
                }
            }
        } else
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(28.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
            Spacer(Modifier.height(16.dp))
            Text("Ваш профиль",style=MaterialTheme.typography.headlineLarge)
                Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
                    Avatar(name,photo=avatar,size=84.dp)
                    TextButton(onClick={picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))},enabled=!busy) {Text(if(photo==null) "Добавить фото" else "Изменить фото")}
                }
                OutlinedTextField(name,{name=it.take(32)},Modifier.fillMaxWidth(),singleLine=true,label={Text("Имя")})
                OutlinedTextField(status,{status=it.take(80)},Modifier.fillMaxWidth(),singleLine=true,label={Text("Статус · необязательно")})
                Button(modifier=Modifier.fillMaxWidth(),enabled=name.isNotBlank(),onClick={if(busy) return@Button; busy=true;scope.launch {
                    try {offerSetup(true);repo.finishProfile(name,status,photo)} catch(e:CancellationException){throw e} catch(e:Exception){busy=false;offerSetup(false);error=e.localizedMessage.orEmpty()}
                }}) {Text("Начать общение")}
                TextButton(enabled=!busy,onClick={creating=false}) {Text("Назад")}
            if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
        }
        }
    }
}

@Composable internal fun ProfileSetupOffer(open:()->Unit,skip:()->Unit) {
    BackHandler(onBack=skip)
    Box(Modifier.fillMaxSize().systemBarsPadding().padding(24.dp),contentAlignment=Alignment.Center) {
        Surface(Modifier.widthIn(max=460.dp).fillMaxWidth(),shape=RoundedCornerShape(28.dp),
            color=MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                PixelSubmarine(Modifier.size(104.dp,68.dp))
                Text("Профиль готов",style=MaterialTheme.typography.headlineMedium)
                Text("В быстрых настройках можно включить уведомления и проверить разрешения для звонков и работы в фоне.",
                    color=MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick=open,modifier=Modifier.fillMaxWidth().heightIn(min=56.dp),shape=RoundedCornerShape(18.dp)) {
                    Text("Открыть быстрые настройки",Modifier.weight(1f))
                    Icon(Icons.AutoMirrored.Outlined.ArrowForward,null)
                }
                TextButton(onClick=skip,modifier=Modifier.align(Alignment.CenterHorizontally)) { Text("Настроить позже") }
            }
        }
    }
}

@Composable fun ProfileTransferButton(repo:Repository,importing:Boolean=false) {
    val scope=rememberCoroutineScope()
    var uri by rememberSaveable {mutableStateOf<Uri?>(null)}
    var busy by remember {mutableStateOf(false)}
    val feedback=LocalSettingsFeedback.current
    var error by remember {mutableStateOf("")}
    val open=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri=it;error=""}
    val create=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {uri=it;error=""}
    OutlinedButton(modifier=Modifier.fillMaxWidth().then(if(importing) Modifier.heightIn(min=58.dp) else Modifier),shape=if(importing) RoundedCornerShape(19.dp) else ButtonDefaults.outlinedShape,enabled=!busy,onClick={
        if(importing) open.launch(arrayOf("*/*")) else create.launch("Submarine-profile.submarine")
    }) {
        if(importing) {
            Icon(Icons.Outlined.FileOpen,null); Spacer(Modifier.width(12.dp))
            Text("Импортировать профиль",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
        } else Text("Экспорт профиля и ключей")
    }
    uri?.let { file ->
        var password by remember(file) {mutableStateOf("")}
        var confirm by remember(file) {mutableStateOf("")}
        val options=KeyboardOptions(keyboardType=KeyboardType.Password)
        FrostedAlertDialog(onDismissRequest={if(!busy) uri=null},title={Text(if(importing) "Восстановить профиль" else "Защитить файл профиля")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(if(importing) "Введите пароль от файла. После переноса войдите в тот же аккаунт Яндекса на новом телефоне." else "В файле будут ключи, контакты, имя, фото и статус. Группы, переписка и вход в Яндекс остаются на телефоне. Для переноса обновите Submarine у собеседников. Храните пароль отдельно: он даёт доступ к профилю.")
                OutlinedTextField(password,{password=it},enabled=!busy,singleLine=true,label={Text(if(importing) "Пароль от файла" else "Пароль · от 10 символов")},keyboardOptions=options,visualTransformation=PasswordVisualTransformation())
                if(!importing) OutlinedTextField(confirm,{confirm=it},enabled=!busy,singleLine=true,label={Text("Повторите пароль")},keyboardOptions=options,visualTransformation=PasswordVisualTransformation())
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
            }
        },confirmButton={TextButton(enabled=!busy && password.isNotEmpty() && (importing || password.length>=10 && password==confirm),onClick={
            val key=password.toCharArray()
            busy=true;error=""
            scope.launch {
                try {
                    if(importing) repo.importProfile(file,key) else repo.exportProfile(file,key)
                    uri=null; if(!importing) feedback("Профиль и ключи сохранены",true)
                } catch(e:CancellationException) {throw e} catch(e:Exception){error=e.localizedMessage?.takeIf {it.isNotBlank()} ?: "Не удалось обработать файл"}
                finally {key.fill('0');busy=false}
            }
        }) {Text(if(importing) "Восстановить" else "Сохранить")}},dismissButton={TextButton(enabled=!busy,onClick={uri=null}) {Text("Отмена")}})
    }
}

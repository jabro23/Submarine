package app.submarine.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.R
import app.submarine.TrackedTrain
import app.submarine.TrainReminders
import app.submarine.core.*
import app.submarine.data.*
import app.submarine.net.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val trainDateFormat=DateTimeFormatter.ofPattern("dd.MM",Locale.ROOT)
private fun trainClock(instant:Long)=java.text.SimpleDateFormat("HH:mm",Locale.ROOT).format(java.util.Date(instant))
private val trainLightColors=lightColorScheme(
    primary=Color(0xFF155D69),onPrimary=Color.White,primaryContainer=Color(0xFFD8EEF0),onPrimaryContainer=Color(0xFF13454D),
    secondaryContainer=Color(0xFFE4F2F1),onSecondaryContainer=Color(0xFF183331),surface=Color.White,
    onSurface=Color(0xFF181E24),surfaceContainerHigh=Color(0xFFF0F4F6),onSurfaceVariant=Color(0xFF44535B),
    outlineVariant=Color(0xFFC5D0D6)
)

@Composable private fun TrainPopupStyle(backdrop: ScrolledBackdrop?, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val background = colors.surface.copy(alpha = 1f)
    val accent = colors.primary.copy(alpha = 1f)
    MaterialTheme(colorScheme = colors.copy(
        surface = background,
        surfaceContainerHigh = lerp(background, accent, .22f),
        primaryContainer = lerp(background, accent, .34f),
        onPrimaryContainer = colors.onSurface,
        secondaryContainer = lerp(background, accent, .26f),
        onSecondaryContainer = colors.onSurface
    )) {
        if (supportsLiquidGlass) MacroPopupBackdrop(backdrop, content)
        else CompositionLocalProvider(
            LocalBlurRadius provides 0f,
            LocalCardBackdrop provides null,
            LocalScrolledBackdrop provides null,
            content = { PopupControlTheme(background,content) }
        )
    }
}

@Composable private fun TrainScheduleAlert(whiteBackground:Boolean,onDismissRequest:()->Unit,
    title:@Composable ()->Unit,text:@Composable ()->Unit,confirmButton:@Composable ()->Unit) {
    if(whiteBackground) MaterialTheme(colorScheme=trainLightColors) {
        CompositionLocalProvider(LocalBlurRadius provides 0f,LocalCardBackdrop provides null,LocalScrolledBackdrop provides null) {
            FrostedAlertDialog(onDismissRequest=onDismissRequest,title=title,text={ PopupControlTheme(Color.White,text) },confirmButton=confirmButton,
                containerColor=Color.White,minimumContainerOpacity=1f,useWindowFrost=false)
        }
    } else if (supportsLiquidGlass) {
        FrostedAlertDialog(onDismissRequest=onDismissRequest,title=title,text=text,confirmButton=confirmButton)
    } else {
        FrostedAlertDialog(onDismissRequest=onDismissRequest,title=title,text=text,confirmButton=confirmButton,
            containerColor=MaterialTheme.colorScheme.surface,minimumContainerOpacity=1f,useWindowFrost=false)
    }
}

@OptIn(ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable internal fun TrainMacroDialog(repo:Repository,options:TrainMacroOptions,command:TrainCommand,close:()->Unit,
    screenBackdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current,promptForSetup:Boolean=true,
    sendToChat:(suspend (String)->Unit)?=null,
    onWidgetOptions:((TrainMacroOptions)->Unit)?=null) = TrainPopupStyle(screenBackdrop) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val scope=rememberCoroutineScope()
    val store=remember(context.applicationContext) { TrainStore.get(context) }
    val api=remember { TrainApi() }
    val title=stringResource(R.string.train_macro_title)
    var key by remember { mutableStateOf("") }
    var settings by remember { mutableStateOf(false) }
    var date by remember { mutableStateOf(LocalDate.now().plusDays(if(command==TrainCommand.TOMORROW) 1 else 0)) }
    var calendar by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<TrainPicker?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var requestedQuery by remember { mutableStateOf<TrainQuery?>(null) }
    var consumedRefresh by remember { mutableIntStateOf(0) }
    var refreshOnOpen by remember { mutableStateOf(command==TrainCommand.UPDATE || command==TrainCommand.NEXT) }
    var requestError by remember { mutableStateOf<String?>(null) }
    var shownError by remember { mutableStateOf<String?>(null) }
    var share by remember { mutableStateOf<List<TrainTrip>?>(null) }
    var nextOnly by remember { mutableStateOf(command==TrainCommand.NEXT) }
    var favorites by remember { mutableStateOf(false) }
    var filtersOpen by remember { mutableStateOf(false) }
    var attribution by remember(key) { mutableStateOf<TrainAttribution?>(null) }
    val tracked by TrainReminders.active.collectAsState()
    val activeIds=remember(tracked) { tracked.filter { it.profile==repo.identity.id }.mapTo(hashSetOf()) { it.id } }
    var awaitingPermission by remember { mutableStateOf<TrackedTrain?>(null) }
    var notificationHelp by remember { mutableStateOf(false) }
    val now by produceState(System.currentTimeMillis(),lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while(true) { value=System.currentTimeMillis(); delay(1_000) }
        }
    }
    val liveOptions by rememberUpdatedState(options)
    fun update(value:TrainMacroOptions) { scope.launch {
        try { if(onWidgetOptions!=null) onWidgetOptions(value) else repo.updateTrainMacro(value) } catch(e:CancellationException) { throw e }
        catch(_:Exception) { shownError="Проверьте настройки макроса" }
    } }
    fun startTracking(train:TrackedTrain) {
        if(!TrainReminders.canNotify(context)) {
            notificationHelp=true
            return
        }
        scope.launch {
            val saved=try { runInterruptible(Dispatchers.IO) { TrainReminders.track(context.applicationContext,train) } }
                catch(e:CancellationException) { throw e } catch(_:Exception) { false }
            if(!saved) shownError=context.getString(R.string.train_countdown_unavailable)
        }
    }
    val notificationsPermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val train=awaitingPermission
        awaitingPermission=null
        if(train!=null && allowed) startTracking(train)
        else if(train!=null) notificationHelp=true
    }
    fun toggleTracking(train:TrackedTrain) {
        if(train.id in activeIds) {
            scope.launch {
                try { runInterruptible(Dispatchers.IO) { TrainReminders.cancel(context.applicationContext,train.id) } }
                catch(e:CancellationException) { throw e }
                catch(_:Exception) { shownError="Не удалось остановить отсчёт" }
            }
        } else if(Build.VERSION.SDK_INT>=33 &&
            ContextCompat.checkSelfPermission(context,android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) {
            awaitingPermission=train
            notificationsPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else startTracking(train)
    }
    LaunchedEffect(repo) {
        key=runInterruptible(Dispatchers.IO) { store.key(repo.identity.id) }
        if(key.isBlank() && promptForSetup) settings=true
        if(command==TrainCommand.BACK && options.from!=null && options.to!=null) {
            repo.updateTrainMacro(options.copy(from=options.to,to=options.from))
        }
    }
    val from=options.from
    val to=options.to
    val query=from?.takeIf { options.stationMode || to!=null && to.code!=it.code }?.let {
        TrainQuery(it.code,to?.code.takeUnless { options.stationMode },date,options.transfers && !options.stationMode)
    }
    var cache by remember(query) { mutableStateOf<TrainScheduleCache?>(null) }
    var loading by remember(query) { mutableStateOf(false) }
    var scheduleReady by remember(query,key) { mutableStateOf(false) }
    LaunchedEffect(key,scheduleReady) {
        if(scheduleReady && key.isNotBlank() && attribution==null)
            attribution=try { runInterruptible(Dispatchers.IO) { api.copyright(key) } }
            catch(e:CancellationException) { throw e } catch(_:Exception) { null }
    }
    fun refreshSchedule() { requestedQuery=query; refresh++ }
    LaunchedEffect(query,key,options.refreshMinutes,refresh,lifecycle) {
        requestError=null
        val selected=query ?: return@LaunchedEffect
        val saved=runInterruptible(Dispatchers.IO) { store.schedule(selected.cacheKey) }
        cache=saved
        suspend fun publish(saved:TrainScheduleCache?) {
            val before=liveOptions
            if(before.from?.code!=selected.from || !before.stationMode && before.to?.code!=selected.to) return
            val next=saved?.rows?.filter { it.departureInstant?.isAfter(Instant.now())==true }?.minByOrNull { it.departureInstant!! }
            try { repo.updateTrainValues(before,if(saved!=null && next!=null) trainValues(next,before,saved.updated) else emptyMap()) }
            catch(e:CancellationException) { throw e } catch(_:Exception) { /* Schedule display remains available. */ }
        }
        publish(cache)
        val manual=requestedQuery==selected && consumedRefresh!=refresh
        if(manual) consumedRefresh=refresh
        if(key.isBlank() || options.refreshMinutes==-1 && !manual && !refreshOnOpen) {
            scheduleReady=saved!=null
            return@LaunchedEffect
        }
        val explicit=manual || refreshOnOpen && command==TrainCommand.UPDATE
        refreshOnOpen=false
        var attempted=false
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        if(options.refreshMinutes==-1 && attempted) return@repeatOnLifecycle
        if(!attempted && !explicit && saved!=null && System.currentTimeMillis()-saved.updated in 0L..TRAIN_RECENT_SCHEDULE_MS) {
            scheduleReady=true
            attempted=true
            if(options.refreshMinutes<=0) return@repeatOnLifecycle
            delay(options.refreshMinutes*60_000L)
        }
        do {
            loading=true
            requestError=null
            try {
                val result=fetchTrainSchedule(retryTransient=!explicit || attempted) {
                    runInterruptible(Dispatchers.IO) {
                        val rows=api.allDepartures(key,selected)
                        TrainScheduleCache(System.currentTimeMillis(),rows).also { runCatching { store.saveSchedule(selected.cacheKey,it) } }
                    }
                }
                cache=result
                publish(result)
                scheduleReady=true
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                requestError=trainError(e)
                if(e is TrainHttpError && (e.code==401 || e.code==403)) break
            }
            finally { loading=false; attempted=true }
            if(options.refreshMinutes<=0) break
            delay(options.refreshMinutes*60_000L)
        } while(true)
        }
    }
    val allRows=cache?.takeIf { now-it.updated<TRAIN_CACHE_TTL }?.rows.orEmpty()
    val upcoming=allRows.nextTrainTrips(now)
    val countdownTrips=upcoming.toSet()
    val rows=when {
        nextOnly -> upcoming
        options.upcoming -> allRows.filter { it.departureInstant?.toEpochMilli()?.let { at -> at>=now }==true }
        else -> allRows
    }
    val scheduleScroll=rememberLazyListState()
    var selectedTrip by remember(query) { mutableStateOf<TrainTrip?>(null) }
    if(calendar) {
        val initial=date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val pickerState=rememberDatePickerState(initialSelectedDateMillis=initial)
        DatePickerDialog(onDismissRequest={calendar=false},confirmButton={ FilledTonalButton(onClick={
            pickerState.selectedDateMillis?.let { date=Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate(); nextOnly=false }
            calendar=false
        }) { Text("Выбрать") } },dismissButton={ FilledTonalButton(onClick={calendar=false}) { Text(stringResource(android.R.string.cancel)) } }) {
            DatePicker(pickerState)
        }
    }
    TrainScheduleAlert(options.whiteScheduleBackground,onDismissRequest=close,title={
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(title,Modifier.weight(1f))
            FilledTonalIconButton(onClick={favorites=true}) { Icon(Icons.Outlined.Bookmarks,"Сохранённые") }
            FilledTonalIconButton(onClick={settings=true}) { Icon(Icons.Outlined.Settings,"Настройки электричек") }
        }
    },text={
        Column(Modifier.fillMaxWidth().heightIn(max=570.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            PullToRefreshBox(isRefreshing=loading,onRefresh={if(query!=null && !loading && key.isNotBlank()) refreshSchedule()},
                modifier=Modifier.weight(1f)) {
                LazyColumn(Modifier.fillMaxSize().verticalEdgeFade(scheduleScroll),state=scheduleScroll,
                    contentPadding=PaddingValues(top=4.dp,bottom=12.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    item("train-options") {
                        Column {
                            Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                    Row(Modifier.weight(1f),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                        TrainFilterChip(!options.stationMode,{update(options.copy(stationMode=false))},"Маршрут")
                                        TrainFilterChip(options.stationMode,{update(options.copy(stationMode=true))},"Станция")
                                    }
                                    if(!options.stationMode) FilledTonalIconButton(
                                        enabled=from!=null && to!=null,onClick={update(options.copy(from=to,to=from))}
                                    ) { Icon(Icons.Outlined.SwapVert,"Поменять станции местами") }
                                }
                                Text(if(options.stationMode) "Все отправления со станции" else "Электрички между двумя станциями",
                                    style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                TrainStationField(if(options.stationMode) "Станция" else "Откуда",from) { picker=TrainPicker.FROM }
                                if(!options.stationMode) TrainStationField("Куда",to) { picker=TrainPicker.TO }
                                FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.Center) {
                                    val today=LocalDate.now()
                                    TrainFilterChip(date==today,{date=today; nextOnly=false},"Сегодня")
                                    TrainFilterChip(date==today.plusDays(1),{date=today.plusDays(1); nextOnly=false},"Завтра")
                                    FilledTonalIconButton(onClick={calendar=true}) {
                                        Icon(Icons.Outlined.CalendarToday,"Календарь")
                                    }
                                    TrainFilterChip(filtersOpen,{filtersOpen=!filtersOpen},"Фильтры",leadingIcon={
                                        val colors=MaterialTheme.colorScheme
                                        Icon(Icons.Outlined.Tune,null,Modifier.size(16.dp),
                                            tint=if(filtersOpen) colors.onPrimaryContainer else colors.onSurfaceVariant)
                                    })
                                }
                                if(date!=LocalDate.now() && date!=LocalDate.now().plusDays(1)) {
                                    Text("Дата: ${date.format(trainDateFormat)}",style=MaterialTheme.typography.labelMedium)
                                }
                            }
                            AnimatedVisibility(filtersOpen,enter=fadeIn(tween(190))+expandVertically(tween(230),expandFrom=Alignment.Top),
                                exit=fadeOut(tween(155))+shrinkVertically(tween(230),shrinkTowards=Alignment.Top)) {
                                FlowRow(Modifier.padding(top=6.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                    TrainFilterChip(options.upcoming || nextOnly,{
                                        val showUpcoming=!(options.upcoming || nextOnly)
                                        nextOnly=false
                                        update(options.copy(upcoming=showUpcoming))
                                    },"Предстоящие")
                                    if(!options.stationMode) TrainFilterChip(options.transfers,
                                        {update(options.copy(transfers=!options.transfers))},"С пересадками")
                                }
                            }
                        }
                    }
                    item("train-updated") {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                            val angle=if(loading) {
                                rememberInfiniteTransition(label="Schedule refresh").animateFloat(0f,360f,
                                    infiniteRepeatable(tween(1000,easing=LinearEasing)),label="Refresh icon").value
                            } else 0f
                            Column(Modifier.weight(1f)) {
                                Text("Расписание",style=MaterialTheme.typography.titleMedium)
                                Text(if(loading) "Обновление…" else trainUpdated(cache?.updated,now),maxLines=1,
                                    softWrap=false,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelMedium)
                            }
                            FilledTonalIconButton(enabled=query!=null && key.isNotBlank() && !loading,onClick=::refreshSchedule) {
                                Icon(Icons.Outlined.Refresh,"Обновить расписание",Modifier.rotate(angle))
                            }
                            if(from!=null) {
                                val route=to?.takeUnless { options.stationMode }?.let { TrainRoute(from,it) }
                                val favorite=if(route==null) options.stations.any { it.code==from.code } else route in options.routes
                                FilledTonalIconButton(onClick={ update(if(route==null) options.copy(stations=toggleFavorite(options.stations,from))
                                    else options.copy(routes=toggleFavorite(options.routes,route))) }) {
                                    Icon(if(favorite) Icons.Outlined.Star else Icons.Outlined.StarOutline,"Избранное")
                                }
                            }
                        }
                    }
                    if(requestError!=null) item { Text(requestError.orEmpty()+if(cache!=null) " · Показаны сохранённые данные" else "",color=MaterialTheme.colorScheme.error,
                        style=MaterialTheme.typography.bodySmall) }
                    shownError?.let { note -> item { Text(note,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.labelSmall) } }
                    if(loading && cache==null) items(3) { LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical=14.dp)) }
                    else if(rows.isEmpty()) item {
                        Text(when { key.isBlank() -> "Укажите ключ Яндекс Расписаний"; query==null -> "Выберите станции";
                            cache==null -> "Обновите расписание"; else -> "Подходящих электричек нет" },Modifier.padding(10.dp))
                    }
                    itemsIndexed(rows,key={index,trip -> "${trip.uid}/${trip.departure}/$index"}) { _,trip ->
                        val destination=to?.takeUnless { options.stationMode }
                        val train=remember(trip,from,destination,options.reminders,repo.identity.id) {
                            trackableTrain(trip,repo.identity.id,from,destination,options.reminders)
                        }
                        TrainTripCard(trip,trip in countdownTrips,now,from,destination,
                            onOpen={selectedTrip=trip},onShare={share=listOf(trip)},tracking=train!=null && train.id in activeIds,
                            onTrack=train?.takeIf { it.departure>now }?.let { candidate -> { toggleTracking(candidate) } })
                    }
                    item("train-credit") { TrainCredit(attribution) }
                }
            }
            if(allRows.isNotEmpty()) FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp,Alignment.End)) {
                FilledTonalButton(onClick={share=upcoming},enabled=upcoming.isNotEmpty(),
                    contentPadding=PaddingValues(horizontal=10.dp,vertical=6.dp)) {
                    Text("Ближайшие 3",maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                }
                FilledTonalButton(onClick={share=allRows},contentPadding=PaddingValues(horizontal=10.dp,vertical=6.dp)) {
                    Text("Весь день",maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                }
            }
        }
    },confirmButton={FilledTonalButton(onClick=close) { Text(stringResource(R.string.ui_close)) }})
    if(notificationHelp) FrostedAlertDialog(onDismissRequest={notificationHelp=false},
        text={ Text(stringResource(R.string.train_countdown_notifications_needed)) },
        confirmButton={FilledTonalButton(onClick={
            notificationHelp=false
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName))
        }) { Text(stringResource(R.string.train_countdown_notification_settings)) }},
        dismissButton={FilledTonalButton(onClick={notificationHelp=false}) { Text(stringResource(R.string.ui_close)) }})
    if(settings) TrainMacroPreferences(repo,options,store,api,key,close={settings=false},onKey={key=it},onClear={cache=null})
    picker?.let { entry -> TrainPickDialog(entry,store,api,key,options,onDismiss={picker=null},chooseStation={ station ->
        val recent=(listOf(station)+options.recent.filterNot { it.code==station.code }).take(12)
        update(if(entry==TrainPicker.FROM) options.copy(from=station,recent=recent) else options.copy(to=station,recent=recent))
        picker=null
    },choosePlace={ value ->
        update(when(entry) {
            TrainPicker.COUNTRY -> options.copy(country=value,region="",city="")
            TrainPicker.REGION -> options.copy(region=value,city="")
            else -> options.copy(city=value)
        })
        picker=null
    },browse={picker=it}) }
    if(favorites) FrostedAlertDialog(onDismissRequest={favorites=false},title={Text("Сохранённые маршруты")},text={
        val scroll=rememberLazyListState()
        LazyColumn(Modifier.heightIn(max=400.dp).verticalEdgeFade(scroll),state=scroll,verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(options.routes.isEmpty() && options.stations.isEmpty()) item { Text("Сохраните маршрут или станцию кнопкой со звездой") }
            itemsIndexed(options.routes) { _,route -> FilledTonalButton(modifier=Modifier.fillMaxWidth(),onClick={
                update(options.copy(from=route.from,to=route.to,stationMode=false)); favorites=false
            }) { Text("${route.from.name} → ${route.to.name}") } }
            itemsIndexed(options.stations) { _,station -> FilledTonalButton(modifier=Modifier.fillMaxWidth(),onClick={
                update(options.copy(from=station,stationMode=true)); favorites=false
            }) { Text(station.name) } }
        }
    },confirmButton={FilledTonalButton(onClick={favorites=false}) { Text(stringResource(R.string.ui_close)) }})
    selectedTrip?.let { trip -> TrainRouteDetails(trip,query,date,store,api,key,options.whiteScheduleBackground,close={selectedTrip=null}) }
    share?.let { selection ->
        val text=trainShare(options,selection,cache?.updated,attribution?.url)
        val send=sendToChat?.let { action ->
            {
                scope.launch {
                    try { action(text); share=null } catch(e:CancellationException) { throw e }
                    catch(_:Exception) { shownError="Не удалось отправить расписание"; share=null }
                }
                Unit
            }
        }
        TrainShareDialog(selection,options,now,countdownTrips,cache?.updated,text,close={share=null},send=send)
    }
}

private fun trackableTrain(trip:TrainTrip,profile:String,from:TrainStation?,to:TrainStation?,settings:TrainReminderSettings):TrackedTrain? {
    val departure=trip.departureInstant?.toEpochMilli() ?: return null
    val id=digest("$profile/${from?.code}/${trip.uid ?: trip.title}/${trip.number}/$departure".toByteArray())
    val title=trip.number?.let { "Электричка № $it" } ?: "Электричка"
    val route=if(from!=null && to!=null) "${from.name} → ${to.name}" else trip.title.ifBlank { from?.name.orEmpty() }
    return TrackedTrain(id,profile,title,route,departure,settings)
}

@Composable private fun TrainStationField(label:String,station:TrainStation?,onClick:()->Unit) {
    FilledTonalButton(onClick=onClick,modifier=Modifier.fillMaxWidth(),
        contentPadding=PaddingValues(horizontal=14.dp,vertical=7.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label,style=MaterialTheme.typography.labelSmall)
            if(station!=null) Text(station.name,style=MaterialTheme.typography.bodyMedium,fontWeight=FontWeight.Bold)
        }
        Spacer(Modifier.width(6.dp))
        Icon(Icons.Outlined.ExpandMore,null,Modifier.size(18.dp))
    }
}

@Composable private fun TrainFilterChip(selected:Boolean,onClick:()->Unit,label:String,leadingIcon:(@Composable ()->Unit)?=null) {
    MacroFilterChip(selected,onClick,label={Text(label,maxLines=1)},leadingIcon=leadingIcon)
}

private enum class TrainPicker(val title:String,val level:Int=-1) {
    FROM("Станция отправления"),TO("Станция прибытия"),COUNTRY("Страна",0),REGION("Регион",1),CITY("Город",2)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun TrainPickDialog(picker:TrainPicker,store:TrainStore,api:TrainApi,key:String,options:TrainMacroOptions,
    onDismiss:()->Unit,chooseStation:(TrainStation)->Unit,choosePlace:(String)->Unit,browse:(TrainPicker)->Unit) {
    var filter by remember(picker) { mutableStateOf("") }
    var everywhere by remember(picker) { mutableStateOf(false) }
    var catalog by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var found by remember(picker) { mutableStateOf(emptyList<TrainStation>()) }
    var places by remember(picker) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(key,retry) {
        loading=true
        error=null
        try {
            catalog=runInterruptible(Dispatchers.IO) {
                if(!store.catalogAvailable() && key.isNotBlank()) api.stations(key,store::replaceCatalog)
                store.catalogAvailable()
            }
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) { error=trainError(e) }
        finally { loading=false }
    }
    LaunchedEffect(catalog,picker,filter,options.country,options.region,options.city,everywhere) {
        if(!catalog) return@LaunchedEffect
        delay(120)
        if(picker.level>=0) places=runInterruptible(Dispatchers.IO) { store.places(picker.level,filter,options.country,options.region) }
        else found=runInterruptible(Dispatchers.IO) {
            store.stations(filter,options.country.takeUnless { everywhere }.orEmpty(),options.region.takeUnless { everywhere }.orEmpty(),
                options.city.takeUnless { everywhere }.orEmpty())
        }
    }
    val recent=(options.stations+options.recent).distinctBy { it.code }.filter { station ->
        filter.isBlank() || trainSearchText(station.name).contains(trainSearchText(filter))
    }
    val scroll=rememberLazyListState()
    FrostedAlertDialog(onDismissRequest=onDismiss,title={Text(picker.title)},text={
        Column(Modifier.fillMaxWidth().heightIn(max=460.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            if(picker.level<0) FlowRow(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                for((entry,value) in listOf(TrainPicker.COUNTRY to options.country,TrainPicker.REGION to options.region,TrainPicker.CITY to options.city)) {
                    MacroFilterChip(value.isNotEmpty(),{browse(entry)},label={Text(value.ifEmpty { entry.title },maxLines=1)})
                }
                MacroFilterChip(everywhere,{everywhere=!everywhere},label={Text("Вне выбранного города")})
            }
            OutlinedTextField(filter,{filter=it.take(100)},Modifier.fillMaxWidth(),singleLine=true,
                leadingIcon={Icon(Icons.Outlined.Search,null)},placeholder={Text("Поиск")},shape=RoundedCornerShape(18.dp))
            if(loading) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Загрузка каталога станций…") }
            if(error!=null) { Text(error.orEmpty(),color=MaterialTheme.colorScheme.error); FilledTonalButton(onClick={retry++}) { Text("Повторить") } }
            if(!catalog && !loading && key.isBlank()) Text("Сначала укажите ключ Яндекс Расписаний")
            LazyColumn(Modifier.fillMaxWidth().weight(1f,fill=false).verticalEdgeFade(scroll),state=scroll,
                contentPadding=PaddingValues(vertical=6.dp)) {
                if(picker.level>=0) {
                    item { FilledTonalButton(onClick={choosePlace("")}) { Text("Все") } }
                    itemsIndexed(places) { _,place -> FilledTonalButton(onClick={choosePlace(place)},modifier=Modifier.fillMaxWidth()) { Text(place) } }
                } else {
                    val stations=(if(filter.isBlank()) recent+found else found+recent).distinctBy { it.code }
                    itemsIndexed(stations,key={_,station -> station.code}) { _,station ->
                        FilledTonalButton(onClick={chooseStation(station)},modifier=Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(station.name)
                                if(station.place.isNotBlank()) Text(station.place,style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    if(stations.isEmpty() && catalog && !loading) item { Text("Станции не найдены") }
                }
            }
        }
    },confirmButton={FilledTonalButton(onClick=onDismiss){Text(stringResource(android.R.string.cancel))}})
}

@Composable private fun TrainTripCard(trip:TrainTrip,nearest:Boolean,now:Long,from:TrainStation?,to:TrainStation?,
    onOpen:(()->Unit)?=null,onShare:(()->Unit)?=null,tracking:Boolean=false,onTrack:(()->Unit)?=null) {
    val remaining=trip.departureInstant?.toEpochMilli()?.let { (it-now+999)/1000 }?.takeIf { it>=0L }
    val colors=MaterialTheme.colorScheme
    val shape=RoundedCornerShape(20.dp)
    val cardColor=macroResultColor(nearest || tracking)
    val modifier=Modifier.fillMaxWidth().then(if(cardColor.alpha<1f) Modifier.popupBackdrop(shape) else Modifier)
    val border=androidx.compose.foundation.BorderStroke(1.dp,lerp(cardColor.copy(alpha=1f),colors.onSurface,.15f))
    val cardButtons=IconButtonDefaults.filledTonalIconButtonColors(
        containerColor=popupControlFill(cardColor,colors.onSurface),contentColor=colors.onSurface
    )
    val card:@Composable ()->Unit={
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Text(trip.number?.let { "Электричка № $it" } ?: "Электричка",Modifier.weight(1f),
                    style=MaterialTheme.typography.titleSmall,fontWeight=FontWeight.Bold,maxLines=2)
                if(onTrack!=null) FilledTonalIconButton(onClick=onTrack,modifier=Modifier.size(36.dp),colors=cardButtons) {
                    Icon(if(tracking) Icons.Outlined.NotificationsActive else Icons.Outlined.NotificationsNone,
                        stringResource(if(tracking) R.string.train_stop_countdown else R.string.train_track_departure),Modifier.size(18.dp),
                        tint=if(tracking) MaterialTheme.colorScheme.primary else LocalContentColor.current)
                }
                if(onShare!=null) FilledTonalIconButton(onClick=onShare,modifier=Modifier.size(36.dp),colors=cardButtons) {
                    Icon(Icons.Outlined.Share,"Поделиться электричкой",Modifier.size(17.dp))
                }
            }
            if((nearest || tracking) && remaining!=null) TrainCountdown(remaining)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                TrainTimeColumn("Отправление",trip.departureLabel,from?.name,Modifier.weight(1f))
                if(trip.arrivalLabel!=null || to!=null) TrainTimeColumn("Прибытие",trip.arrivalLabel,to?.name,Modifier.weight(1f))
            }
            trip.title.takeIf(String::isNotBlank)?.let {
                Text(it,style=MaterialTheme.typography.bodyMedium,fontWeight=FontWeight.Bold,maxLines=3,overflow=TextOverflow.Ellipsis)
            }
            val details=listOfNotNull(trip.duration?.let { "$it мин в пути" },trip.carrier,trip.fare,
                "С пересадками".takeIf { trip.transfers }).joinToString(" · ")
            if(details.isNotEmpty()) Text(details,style=MaterialTheme.typography.bodySmall)
            HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant.copy(alpha=.65f))
            Text(trip.departurePlatform?.let { "Путь / платформа: $it" } ?: "Путь не указан",style=MaterialTheme.typography.labelMedium)
            trip.arrivalPlatform?.let { Text("Прибытие · путь / платформа: $it",style=MaterialTheme.typography.labelMedium) }
        }
    }
    if(onOpen==null) Surface(modifier,shape=shape,color=cardColor,contentColor=colors.onSurface,border=border,content=card)
    else Surface(onClick=onOpen,modifier=modifier,shape=shape,color=cardColor,contentColor=colors.onSurface,border=border,content=card)
}

@Composable private fun TrainTimeColumn(label:String,time:String?,station:String?,modifier:Modifier) {
    Column(modifier) {
        Text(label,style=MaterialTheme.typography.labelSmall)
        Text(time ?: "—",style=MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings="tnum"),fontWeight=FontWeight.Bold)
        station?.let { Text(it,style=MaterialTheme.typography.bodyMedium,fontWeight=FontWeight.Bold,maxLines=2,overflow=TextOverflow.Ellipsis) }
    }
}

@Composable private fun TrainCountdown(seconds:Long) {
    val urgency=trainUrgency(seconds)
    val (background,ink)=when(urgency) {
        TrainUrgency.LATER -> Color(0xffd7f0dc) to Color(0xff174a2a)
        TrainUrgency.APPROACHING -> Color(0xffffe5c4) to Color(0xff683908)
        TrainUrgency.SOON -> Color(0xffffdad8) to Color(0xff7f211f)
    }
    val time=if(seconds>=3600) "%d ч %02d мин".format(seconds/3600,seconds%3600/60)
        else "%d мин %02d с".format(seconds/60,seconds%60)
    Surface(shape=RoundedCornerShape(20.dp),color=background,contentColor=ink) {
        Text("Через $time",Modifier.padding(horizontal=10.dp,vertical=5.dp),
            style=MaterialTheme.typography.labelMedium.copy(fontFeatureSettings="tnum"),fontWeight=FontWeight.Bold)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun TrainRouteDetails(trip:TrainTrip,query:TrainQuery?,date:LocalDate,store:TrainStore,api:TrainApi,key:String,
    whiteBackground:Boolean,close:()->Unit) {
    var leg by remember(trip) { mutableStateOf(trip.legs.firstOrNull() ?: trip) }
    var all by remember { mutableStateOf(false) }
    var stops by remember(leg) { mutableStateOf(emptyList<TrainStop>()) }
    var loading by remember(leg) { mutableStateOf(false) }
    var error by remember(leg) { mutableStateOf<String?>(null) }
    LaunchedEffect(leg,key,date) {
        val uid=leg.uid ?: return@LaunchedEffect
        val id="$uid/$date"
        loading=true
        try {
            val saved=runInterruptible(Dispatchers.IO) { store.thread(id) }
            if(saved!=null) stops=saved.stops
            else if(key.isNotBlank()) stops=runInterruptible(Dispatchers.IO) {
                api.thread(key,uid,date).also { store.saveThread(id,TrainThreadCache(System.currentTimeMillis(),it)) }
            }
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) { error=trainError(e) }
        finally { loading=false }
    }
    val first=stops.indexOfFirst { query!=null && it.code==query.from }
    val last=if(first>=0 && query?.to!=null) (first until stops.size).firstOrNull { stops[it].code==query.to } ?: -1 else -1
    val visible=if(!all && first>=0 && last>=first) stops.subList(first,last+1) else stops
    TrainScheduleAlert(whiteBackground,onDismissRequest=close,title={Text(leg.title.ifBlank { "Маршрут электрички" },maxLines=3)},text={
        Column(Modifier.heightIn(max=490.dp)) {
            if(trip.legs.size>1) FlowRow(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                trip.legs.forEachIndexed { index,item -> MacroFilterChip(leg==item,{leg=item},label={Text(item.number ?: "Участок ${index+1}")}) }
            }
            if(first>=0 && last>=first) Row(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                MacroFilterChip(!all,{all=false},label={Text("Участок")})
                MacroFilterChip(all,{all=true},label={Text("Весь маршрут")})
            }
            if(loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
            if(!loading && visible.isEmpty()) Text(leg.stopsHint ?: "Промежуточные остановки не указаны")
            AnimatedVisibility(visible.isNotEmpty(),enter=fadeIn(),exit=fadeOut()) {
                val scroll=rememberLazyListState()
                LazyColumn(Modifier.fillMaxWidth().verticalEdgeFade(scroll),state=scroll,verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    itemsIndexed(visible) { _,stop ->
                        val highlight=stop.code==query?.from || query?.to!=null && stop.code==query.to
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.fillMaxHeight().width(3.dp).background(if(highlight) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant,RoundedCornerShape(3.dp)))
                            Column(Modifier.padding(vertical=4.dp)) {
                                Text(stop.name,color=if(highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                Text(listOfNotNull(trainTime(stop.arrival)?.let { "Приб. $it" },trainTime(stop.departure)?.let { "Отпр. $it" },
                                    stop.seconds?.takeIf { it>0 }?.let { "Стоянка ${it/60} мин ${it%60} с" },stop.platform).joinToString(" · "),
                                    style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    },confirmButton={ FilledTonalButton(onClick=close) { Text(stringResource(R.string.ui_close)) } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun TrainShareDialog(trips:List<TrainTrip>,options:TrainMacroOptions,now:Long,countdownTrips:Set<TrainTrip>,updated:Long?,
    text:String,close:()->Unit,send:(()->Unit)?) {
    val context=LocalContext.current
    val scroll=rememberLazyListState()
    TrainScheduleAlert(options.whiteScheduleBackground,onDismissRequest=close,title={Text("Поделиться расписанием")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(trainUpdated(updated,now),style=MaterialTheme.typography.labelMedium,maxLines=1)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=430.dp).verticalEdgeFade(scroll),state=scroll,
                contentPadding=PaddingValues(vertical=6.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                itemsIndexed(trips) { _,trip -> TrainTripCard(trip,trip in countdownTrips,now,options.from,options.to?.takeUnless { options.stationMode }) }
            }
        }
    },confirmButton={ Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        FilledTonalIconButton(onClick={
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Электрички",text)); close()
        }) { Icon(Icons.Outlined.ContentCopy,"Копировать") }
        FilledTonalIconButton(onClick={context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT,text),null)); close()}) { Icon(Icons.Outlined.Share,"Поделиться") }
        if(send!=null) Button(onClick=send,modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=8.dp)) {
            Text("Отправить в чат",maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
        } else FilledTonalButton(onClick=close,modifier=Modifier.weight(1f)) { Text(stringResource(R.string.ui_close)) }
    } })
}

@Composable private fun TrainCredit(attribution:TrainAttribution?) {
    val handler=LocalUriHandler.current
    val banner=attribution?.banner
    if(banner!=null) key(banner) {
        AndroidView(factory={ context -> android.webkit.WebView(context).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            settings.allowFileAccess=false
            settings.allowContentAccess=false
            settings.javaScriptEnabled=false
            settings.useWideViewPort=true
            settings.loadWithOverviewMode=true
            webViewClient=object:android.webkit.WebViewClient() {
                override fun shouldOverrideUrlLoading(view:android.webkit.WebView,request:android.webkit.WebResourceRequest):Boolean =
                    request.url.toString()!=banner
            }
            loadUrl(banner)
        } },modifier=Modifier.fillMaxWidth().height(40.dp),onRelease={it.destroy()})
    }
    FilledTonalButton(onClick={handler.openUri(attribution?.url ?: "https://rasp.yandex.ru/")}) {
        Text(attribution?.title ?: "Данные предоставлены сервисом Яндекс Расписания",style=MaterialTheme.typography.labelSmall)
    }
}

private fun trainUpdated(updated:Long?,now:Long):String {
    updated ?: return "Данные ещё не загружены"
    val age=((now-updated).coerceAtLeast(0L))/60_000
    if(age==0L) return "Обновлено только что"
    if(age<60) return "Обновлено $age мин назад"
    val day=Instant.ofEpochMilli(updated).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    val today=LocalDate.now()
    val label=when(day) { today -> "сегодня"; today.minusDays(1) -> "вчера"; else -> day.format(trainDateFormat) }
    return "Обновлено $label в ${trainClock(updated)}"
}

internal fun trainError(error:Exception)=when((error as? TrainHttpError)?.code) {
    401,403 -> "Проверьте ключ Яндекс Расписаний"
    429 -> "Лимит запросов. Повторите позже"
    500,502,503,504 -> "Яндекс Расписания временно недоступны"
    else -> "Не удалось обновить"
}

private fun <T> toggleFavorite(values:List<T>,item:T)=if(item in values) values-item else (listOf(item)+values).take(20)

private fun trainShare(options:TrainMacroOptions,rows:List<TrainTrip>,updated:Long?,source:String?):String {
    val route=listOfNotNull(options.from?.name,options.to?.name.takeUnless { options.stationMode }).joinToString(" → ")
    val header="🚆 $route\n\n"
    val footer="\n"+(updated?.let { "Обновлено: ${java.text.SimpleDateFormat("dd.MM HH:mm",Locale.ROOT).format(java.util.Date(it))}\n" }.orEmpty())+
        "Источник: Яндекс Расписания ${source ?: "https://rasp.yandex.ru/"}"
    return buildString {
        append(header)
        for(trip in rows) {
            val entry=listOfNotNull(listOfNotNull(trip.departureLabel,trip.arrivalLabel).joinToString(" → "),
                trip.number?.let { "№ $it" },trip.title.takeIf(String::isNotBlank),trip.duration?.let { "$it мин" },
                trip.departurePlatform?.let { "Путь / платформа: $it" } ?: "Путь не указан").joinToString(" · ")+"\n"
            if(length+entry.length+footer.length>2950) { append("…\n"); break }
            append(entry)
        }
        append(footer)
    }
}

private fun trainValues(trip:TrainTrip,options:TrainMacroOptions,updated:Long):Map<String,MacroValue> {
    val route=listOfNotNull(options.from?.name,options.to?.name.takeUnless { options.stationMode }).joinToString(" → ")
    val times=listOfNotNull(trip.departureLabel,trip.arrivalLabel).joinToString(" → ").ifBlank { null }
    return mapOf("train" to times,"train_next" to times,"train_number" to trip.number,"train_departure" to trip.departureLabel,
        "train_arrival" to trip.arrivalLabel,"train_platform" to trip.departurePlatform,"train_route" to route,
        "train_duration" to trip.duration?.let { "$it мин" },"train_updated" to trainClock(updated))
        .mapNotNull { (name,value) -> value?.take(100)?.takeIf(String::isNotBlank)?.let {
            name to MacroValue(text=it,updatedAt=updated,checkedAt=updated,staleAt=updated+TRAIN_CACHE_TTL)
        } }.toMap()
}

package app.submarine.widget

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import app.submarine.R
import app.submarine.SubmarineApp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

private const val REFRESH="app.submarine.widget.REFRESH_MACRO"
internal const val EXTRA_MACRO_WIDGET_KIND="app.submarine.widget.MACRO_KIND"
internal const val EXTRA_MACRO_WIDGET_OPEN="app.submarine.widget.MACRO_OPEN"

internal object MacroWidgetState {
    private const val PERIODIC=71631
    private const val EXPIRY=71632
    private const val ARTWORK=71633
    private val manualRequests=ConcurrentHashMap<Int,Long>()
    private val main=Handler(Looper.getMainLooper())


    fun component(context:Context,kind:MacroWidgetKind)=ComponentName(context,when(kind) {
        MacroWidgetKind.TRAINS -> TrainDeparturesWidget::class.java
        MacroWidgetKind.WEATHER -> WeatherHomeWidget::class.java
    })
    private fun prefs(context:Context)=context.getSharedPreferences("macro-widgets",Context.MODE_PRIVATE)
    private fun manager(context:Context)=AppWidgetManager.getInstance(context)
    fun ids(context:Context,kind:MacroWidgetKind)=manager(context).getAppWidgetIds(component(context,kind))
    fun kind(context:Context,id:Int)=manager(context).getAppWidgetInfo(id)?.provider?.let { provider ->
        MacroWidgetKind.entries.firstOrNull { provider==component(context,it) }
    }
    private fun all(context:Context)=MacroWidgetKind.entries.flatMap { kind -> ids(context,kind).map { kind to it } }
    fun options(context:Context,id:Int)=prefs(context).getString("options-$id",null)?.let {
        runCatching { Json.decodeFromString<MacroWidgetOptions>(it) }.getOrNull()
    } ?: MacroWidgetOptions()

    fun save(context:Context,id:Int,value:MacroWidgetOptions) {
        val kind=kind(context,id) ?: return
        val old=options(context,id)
        prefs(context).edit().putString("options-$id",Json.encodeToString(MacroWidgetOptions.serializer(),value)).apply()
        draw(context,id,kind)
        schedule(context)
        val repo=(context.applicationContext as SubmarineApp).repository
        val profile=repo.identity.id
        val state=repo.state.value
        if(macroWidgetIdentity(context,kind,profile,state,old)!=macroWidgetIdentity(context,kind,profile,state,value))
            refresh(context,id,manual=false)
    }

    fun deleted(context:Context,ids:IntArray) {
        val scheduler=context.getSystemService(JobScheduler::class.java)
        val edit=prefs(context).edit()
        for(id in ids) {
            for(prefix in listOf("options","card","key","checked","hour-page")) edit.remove("$prefix-$id")
            scheduler.cancel(manualId(id))
            scheduler.cancel(backgroundId(id))
            manualRequests.remove(id)
        }
        edit.apply()
        schedule(context)
        scheduleExpiry(context)
    }

    suspend fun observe(app:SubmarineApp) {
        val repo=app.repository
        combine(repo.ready,repo.state,app.profileSession.signedOut) { ready,state,signedOut ->
            listOf(ready,signedOut,state.trainMacro.enabled,state.trainMacro.from,state.trainMacro.to,state.trainMacro.stationMode,
                state.trainMacro.transfers,state.weatherMacroEnabled)
        }.distinctUntilChanged().collect {
            schedule(app)
            for((kind,id) in all(app)) {
                draw(app,id,kind)
                if(repo.ready.value && available(app,kind) && card(app,id,kind)==null) refresh(app,id,manual=false)
            }
        }
    }

    fun weatherCityChanged(context:Context) {
        for(id in ids(context,MacroWidgetKind.WEATHER)) if(options(context,id).city==null) {
            draw(context,id,MacroWidgetKind.WEATHER)
            refresh(context,id,manual=false)
        }
    }

    private fun available(app:SubmarineApp,kind:MacroWidgetKind)=!app.profileSession.signedOut.value && kind.enabled(app.repository.state.value)
    private fun backgroundId(id:Int)=Int.MAX_VALUE-id
    private fun manualId(id:Int)=Int.MAX_VALUE/2-id
    private fun job(context:Context,id:Int)=JobInfo.Builder(id,ComponentName(context,MacroWidgetJob::class.java))

    fun schedule(context:Context) {
        val app=context.applicationContext as SubmarineApp
        val minutes=all(context).asSequence().filter { available(app,it.first) }.map { options(context,it.second).minutes }
            .filter { it>0 && it in macroWidgetIntervals }.minOrNull()
        val scheduler=context.getSystemService(JobScheduler::class.java)
        scheduleArtwork(context)
        if(minutes==null) scheduler.cancel(PERIODIC)
        else if(scheduler.getPendingJob(PERIODIC)?.intervalMillis!=minutes*60_000L) {
            scheduler.schedule(job(context,PERIODIC).setPeriodic(minutes*60_000L).setPersisted(true).build())
        }
    }

    fun refresh(context:Context,id:Int,manual:Boolean) {
        val kind=kind(context,id) ?: return
        val scheduler=context.getSystemService(JobScheduler::class.java)
        val extras=PersistableBundle().apply { putInt("widget",id); putBoolean("manual",manual) }
        if(!manual) {
            if(!manualRequests.containsKey(id))
                scheduler.schedule(job(context,backgroundId(id)).setOverrideDeadline(0).setExtras(extras).build())
            return
        }
        val now=SystemClock.elapsedRealtime()
        if(manualRequests.putIfAbsent(id,now)!=null) return
        scheduler.cancel(backgroundId(id))
        draw(context,id,kind)
        val started=Build.VERSION.SDK_INT>=31 &&
            scheduler.schedule(job(context,manualId(id)).setExpedited(true).setExtras(extras).build())==JobScheduler.RESULT_SUCCESS
        if(!started && scheduler.schedule(job(context,manualId(id)).setOverrideDeadline(0).setExtras(extras).build())!=JobScheduler.RESULT_SUCCESS) {
            finishManual(context,id)
            return
        }
        val app=context.applicationContext
        main.postDelayed({
            if(manualRequests.remove(id,now)) draw(app,id,kind)
        },45_000)
    }

    fun finishManual(context:Context,id:Int) {
        manualRequests.remove(id)
        kind(context,id)?.let { draw(context,id,it) }
    }

    private fun scheduleExpiry(context:Context) {
        val now=System.currentTimeMillis()
        val departure=ids(context,MacroWidgetKind.TRAINS).asSequence().flatMap {
            card(context,it,MacroWidgetKind.TRAINS)?.rows.orEmpty().asSequence()
        }.map { it.departure }.filter { it>now }.minOrNull()
        val scheduler=context.getSystemService(JobScheduler::class.java)
        if(departure==null) scheduler.cancel(EXPIRY)
        else scheduler.schedule(job(context,EXPIRY).setMinimumLatency(departure-now).build())
    }

    private fun scheduleArtwork(context:Context) {
        val scheduler=context.getSystemService(JobScheduler::class.java)
        val now=System.currentTimeMillis()
        val next=ids(context,MacroWidgetKind.WEATHER).asSequence().filter {
            options(context,it).artwork==WidgetArtwork.WEATHER
        }.mapNotNull { card(context,it,MacroWidgetKind.WEATHER)?.nextArtworkAt?.takeIf { at -> at>0 } }.minOrNull()
        if(next==null) scheduler.cancel(ARTWORK)
        else scheduler.schedule(job(context,ARTWORK).setMinimumLatency((next-now).coerceAtLeast(60_000L)).build())
    }

    suspend fun perform(app:SubmarineApp,params:JobParameters) {
        val repo=app.repository
        val manual=params.extras.getBoolean("manual")
        if(withTimeoutOrNull(if(manual) 20_000L else 5_000L) { repo.ready.first { it } }!=true) return
        val chosen=params.extras.getInt("widget")
        val now=System.currentTimeMillis()
        val requests=all(app).filter { (kind,id) ->
            if(!available(app,kind)) { draw(app,id,kind); false }
            else if(params.jobId==EXPIRY) kind==MacroWidgetKind.TRAINS
            else if(params.jobId==ARTWORK) kind==MacroWidgetKind.WEATHER &&
                options(app,id).artwork==WidgetArtwork.WEATHER &&
                (card(app,id,kind)?.nextArtworkAt ?: Long.MAX_VALUE)<=now
            else if(params.jobId!=PERIODIC) id==chosen
            else options(app,id).minutes.let { it>0 && now-prefs(app).getLong("checked-$id",0)>=it*60_000L-1_000 }
        }
        val fetched=mutableMapOf<Pair<String,Boolean>,MacroWidgetCard>()
        for((kind,id) in requests) {
            val options=options(app,id)
            val profile=repo.identity.id
            val state=repo.state.value
            val signature=macroWidgetIdentity(app,kind,profile,state,options)
            val network=params.jobId!=EXPIRY && params.jobId!=ARTWORK && (manual || params.jobId==PERIODIC || options.minutes!=0)
            val animate=manual && network
            val finishAfter=SystemClock.elapsedRealtime()+500
            if(animate) draw(app,id,kind,refreshing=true)
            try {
                val value=fetched[signature to network] ?: (when(kind) {
                    MacroWidgetKind.TRAINS -> trainWidgetCard(app,state,profile,network,manual,options)
                    MacroWidgetKind.WEATHER -> weatherWidgetCard(app,profile,options,network,manual)
                }).also { fetched[signature to network]=it }
                if(id in ids(app,kind) && available(app,kind) &&
                    signature==macroWidgetIdentity(app,kind,repo.identity.id,repo.state.value,options(app,id))) {
                    prefs(app).edit().putString("key-$id",signature).putString("card-$id",Json.encodeToString(MacroWidgetCard.serializer(),value)).apply {
                        if(network) putLong("checked-$id",System.currentTimeMillis())
                    }.apply()
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) {
                val old=card(app,id,kind) ?: MacroWidgetCard("Данные недоступны",emptyList(),0)
                prefs(app).edit().putString("key-$id",signature).putString("card-$id",Json.encodeToString(MacroWidgetCard.serializer(),old.copy(failed=true)))
                    .putLong("checked-$id",System.currentTimeMillis()).apply()
            } finally {
                try {
                    if(animate) delay((finishAfter-SystemClock.elapsedRealtime()).coerceAtLeast(0))
                } finally { draw(app,id,kind) }
            }
        }
        scheduleExpiry(app)
        scheduleArtwork(app)
    }

    private fun card(context:Context,id:Int,kind:MacroWidgetKind):MacroWidgetCard? {
        val app=context.applicationContext as SubmarineApp
        val repo=app.repository
        if(!available(app,kind)) return null
        val prefs=prefs(context)
        if(prefs.getString("key-$id",null)!=macroWidgetIdentity(context,kind,repo.identity.id,repo.state.value,options(context,id))) return null
        return prefs.getString("card-$id",null)?.let { runCatching { Json.decodeFromString<MacroWidgetCard>(it) }.getOrNull() }
    }

    private fun lightTheme(context:Context,options:MacroWidgetOptions)=when(options.theme) {
            MacroWidgetTheme.LIGHT -> true
            MacroWidgetTheme.DARK -> false
            MacroWidgetTheme.SYSTEM -> context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK!=Configuration.UI_MODE_NIGHT_YES
        }

    private fun visibleRows(kind:MacroWidgetKind,options:MacroWidgetOptions,data:MacroWidgetCard?):List<MacroWidgetRow> {
        val now=System.currentTimeMillis()
        val limit=when {
            kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.DAYS -> 7
            kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.HOURS -> 24
            kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.NOW -> 8
            else -> options.rowCount.coerceIn(1,if(kind==MacroWidgetKind.TRAINS) 3 else 4)
        }
        return data?.rows.orEmpty().filter { it.departure==0L || it.departure>=now }.take(limit)
    }

    private fun rowPadding(context:Context,id:Int,kind:MacroWidgetKind,options:MacroWidgetOptions,count:Int):Int {
        if(kind!=MacroWidgetKind.WEATHER || count==0) return 0
        val configuration=context.resources.configuration
        val heightOption=if(configuration.orientation==Configuration.ORIENTATION_LANDSCAPE)
            AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT
        val height=manager(context).getAppWidgetOptions(id).getInt(heightOption,160)
        val scale=configuration.fontScale.coerceAtLeast(1f)
        val status=if(options.buttonsAtBottom) 34f else 14f*scale
        val chrome=42+(17+options.textSize.extraSp)*scale+status
        val row=maxOf(24f,(22+options.textSize.extraSp)*scale)
        val heroExtra=if(options.weatherMode in listOf(WeatherWidgetMode.NOW,WeatherWidgetMode.TODAY)) 22f*scale else 0f
        val extra=((height-chrome-row*count-heroExtra)/(2*count)).coerceIn(0f,9f)
        return (extra*context.resources.displayMetrics.density).toInt()
    }

    private fun rowView(context:Context,options:MacroWidgetOptions,kind:MacroWidgetKind,row:MacroWidgetRow,index:Int,pad:Int,
        compactFact:Boolean=false):RemoteViews {
        fun emphasizeTemperature(text:String,temperature:String?):CharSequence {
            val start=temperature?.let { text.indexOf(it) } ?: -1
            if(start<0 || temperature.isNullOrEmpty()) return text
            return SpannableString(text).apply {
                val end=start+temperature.length
                setSpan(RelativeSizeSpan(1.36f),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(android.graphics.Typeface.BOLD),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val light=lightTheme(context,options)
        val ink=if(light) 0xff102931.toInt() else 0xfff0f8fc.toInt()
        val accent=if(light) options.accent.light else options.accent.dark
        val extra=options.textSize.extraSp
        val summary=kind==MacroWidgetKind.WEATHER && index==0 && row.leftTemperature!=null &&
            options.weatherMode in listOf(WeatherWidgetMode.NOW,WeatherWidgetMode.TODAY)
        if(summary) return RemoteViews(context.packageName,R.layout.macro_widget_weather_summary).apply {
            setTextViewText(R.id.macro_widget_item_left,row.left)
            setTextViewText(R.id.macro_widget_item_right,row.right)
            setTextColor(R.id.macro_widget_item_left,accent)
            setTextColor(R.id.macro_widget_item_right,ink)
            setTextViewTextSize(R.id.macro_widget_item_left,TypedValue.COMPLEX_UNIT_SP,(21+extra).toFloat())
            setTextViewTextSize(R.id.macro_widget_item_right,TypedValue.COMPLEX_UNIT_SP,(12+extra).toFloat())
            setTextViewText(R.id.macro_widget_item_detail,row.detail.orEmpty())
            setTextColor(R.id.macro_widget_item_detail,ink)
            setTextViewTextSize(R.id.macro_widget_item_detail,TypedValue.COMPLEX_UNIT_SP,(11+extra).toFloat())
            setViewVisibility(R.id.macro_widget_item_detail,if(row.detail.isNullOrBlank()) View.GONE else View.VISIBLE)
            val icon=row.leftWeather ?: row.rightWeather
            setViewVisibility(R.id.macro_widget_weather_left,if(icon!=null) View.VISIBLE else View.GONE)
            if(icon!=null) {
                setImageViewIcon(R.id.macro_widget_weather_left,android.graphics.drawable.Icon.createWithResource(context,icon.drawable)
                    .setTint(if(light) icon.lightTint else icon.darkTint))
                setContentDescription(R.id.macro_widget_weather_left,icon.description)
            }
        }
        if(kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.NOW && row.leftWeather==null && row.rightWeather==null) {
            return RemoteViews(context.packageName,if(compactFact) R.layout.macro_widget_weather_fact_compact else R.layout.macro_widget_weather_fact).apply {
                setInt(R.id.macro_widget_item,"setBackgroundResource",tileBackground(light))
                setTextViewText(R.id.macro_widget_item_left,if(row.left=="Вероятность осадков") "Осадки" else row.left)
                setContentDescription(R.id.macro_widget_item,"${row.left}: ${row.right}")
                setTextViewText(R.id.macro_widget_item_right,row.right)
                setTextColor(R.id.macro_widget_item_left,if(light) 0xff28545d.toInt() else 0xffb7d4da.toInt())
                setTextColor(R.id.macro_widget_item_right,ink)
                setViewVisibility(R.id.macro_widget_item_right,if(row.right.isBlank()) View.GONE else View.VISIBLE)
            }
        }
        return RemoteViews(context.packageName,R.layout.macro_widget_item).apply {
            fun weatherIcon(view:Int,icon:WidgetWeatherIcon?) {
                setViewVisibility(view,when {
                    icon!=null -> View.VISIBLE
                    else -> View.GONE
                })
                if(icon!=null) {
                    setImageViewIcon(view,android.graphics.drawable.Icon.createWithResource(context,icon.drawable)
                        .setTint(if(light) icon.lightTint else icon.darkTint))
                    setContentDescription(view,icon.description)
                }
            }
            weatherIcon(R.id.macro_widget_weather_left,row.leftWeather)
            weatherIcon(R.id.macro_widget_weather_right,row.rightWeather)
            val density=context.resources.displayMetrics.density
            setViewPadding(R.id.macro_widget_item,0,pad,(5*density).toInt(),pad)
            setTextViewTextSize(R.id.macro_widget_item_left,TypedValue.COMPLEX_UNIT_SP,(13+extra).toFloat())
            setTextViewTextSize(R.id.macro_widget_item_right,TypedValue.COMPLEX_UNIT_SP,(12+extra).toFloat())
            setTextViewText(R.id.macro_widget_item_left,emphasizeTemperature(row.left,row.leftTemperature))
            setTextViewText(R.id.macro_widget_item_right,emphasizeTemperature(row.right,row.rightTemperature))
            setTextColor(R.id.macro_widget_item_left,if(index==0) accent else ink)
            setTextColor(R.id.macro_widget_item_right,ink)
            setTextViewText(R.id.macro_widget_item_detail,row.detail.orEmpty())
            setTextColor(R.id.macro_widget_item_detail,ink)
            setViewVisibility(R.id.macro_widget_item_detail,if(row.detail.isNullOrBlank()) View.GONE else View.VISIBLE)
        }
    }

    private fun tileBackground(light:Boolean)=if(light) R.drawable.widget_forecast_tile_light else R.drawable.widget_forecast_tile_dark

    private fun weekView(context:Context,options:MacroWidgetOptions,row:MacroWidgetRow,index:Int,height:Int):RemoteViews {
        val light=lightTheme(context,options)
        val ink=if(light) 0xff102931.toInt() else 0xfff0f8fc.toInt()
        val secondary=if(light) 0xff28545d.toInt() else 0xffb7d4da.toInt()
        val accent=if(light) options.accent.light else options.accent.dark
        val range=row.rightTemperature ?: row.right
        return RemoteViews(context.packageName,R.layout.macro_widget_weather_day).apply {
            setInt(R.id.macro_widget_item,"setBackgroundResource",tileBackground(light))
            setTextViewText(R.id.macro_widget_item_left,row.left)
            setTextViewText(R.id.macro_widget_week_date,row.detail.orEmpty())
            setViewVisibility(R.id.macro_widget_week_date,if(height>=150 && !row.detail.isNullOrBlank()) View.VISIBLE else View.GONE)
            setTextViewText(R.id.macro_widget_item_right,range.substringBefore(" / "))
            setTextViewText(R.id.macro_widget_week_low,range.substringAfter(" / ","—"))
            setTextColor(R.id.macro_widget_item_left,if(index==0) accent else ink)
            setTextColor(R.id.macro_widget_week_date,secondary)
            setTextColor(R.id.macro_widget_item_right,ink)
            setTextColor(R.id.macro_widget_week_low,secondary)
            val icon=row.rightWeather
            setViewVisibility(R.id.macro_widget_weather_right,if(height<135) View.GONE else if(icon==null) View.INVISIBLE else View.VISIBLE)
            if(icon!=null) {
                setImageViewIcon(R.id.macro_widget_weather_right,android.graphics.drawable.Icon.createWithResource(context,icon.drawable)
                    .setTint(if(light) icon.lightTint else icon.darkTint))
                setContentDescription(R.id.macro_widget_weather_right,icon.description)
            }
        }
    }

    private fun hourView(context:Context,options:MacroWidgetOptions,row:MacroWidgetRow,index:Int):RemoteViews {
        val light=lightTheme(context,options)
        val ink=if(light) 0xff102931.toInt() else 0xfff0f8fc.toInt()
        val secondary=if(light) 0xff28545d.toInt() else 0xffb7d4da.toInt()
        val accent=if(light) options.accent.light else options.accent.dark
        val temperature=(row.rightTemperature ?: row.right.substringBefore(" · ")).removeSuffix("C").removeSuffix("F")
        val chance=row.right.substringAfter(" · ","").removePrefix("Осадки ")
        val extra=options.textSize.extraSp
        return RemoteViews(context.packageName,R.layout.macro_widget_hour).apply {
            setInt(R.id.macro_widget_hour,"setBackgroundResource",tileBackground(light))
            setTextViewText(R.id.macro_widget_hour_time,row.left)
            setTextViewText(R.id.macro_widget_hour_temperature,temperature)
            setTextColor(R.id.macro_widget_hour_time,if(index==0) accent else secondary)
            setTextColor(R.id.macro_widget_hour_temperature,ink)
            setTextViewTextSize(R.id.macro_widget_hour_time,TypedValue.COMPLEX_UNIT_SP,(11+extra/2).toFloat())
            setTextViewTextSize(R.id.macro_widget_hour_temperature,TypedValue.COMPLEX_UNIT_SP,(16+extra).toFloat())
            val icon=row.rightWeather
            setViewVisibility(R.id.macro_widget_hour_icon,if(icon!=null) View.VISIBLE else View.GONE)
            if(icon!=null) {
                setImageViewIcon(R.id.macro_widget_hour_icon,android.graphics.drawable.Icon.createWithResource(context,icon.drawable)
                    .setTint(if(light) icon.lightTint else icon.darkTint))
                setContentDescription(R.id.macro_widget_hour_icon,icon.description)
            }
            setTextColor(R.id.macro_widget_hour_precipitation,secondary)
            setTextViewText(R.id.macro_widget_hour_precipitation,chance)
            setViewVisibility(R.id.macro_widget_hour_precipitation,
                if(options.precipitation && chance.isNotBlank()) View.VISIBLE else View.GONE)
        }
    }

    private fun compactNow(kind:MacroWidgetKind,options:MacroWidgetOptions,rows:List<MacroWidgetRow>,height:Int)=
        kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.NOW &&
            rows.firstOrNull()?.leftTemperature!=null && height<215

    internal fun forecastRows(context:Context,cells:List<RemoteViews>,columns:Int,
        emptyLayout:Int=R.layout.macro_widget_forecast_empty):List<RemoteViews> =
        cells.chunked(columns).map { chunk ->
            RemoteViews(context.packageName,R.layout.macro_widget_forecast_row).apply {
                removeAllViews(R.id.macro_widget_item)
                chunk.forEach { addView(R.id.macro_widget_item,it) }
                repeat(columns-chunk.size) { addView(R.id.macro_widget_item,RemoteViews(context.packageName,emptyLayout)) }
            }
        }

    private fun widgetRows(context:Context,id:Int,kind:MacroWidgetKind,options:MacroWidgetOptions,
        rows:List<MacroWidgetRow>,width:Int,height:Int,preview:Boolean):List<RemoteViews> {
        val scale=context.resources.configuration.fontScale.coerceAtLeast(1f)
        if(kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.HOURS) {
            val columns=((width-19)/((48+options.textSize.extraSp*2)*scale)).toInt().coerceIn(1,options.rowCount.coerceIn(3,6))
            return forecastRows(context,rows.mapIndexed { index,row -> hourView(context,options,row,index) },columns)
        }
        if(kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.DAYS) return emptyList()
        val now=kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.NOW
        if(now && (rows.firstOrNull()?.leftTemperature!=null || rows.all { it.leftWeather==null && it.rightWeather==null })) {
            val compact=compactNow(kind,options,rows,height)
            val columns=if(width>=200*scale) 3 else 2
            val hasSummary=rows.firstOrNull()?.leftTemperature!=null
            val compactFact=width<250*scale || height<125
            val facts=forecastRows(context,(if(hasSummary) rows.drop(1) else rows).map { rowView(context,options,kind,it,1,0,compactFact) },columns,
                if(compactFact) R.layout.macro_widget_forecast_empty else R.layout.macro_widget_forecast_empty_fact)
            return if(compact || !hasSummary) facts else listOf(rowView(context,options,kind,rows.first(),0,0))+facts
        }
        val pad=if(preview || now) 0 else rowPadding(context,id,kind,options,rows.size)
        return rows.mapIndexed { index,row -> rowView(context,options,kind,row,index,pad) }
    }

    fun legacyRows(context:Context,id:Int):List<RemoteViews> {
        val kind=kind(context,id) ?: return emptyList()
        val options=options(context,id)
        val rows=visibleRows(kind,options,card(context,id,kind))
        val landscape=context.resources.configuration.orientation==Configuration.ORIENTATION_LANDSCAPE
        val dimensions=manager(context).getAppWidgetOptions(id)
        val width=dimensions.getInt(if(landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,220)
        val height=dimensions.getInt(if(landscape) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,166)
        return widgetRows(context,id,kind,options,rows,width,height,false).map { view ->
            view.apply { setOnClickFillInIntent(R.id.macro_widget_item,Intent()) }
        }
    }

    fun draw(context:Context,id:Int,kind:MacroWidgetKind,refreshing:Boolean=false) {
        if(id !in ids(context,kind)) return
        val manager=manager(context)
        manager.updateAppWidget(id,views(context,id,kind,options(context,id),refreshing || manualRequests.containsKey(id)))
        if(Build.VERSION.SDK_INT<31) manager.notifyAppWidgetViewDataChanged(id,R.id.macro_widget_list)
    }

    fun views(context:Context,id:Int,kind:MacroWidgetKind,options:MacroWidgetOptions,refreshing:Boolean=false,
        preview:MacroWidgetCard?=null):RemoteViews {
        val app=context.applicationContext as SubmarineApp
        val enabled=preview!=null || available(app,kind)
        val data=preview ?: card(context,id,kind)
        val light=lightTheme(context,options)
        val ink=if(light) 0xff102931.toInt() else 0xfff0f8fc.toInt()
        val secondary=if(light) 0xff28545d.toInt() else 0xffb7d4da.toInt()
        val accent=if(light) options.accent.light else options.accent.dark
        val views=RemoteViews(context.packageName,R.layout.macro_widget)
        val configuration=context.resources.configuration
        val landscape=configuration.orientation==Configuration.ORIENTATION_LANDSCAPE
        val dimensions=manager(context).getAppWidgetOptions(id)
        val width=if(preview!=null) configuration.screenWidthDp-56 else dimensions.getInt(
            if(landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,220)
        val height=if(preview!=null) macroWidgetPreviewHeight(kind,options)-16 else dimensions.getInt(
            if(landscape) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,166)
        views.setImageViewBitmap(R.id.widget_back,WidgetGlass.background(light,options.glass,
            if(options.glass) options.transparency else 0,options.softness,
            cardSize=SizeF(width.coerceAtLeast(1).toFloat(),height.coerceAtLeast(1).toFloat()),
            context=context,artwork=widgetArtworkResource(options.artwork,data?.weather,data?.dayPart ?: WeatherDayPart.DAY),
            accent=accent))
        val weather=data?.weather
        val animate=kind==MacroWidgetKind.WEATHER && options.liveWeather && WidgetGlass.hasWeatherEffect(weather) &&
            (options.artwork!=WidgetArtwork.NONE || weather!=WidgetWeatherIcon.SUN && weather!=WidgetWeatherIcon.MOON)
        views.removeAllViews(R.id.widget_weather_effect)
        if(animate && weather!=null) {
            val metrics=context.resources.displayMetrics
            val budget=(metrics.widthPixels.toLong()*metrics.heightPixels*6L-1_200_000L).coerceIn(350_000L,4_000_000L)
            val pixels=budget.toDouble()/(WidgetGlass.WEATHER_FRAME_COUNT*4)
            val aspect=maxOf(width,height).toDouble()/minOf(width,height).coerceAtLeast(1)
            val frameSide=kotlin.math.sqrt(pixels*aspect).toInt().coerceIn(48,144)
            repeat(WidgetGlass.WEATHER_FRAME_COUNT) { index ->
                val frame=RemoteViews(context.packageName,R.layout.widget_weather_effect_frame)
                frame.setImageViewBitmap(R.id.widget_weather_effect_frame,WidgetGlass.weatherEffect(weather,index,width,height,light,frameSide,data?.dayPart ?: WeatherDayPart.DAY))
                views.addView(R.id.widget_weather_effect,frame)
            }
        }
        views.setViewVisibility(R.id.widget_weather_effect,if(animate) View.VISIBLE else View.GONE)
        val rows=visibleRows(kind,options,data)
        val compact=compactNow(kind,options,rows,height)
        val shortHourly=kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.HOURS && height<155
        val place=if(!enabled) "Включите макрос в Submarine" else data?.place ?: "Готово к обновлению"
        views.setTextViewText(R.id.macro_widget_title,if(compact) "${rows.first().leftTemperature} · $place" else if(shortHourly) place else kind.title)
        views.setTextViewText(R.id.macro_widget_place,if(compact) rows.first().right else place)
        views.setViewVisibility(R.id.macro_widget_place,if(shortHourly || compact && height<120) View.GONE else View.VISIBLE)
        views.setTextColor(R.id.macro_widget_title,ink)
        views.setTextColor(R.id.macro_widget_place,secondary)
        val extra=options.textSize.extraSp
        views.setTextViewTextSize(R.id.macro_widget_title,TypedValue.COMPLEX_UNIT_SP,(14+extra).toFloat())
        views.setTextViewTextSize(R.id.macro_widget_place,TypedValue.COMPLEX_UNIT_SP,(12+extra).toFloat())
        views.setTextViewTextSize(R.id.macro_widget_status,TypedValue.COMPLEX_UNIT_SP,(10+extra).toFloat())
        val weekly=kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.DAYS
        val content=widgetRows(context,id,kind,options,rows,width,height,preview!=null)
        val showList=!weekly && preview==null && content.isNotEmpty()
        views.setViewVisibility(R.id.macro_widget_list,if(showList) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.macro_widget_preview_rows,if(!weekly && preview!=null && content.isNotEmpty()) View.VISIBLE else View.GONE)
        views.removeAllViews(R.id.macro_widget_preview_rows)
        views.removeAllViews(R.id.macro_widget_week_days)
        views.setViewVisibility(R.id.macro_widget_week_days,if(weekly && rows.isNotEmpty()) View.VISIBLE else View.GONE)
        if(weekly) {
            rows.forEachIndexed { index,row -> views.addView(R.id.macro_widget_week_days,weekView(context,options,row,index,height)) }
        } else if(preview!=null) {
            content.forEach { row -> views.addView(R.id.macro_widget_preview_rows,row) }
        } else if(Build.VERSION.SDK_INT>=31) {
            val items=RemoteViews.RemoteCollectionItems.Builder().setViewTypeCount(if(kind==MacroWidgetKind.WEATHER) 3 else 1)
            content.forEachIndexed { index,row ->
                items.addItem(index.toLong(),row.apply { setOnClickFillInIntent(R.id.macro_widget_item,Intent()) })
            }
            views.setRemoteAdapter(R.id.macro_widget_list,items.build())
        } else {
            val adapter=Intent(context,MacroWidgetRowsService::class.java)
                .setData(android.net.Uri.parse("submarine://widget-rows/$id"))
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id)
            views.setRemoteAdapter(R.id.macro_widget_list,adapter)
        }
        val time=data?.updated?.takeIf { it>0 }?.let {
            val updated=Date(it)
            val clock=android.text.format.DateFormat.getTimeFormat(context).format(updated)
            val calendar=java.util.Calendar.getInstance()
            val today=calendar.get(java.util.Calendar.YEAR) to calendar.get(java.util.Calendar.DAY_OF_YEAR)
            calendar.time=updated
            if(today==(calendar.get(java.util.Calendar.YEAR) to calendar.get(java.util.Calendar.DAY_OF_YEAR))) clock
            else "${android.text.format.DateFormat.getDateFormat(context).format(updated)} $clock"
        }
        val status=when {
            refreshing -> time?.let { "Обновляем… · было $it" } ?: "Обновляем…"
            !enabled -> "Настройки макроса"
            data?.failed==true && time!=null -> "Сохранено в $time"
            data?.failed==true -> "Нет связи"
            time!=null && rows.isEmpty() && kind==MacroWidgetKind.TRAINS -> "Рейсов пока нет · $time"
            time!=null -> if(data?.fromDisk==true) "Резерв Диска · $time" else "Обновлено · $time"
            else -> "Нажмите «Обновить»"
        }
        views.setTextViewText(R.id.macro_widget_status,status)
        views.setViewVisibility(R.id.macro_widget_status,if((compact || shortHourly) && height<145 && !refreshing && data?.failed!=true && !options.buttonsAtBottom) View.GONE else View.VISIBLE)
        views.setTextColor(R.id.macro_widget_status,secondary)
        val actions=RemoteViews(context.packageName,R.layout.macro_widget_actions)
        actions.setImageViewIcon(R.id.widget_refresh,android.graphics.drawable.Icon.createWithResource(context,R.drawable.widget_refresh_icon).setTint(accent))
        actions.setImageViewIcon(R.id.widget_settings,android.graphics.drawable.Icon.createWithResource(context,R.drawable.widget_settings_icon).setTint(secondary))
        val controls=if(options.glassButtons) R.drawable.widget_glass_control else R.drawable.widget_controls_bg
        actions.setImageViewResource(R.id.macro_widget_refresh_background,controls)
        actions.setImageViewResource(R.id.macro_widget_settings_background,controls)
        actions.setViewVisibility(R.id.macro_widget_refresh_control,if(enabled) View.VISIBLE else View.GONE)
        actions.setViewVisibility(R.id.widget_refresh,if(refreshing) View.INVISIBLE else View.VISIBLE)
        actions.setViewVisibility(R.id.macro_widget_refreshing,if(refreshing && enabled) View.VISIBLE else View.GONE)
        actions.setViewVisibility(R.id.macro_widget_settings_control,if(options.showSettings) View.VISIBLE else View.GONE)
        val actionHost=if(options.buttonsAtBottom) R.id.macro_widget_actions_bottom else R.id.macro_widget_actions_top
        for(host in intArrayOf(R.id.macro_widget_actions_top,R.id.macro_widget_actions_bottom)) {
            views.removeAllViews(host)
            views.setViewVisibility(host,if(host==actionHost && (enabled || options.showSettings)) View.VISIBLE else View.GONE)
        }
        if(preview==null) {
            val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val refresh=Intent(REFRESH).setComponent(component(context,kind)).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id)
            val settings=Intent(context,MacroWidgetSettings::class.java).setAction("app.submarine.widget.SETTINGS")
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id)
            val refreshAction=PendingIntent.getBroadcast(context,id,refresh,flags)
            actions.setOnClickPendingIntent(R.id.macro_widget_refresh_control,refreshAction)
            actions.setOnClickPendingIntent(R.id.widget_refresh,refreshAction)
            actions.setOnClickPendingIntent(R.id.widget_settings,PendingIntent.getActivity(context,id,settings,flags))
            val open=Intent(context,if(enabled) MacroWidgetLaunch::class.java else MacroWidgetSettings::class.java)
                .setAction("app.submarine.widget.OPEN")
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id)
            if(enabled) open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(EXTRA_MACRO_WIDGET_OPEN,kind.name)
            views.setOnClickPendingIntent(R.id.widget_root,PendingIntent.getActivity(context,id,open,flags))
            views.setPendingIntentTemplate(R.id.macro_widget_list,PendingIntent.getActivity(context,id,
                Intent(open).setClass(context,if(enabled) MacroWidgetLaunch::class.java else MacroWidgetSettings::class.java)
                    .setAction("app.submarine.widget.OPEN_ROW"),PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        views.addView(actionHost,actions)
        return views
    }

}

class MacroWidgetRowsService:RemoteViewsService() {
    override fun onGetViewFactory(intent:Intent):RemoteViewsFactory {
        val id=intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,AppWidgetManager.INVALID_APPWIDGET_ID)
        return object:RemoteViewsFactory {
            private var rows:List<RemoteViews> = emptyList()
            override fun onCreate()=Unit
            override fun onDataSetChanged() { rows=MacroWidgetState.legacyRows(applicationContext,id) }
            override fun onDestroy() { rows=emptyList() }
            override fun getCount()=rows.size
            override fun getViewAt(position:Int)=rows.getOrNull(position)
            override fun getLoadingView():RemoteViews?=null
            override fun getViewTypeCount()=3
            override fun getItemId(position:Int)=position.toLong()
            override fun hasStableIds()=false
        }
    }
}

abstract class MacroHomeWidget:AppWidgetProvider() {
    internal abstract val kind:MacroWidgetKind
    override fun onUpdate(context:Context,manager:AppWidgetManager,ids:IntArray) {
        ids.forEach { MacroWidgetState.draw(context,it,kind); MacroWidgetState.refresh(context,it,manual=false) }
        MacroWidgetState.schedule(context)
    }
    override fun onReceive(context:Context,intent:Intent) {
        if(intent.action==REFRESH) {
            val id=intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,-1)
            if(id in MacroWidgetState.ids(context,kind)) MacroWidgetState.refresh(context,id,manual=true)
        } else super.onReceive(context,intent)
    }
    override fun onDeleted(context:Context,ids:IntArray)=MacroWidgetState.deleted(context,ids)
    override fun onDisabled(context:Context)=MacroWidgetState.schedule(context)
    override fun onAppWidgetOptionsChanged(context:Context,manager:AppWidgetManager,id:Int,options:Bundle) {
        MacroWidgetState.draw(context,id,kind)
    }
}
class TrainDeparturesWidget:MacroHomeWidget() { internal override val kind get()=MacroWidgetKind.TRAINS }
class WeatherHomeWidget:MacroHomeWidget() { internal override val kind get()=MacroWidgetKind.WEATHER }

class MacroWidgetJob:JobService() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val jobs=mutableMapOf<Int,Job>()
    private val lock=Mutex()

    override fun onStartJob(params:JobParameters):Boolean {
        val task=scope.launch(start=CoroutineStart.LAZY) {
            try { lock.withLock { MacroWidgetState.perform(application as SubmarineApp,params) } }
            finally {
                if(currentCoroutineContext().isActive) {
                    if(params.extras.getBoolean("manual")) MacroWidgetState.finishManual(this@MacroWidgetJob,params.extras.getInt("widget"))
                    jobs.remove(params.jobId)
                    jobFinished(params,false)
                }
            }
        }
        jobs.put(params.jobId,task)?.cancel()
        task.start()
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean {
        jobs.remove(params.jobId)?.cancel()
        if(params.extras.getBoolean("manual")) MacroWidgetState.finishManual(this,params.extras.getInt("widget"))
        return false
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

package app.submarine.widget

import android.app.PendingIntent
import android.app.job.*
import android.appwidget.*
import android.content.*
import android.graphics.*
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import app.submarine.ui.drawDetailedSubmarine
import app.submarine.MainActivity
import app.submarine.R
import app.submarine.net.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object WidgetState {
    const val PERIODIC=71621
    const val MANUAL=71622
    fun prefs(c:Context)=c.getSharedPreferences("connection-widget",Context.MODE_PRIVATE)
    fun ids(c:Context)=AppWidgetManager.getInstance(c).getAppWidgetIds(ComponentName(c,ConnectionWidget::class.java))
    fun schedule(c:Context) {
        val scheduler=c.getSystemService(JobScheduler::class.java)
        val minutes=prefs(c).getInt("minutes",60)
        if(minutes==0 || ids(c).isEmpty()) scheduler.cancel(PERIODIC)
        else if(scheduler.getPendingJob(PERIODIC)?.intervalMillis!=minutes*60000L)
            scheduler.schedule(JobInfo.Builder(PERIODIC,ComponentName(c,ConnectionWidgetJob::class.java))
                .setPeriodic(minutes*60000L).setPersisted(true).build())
    }
    fun refresh(c:Context, userRequested:Boolean=true) {
        if(ids(c).isNotEmpty()) c.getSystemService(JobScheduler::class.java).schedule(
            JobInfo.Builder(MANUAL,ComponentName(c,ConnectionWidgetJob::class.java)).setExtras(android.os.PersistableBundle().apply { putBoolean("userRequested",userRequested) })
                .setOverrideDeadline(0).build())
    }
    fun access(c:Context)=ServiceAccess.valueOf(prefs(c).getString("access","CHECKING")!!)
    fun depth(access:ServiceAccess)=when(access) {
        ServiceAccess.GOOGLE -> 0
        ServiceAccess.CHECKING -> 4
        ServiceAccess.DISK_ONLY -> 17
        ServiceAccess.UNREACHABLE -> 17
    }
    fun layout(c:Context,id:Int)=prefs(c).getInt("layout-$id",if(prefs(c).getBoolean("button",true)) 0 else 1)
    private var kelp:Pair<androidx.compose.ui.graphics.ImageBitmap,androidx.compose.ui.graphics.ImageBitmap>?=null
    private fun boat(c:Context,depth:Int,light:Float,phase:Float,color:Int,rounded:Boolean):Bitmap {
        val image=Bitmap.createBitmap(128,128,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(image)
        val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        val scene=Bitmap.createBitmap(128,128,Bitmap.Config.ARGB_8888)
        CanvasDrawScope().draw(Density(1f),LayoutDirection.Ltr,androidx.compose.ui.graphics.Canvas(scene.asImageBitmap()),Size(128f,128f)) {
            val dive=(depth/17f).coerceIn(0f,1f)
            val layers=kelp ?: (BitmapFactory.decodeResource(c.resources,R.drawable.submarine_kelp_far).asImageBitmap() to
                    BitmapFactory.decodeResource(c.resources,R.drawable.submarine_kelp_near).asImageBitmap()).also { kelp=it }
            drawDetailedSubmarine(phase,dive,light,layers.first,layers.second,rounded=rounded)
        }
        paint.shader=BitmapShader(scene,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP)
        canvas.drawCircle(64f,64f,62f,paint)
        paint.shader=null
        paint.color=0xff142630.toInt(); canvas.drawCircle(106f,106f,16f,paint)
        paint.color=color; canvas.drawCircle(106f,106f,12f,paint)
        return image
    }
    fun draw(c:Context,access:ServiceAccess=access(c),level:Int=depth(access),light:Float=if(access==ServiceAccess.DISK_ONLY) 1f else 0f, refreshing:Boolean=false) {
        val manager=AppWidgetManager.getInstance(c)
        val p=prefs(c)
        for(id in ids(c)) {
            val views=layoutViews(c,id,layout(c,id),p.getBoolean("rounded-$id",true),p.getInt("motion",1),
                access,level,light,refreshing=refreshing)
            manager.updateAppWidget(id,views)
        }
    }

    fun layoutViews(c:Context,id:Int,style:Int,rounded:Boolean,motionMode:Int,access:ServiceAccess,
                    level:Int=depth(access),light:Float=if(access==ServiceAccess.DISK_ONLY) 1f else 0f,
                    lightCard:Boolean=prefs(c).getBoolean("lightCard-$id",false),refreshing:Boolean=false,
                    glass:Boolean=prefs(c).getBoolean("glass-$id",true),
                    transparency:Int=prefs(c).getInt("transparency-$id",prefs(c).getInt("transparency",10)),
                    previewWidth:Int?=null):RemoteViews {
        val p=prefs(c)
        val (label,color)=when(if(refreshing) ServiceAccess.CHECKING else access) {
            ServiceAccess.GOOGLE -> c.getString(R.string.widget_internet) to 0xff56c98b.toInt()
            ServiceAccess.DISK_ONLY -> c.getString(R.string.widget_disk_only) to 0xffffb347.toInt()
            ServiceAccess.UNREACHABLE -> c.getString(R.string.widget_no_access) to 0xffef6b73.toInt()
            ServiceAccess.CHECKING -> c.getString(R.string.widget_checking) to 0xffa4b1b8.toInt()
        }
        val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val refresh=PendingIntent.getBroadcast(c,2,Intent(c,ConnectionWidget::class.java).setAction("submarine.widget.REFRESH"),flags)
        val time=p.getLong("checked",0)
        val loop=motionMode==2 && !refreshing
        val circle=style==3
        val views=RemoteViews(c.packageName,if(circle) R.layout.widget_circle else R.layout.connection_widget)
        val settings=PendingIntent.getActivity(c,id,Intent(c,WidgetSettings::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id).putExtra(EXTRA_WIDGET_ONLY,true),flags)
        val launch=PendingIntent.getActivity(c,0,Intent(c,MainActivity::class.java),flags)
        val tap=p.getString("tap-$id",null)
        val action=when(tap) { "refresh" -> refresh; "settings" -> settings; "open" -> launch; else -> null }
        if(!circle) {
            val size=AppWidgetManager.getInstance(c).getAppWidgetOptions(id)
            val landscape=c.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
            val width=previewWidth ?: size.getInt(if(landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH
                else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,220)
            val height=if(previewWidth!=null) 74 else size.getInt(if(landscape) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT
                else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,60).coerceAtLeast(1)
            val aspect=width.toFloat()/height.coerceAtMost(60)
            val inset=((height-60).coerceAtLeast(0)*c.resources.displayMetrics.density/2).toInt()
            views.setViewPadding(R.id.network_widget_shell,0,inset,0,inset)
            views.setImageViewBitmap(R.id.widget_back,WidgetGlass.background(lightCard,glass,transparency,65,aspect.coerceIn(.5f,12f)))
            val iconTint=if(lightCard) 0xff126470.toInt() else 0xffb6e9e0.toInt()
            fun icon(view:Int,drawable:Int)=views.setImageViewIcon(view,android.graphics.drawable.Icon.createWithResource(c,drawable).setTint(iconTint))
            icon(R.id.widget_refresh,R.drawable.widget_refresh_icon)
            icon(R.id.widget_refresh_large,R.drawable.widget_refresh_icon)
            icon(R.id.widget_settings,R.drawable.widget_settings_icon)
            views.setTextColor(R.id.network_label,Color.parseColor(if(lightCard) "#102930" else "#FFFFFF"))
            views.setTextColor(R.id.network_time,Color.parseColor(if(lightCard) "#365660" else "#B9C9CF"))
            views.setTextViewText(R.id.network_label,label)
            views.setTextViewText(R.id.network_time,if(time==0L) "Submarine" else c.getString(R.string.widget_checked_at,android.text.format.DateFormat.getTimeFormat(c).format(java.util.Date(time))))
            views.setOnClickPendingIntent(R.id.widget_root,action ?: launch)
            views.setViewVisibility(R.id.widget_controls,if(style==0) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.widget_refresh_large,if(style==2) View.VISIBLE else View.GONE)
            views.setOnClickPendingIntent(R.id.widget_refresh,refresh)
            views.setOnClickPendingIntent(R.id.widget_refresh_large,refresh)
            views.setOnClickPendingIntent(R.id.widget_settings,settings)
        }
        val hint=when(tap) { "refresh" -> c.getString(R.string.widget_refresh_status); "open" -> c.getString(R.string.widget_launch); else -> c.getString(R.string.widget_open_settings) }
        views.setViewVisibility(R.id.widget_refreshing,if(refreshing) View.VISIBLE else View.GONE)
        views.setContentDescription(R.id.widget_scene,"$label. $hint")
        views.setOnClickPendingIntent(R.id.widget_scene,action ?: settings)
        views.removeAllViews(R.id.motion_host)
        views.setViewVisibility(R.id.boat,if(loop) View.GONE else View.VISIBLE)
        if(loop) {
            val motion=RemoteViews(c.packageName,R.layout.widget_motion)
            repeat(8) { i ->
                val frame=RemoteViews(c.packageName,R.layout.widget_frame)
                frame.setImageViewBitmap(R.id.frame_image,boat(c,level,light,i/8f,color,rounded))
                motion.addView(R.id.waves,frame)
            }
            views.addView(R.id.motion_host,motion)
        } else views.setImageViewBitmap(R.id.boat,boat(c,level,light,0f,color,rounded))
        return views

    }
}

class ConnectionWidget:AppWidgetProvider() {
    override fun onUpdate(c:Context,manager:AppWidgetManager,ids:IntArray) {
        WidgetState.draw(c); WidgetState.schedule(c); WidgetState.refresh(c,userRequested=false)
    }
    override fun onReceive(c:Context,intent:Intent) {
        if(intent.action=="submarine.widget.REFRESH") WidgetState.refresh(c) else super.onReceive(c,intent)
    }
    override fun onDeleted(c:Context,ids:IntArray) {
        val editor=WidgetState.prefs(c).edit()
        ids.forEach { id -> instanceSettings.forEach { editor.remove("$it-$id") } }; editor.apply()
    }
    override fun onRestored(c:Context,oldWidgetIds:IntArray,newWidgetIds:IntArray) {
        val prefs=WidgetState.prefs(c)
        val original=prefs.all
        val editor=prefs.edit()
        val pairs=oldWidgetIds.zip(newWidgetIds)
        pairs.filter { it.first!=it.second }.forEach { (old,_) ->
            instanceSettings.forEach { editor.remove("$it-$old") }
        }
        for((old,new) in pairs) {
            for(setting in instanceSettings) {
                val destination="$setting-$new"
                when(val saved=original["$setting-$old"]) {
                    is Int -> editor.putInt(destination,saved)
                    is String -> editor.putString(destination,saved)
                    is Boolean -> editor.putBoolean(destination,saved)
                    else -> editor.remove(destination)
                }
            }
        }
        editor.apply()
    }
    override fun onAppWidgetOptionsChanged(c:Context,manager:AppWidgetManager,id:Int,options:android.os.Bundle) {
        WidgetState.draw(c)
    }
    override fun onDisabled(c:Context) {
        val scheduler=c.getSystemService(JobScheduler::class.java)
        scheduler.cancel(WidgetState.PERIODIC); scheduler.cancel(WidgetState.MANUAL)
    }
    private companion object {
        val instanceSettings=listOf("layout","rounded","tap","lightCard","transparency","glass")
    }
}

class ConnectionWidgetJob:JobService() {
    private val lock=Mutex()
    private val jobs=mutableMapOf<Int,Job>()
    override fun onStartJob(params:JobParameters):Boolean {
        if(WidgetState.ids(this).isEmpty()) return false
        jobs[params.jobId]=CoroutineScope(Dispatchers.Main).launch {
            try {
                lock.withLock {
                    val p=WidgetState.prefs(this@ConnectionWidgetJob)
                    val manual=params.extras.getBoolean("userRequested")
                    if(!manual && System.currentTimeMillis()-p.getLong("checked",0) in 0..3000) return@withLock
                    val old=WidgetState.access(this@ConnectionWidgetJob)
                    val next=if(manual) {
                        WidgetState.draw(this@ConnectionWidgetJob,old,refreshing=true)
                        val earliestFinish=android.os.SystemClock.elapsedRealtime()+450
                        try {
                            ServiceReachability(this@ConnectionWidgetJob).checkOnce().also {
                                delay((earliestFinish-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
                            }
                        } finally {
                            if(!isActive) WidgetState.draw(this@ConnectionWidgetJob)
                        }
                    } else ServiceReachability(this@ConnectionWidgetJob).checkOnce()
                    ensureActive()
                    p.edit().putString("access",next.name).putLong("checked",System.currentTimeMillis()).apply()
                    if(old!=next && p.getInt("motion",1)==1) {
                        val from=WidgetState.depth(old); val to=WidgetState.depth(next)
                        val oldLight=if(old==ServiceAccess.DISK_ONLY) 1f else 0f
                        val newLight=if(next==ServiceAccess.DISK_ONLY) 1f else 0f
                        for(step in 0 until 8) {
                            val t=step/8f
                            WidgetState.draw(this@ConnectionWidgetJob,next,from+(to-from)*step/8,oldLight+(newLight-oldLight)*t)
                            delay(140)
                        }
                    }
                    WidgetState.draw(this@ConnectionWidgetJob,next)
                }
                jobFinished(params,false)
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { android.util.Log.w("ConnectionWidget","Check failed",e); WidgetState.draw(this@ConnectionWidgetJob); jobFinished(params,false) }
            finally { if(jobs[params.jobId]===coroutineContext[Job]) jobs.remove(params.jobId) }
        }
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean { jobs.remove(params.jobId)?.cancel(); return false }
}

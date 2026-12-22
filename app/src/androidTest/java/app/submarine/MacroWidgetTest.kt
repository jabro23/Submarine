package app.submarine

import androidx.core.content.res.use

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.accessibilityservice.AccessibilityService
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.submarine.widget.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MacroWidgetTest {
    @Test fun refreshButtonStartsAndFinishesWithHomeInForeground() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext.applicationContext as SubmarineApp
        val repo=app.repository
        runBlocking { withTimeout(10_000) { repo.ready.first { it } } }
        val old=repo.state.value
        val weatherPrefs=app.getSharedPreferences("weather-macro",0)
        val profile=repo.identity.id
        val oldCity=weatherPrefs.getString(profile,null)
        val host=AppWidgetHost(app,71637)
        val manager=AppWidgetManager.getInstance(app)
        val snapshots=app.getSharedPreferences("macro-widgets",0)
        ins.uiAutomation.adoptShellPermissionIdentity("android.permission.BIND_APPWIDGET")
        try {
            runBlocking {
                repo.enableWeatherMacro(true)
                repo.updateTrainMacro(old.trainMacro.copy(enabled=true,from=null,to=null))
            }
            weatherPrefs.edit().remove(profile).commit()
            ins.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            for(kind in MacroWidgetKind.entries) {
                val id=host.allocateAppWidgetId()
                assertTrue(manager.bindAppWidgetIdIfAllowed(id,MacroWidgetState.component(app,kind)))
                val provider=manager.getAppWidgetInfo(id)
                val requestedAt=System.currentTimeMillis()
                ins.runOnMainSync {
                    MacroWidgetState.save(app,id,MacroWidgetOptions(minutes=0))
                    MacroWidgetState.draw(app,id,kind)
                    val view=host.createView(app,id,provider)
                    assertTrue(view.findViewById<View>(R.id.widget_refresh).performClick())
                }
                var sawAnimation=false
                val deadline=android.os.SystemClock.elapsedRealtime()+12_000
                var done=false
                while(!done && android.os.SystemClock.elapsedRealtime()<deadline) {
                    ins.runOnMainSync {
                        val view=host.createView(app,id,provider)
                        val spinning=view.findViewById<View>(R.id.macro_widget_refreshing).visibility==View.VISIBLE
                        sawAnimation=sawAnimation || spinning
                        done=sawAnimation && !spinning && snapshots.getLong("checked-$id",0)>=requestedAt
                    }
                    if(!done) Thread.sleep(50)
                }
                assertTrue("No refresh animation for $kind",sawAnimation)
                assertTrue("No completed manual refresh for $kind",done)
                run {
                    fun awaitWidgetWindow(visible:Boolean):Boolean {
                        val until=android.os.SystemClock.elapsedRealtime()+5_000
                        while(android.os.SystemClock.elapsedRealtime()<until) {
                            var matches=false
                            ins.runOnMainSync {
                                val launch=ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                                    .filterIsInstance<MacroWidgetLaunch>().singleOrNull()
                                matches=if(visible) launch?.isTaskRoot==true &&
                                    launch.obtainStyledAttributes(intArrayOf(android.R.attr.windowDisablePreview)).use { it.getBoolean(0,false) }
                                else launch==null
                            }
                            if(matches) return true
                            Thread.sleep(50)
                        }
                        return false
                    }
                    ins.runOnMainSync {
                        val view=host.createView(app,id,provider)
                        assertTrue(view.findViewById<View>(R.id.widget_root).performClick())
                    }
                    assertTrue("Widget did not open a separate task with the launch preview disabled for $kind",awaitWidgetWindow(true))
                    ins.waitForIdleSync()
                    assertTrue(ins.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                    assertTrue("Back did not close the widget task",awaitWidgetWindow(false))
                }
                host.deleteAppWidgetId(id)
            }
        } finally {
            host.deleteHost()
            weatherPrefs.edit().putString(profile,oldCity).commit()
            runBlocking {
                repo.enableWeatherMacro(old.weatherMacroEnabled)
                repo.updateTrainMacro(old.trainMacro)
            }
            ins.uiAutomation.dropShellPermissionIdentity()
        }
    }

    @Test fun rendersArtworkAndOptionalWeatherEffectsWithoutChangingOtherWidgetOptions() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        ins.runOnMainSync {
            val options=MacroWidgetOptions(artwork=WidgetArtwork.WEATHER,liveWeather=true,accent=WidgetAccent.VIOLET,rowCount=8)
            val sample=MacroWidgetCard("Воронеж",listOf(MacroWidgetRow("0°C","Снег",rightWeather=WidgetWeatherIcon.SNOW)),0,
                weather=WidgetWeatherIcon.SNOW)
            val view=MacroWidgetState.views(context,android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID,
                MacroWidgetKind.WEATHER,options,preview=sample).apply(context,FrameLayout(context))
            assertEquals(View.VISIBLE,view.findViewById<View>(R.id.widget_weather_effect).visibility)
            val animation=view.findViewById<android.widget.ViewFlipper>(R.id.widget_weather_effect)
            assertEquals(WidgetGlass.WEATHER_FRAME_COUNT,animation.childCount)
            assertNotNull(animation.getChildAt(0).findViewById<ImageView>(R.id.widget_weather_effect_frame).drawable)
            assertNull(animation.inAnimation)
            assertNull(animation.outAnimation)
            assertTrue(WidgetGlass.hasWeatherEffect(WidgetWeatherIcon.SUN))
            assertNotEquals(widgetArtworkResource(WidgetArtwork.WEATHER,WidgetWeatherIcon.SUN),
                widgetArtworkResource(WidgetArtwork.WEATHER,WidgetWeatherIcon.CLOUD))
            assertNotEquals(widgetArtworkResource(WidgetArtwork.WEATHER,WidgetWeatherIcon.PARTLY),
                widgetArtworkResource(WidgetArtwork.WEATHER,WidgetWeatherIcon.CLOUD))
            val artworkIds=WeatherDayPart.entries.flatMap { phase -> listOf(WidgetWeatherIcon.SUN,WidgetWeatherIcon.PARTLY,
                WidgetWeatherIcon.CLOUD,WidgetWeatherIcon.RAIN,WidgetWeatherIcon.SNOW,WidgetWeatherIcon.FOG,
                WidgetWeatherIcon.STORM).map { widgetArtworkResource(WidgetArtwork.WEATHER,it,phase) } }
            assertEquals(28,artworkIds.distinct().size)
            for(weather in listOf(WidgetWeatherIcon.SNOW,WidgetWeatherIcon.RAIN,WidgetWeatherIcon.FOG,WidgetWeatherIcon.SUN)) {
                val first=WidgetGlass.weatherEffect(weather,0,220,166,false)
                val next=WidgetGlass.weatherEffect(weather,1,220,166,false)
                assertFalse("Weather motion must actually change: $weather",first.sameAs(next))
                assertTrue("Loop must close: $weather",first.sameAs(WidgetGlass.weatherEffect(weather,WidgetGlass.WEATHER_FRAME_COUNT,220,166,false)))
            }
            val rain=WidgetGlass.weatherEffect(WidgetWeatherIcon.RAIN,0,260,166,false)
            val storm=WidgetGlass.weatherEffect(WidgetWeatherIcon.STORM,0,260,166,false)
            fun coverage(bitmap:android.graphics.Bitmap):Int {
                val pixels=IntArray(bitmap.width*bitmap.height)
                bitmap.getPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
                return pixels.count { android.graphics.Color.alpha(it)>20 }
            }
            assertTrue("Storm should have denser rain than normal rain",coverage(storm)>coverage(rain))
            val staticView=MacroWidgetState.views(context,android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID,
                MacroWidgetKind.WEATHER,options.copy(liveWeather=false),preview=sample).apply(context,FrameLayout(context))
            assertEquals(View.GONE,staticView.findViewById<View>(R.id.widget_weather_effect).visibility)
            val route=app.submarine.core.TrainMacroOptions(from=app.submarine.core.TrainStation("s1","Лиски"),
                to=app.submarine.core.TrainStation("s2","Воронеж"))
            val a=MacroWidgetOptions(train=route)
            val b=a.copy(train=route.copy(from=route.to,to=route.from))
            val state=app.submarine.core.VaultState()
            assertNotEquals(macroWidgetIdentity(context,MacroWidgetKind.TRAINS,"profile",state,a),
                macroWidgetIdentity(context,MacroWidgetKind.TRAINS,"profile",state,b))
        }
    }

    @Test fun weatherDayPartFollowsLocalSunriseAndSunset() {
        val today=java.time.LocalDate.of(2026,12,22)
        val hours=(0..23).map { hour -> app.submarine.net.WeatherHour(today.atTime(hour,0),0.0,71,23,hour in 8..16) }
        assertEquals(WeatherDayPart.NIGHT,weatherDayPart(today.atTime(3,0),hours))
        assertEquals(WeatherDayPart.DAWN,weatherDayPart(today.atTime(8,30),hours))
        assertEquals(WeatherDayPart.DAY,weatherDayPart(today.atTime(12,0),hours))
        assertEquals(WeatherDayPart.DUSK,weatherDayPart(today.atTime(17,0),hours))
        assertEquals(WeatherDayPart.NIGHT,weatherDayPart(today.atTime(20,0),hours))
    }

    @Test fun weatherAnimationAdvancesInAttachedRemoteViews() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val options=MacroWidgetOptions(artwork=WidgetArtwork.WEATHER,liveWeather=true,weatherMode=WeatherWidgetMode.TODAY)
        val sample=MacroWidgetCard("Воронеж",listOf(weatherWidgetSummaryRow("1° / 0°C",WidgetWeatherIcon.SNOW,23,1.2)),0,
            weather=WidgetWeatherIcon.SNOW,dayPart=WeatherDayPart.NIGHT)
        val views=MacroWidgetState.views(context,AppWidgetManager.INVALID_APPWIDGET_ID,MacroWidgetKind.WEATHER,options,preview=sample)
        val parcel=android.os.Parcel.obtain()
        val restored=try {
            views.writeToParcel(parcel,0)
            parcel.setDataPosition(0)
            android.widget.RemoteViews.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
        androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var flipper:android.widget.ViewFlipper
            lateinit var host:android.widget.LinearLayout
            lateinit var snow:View
            scenario.onActivity { activity ->
                host=android.widget.LinearLayout(activity).apply {
                    orientation=android.widget.LinearLayout.VERTICAL
                    gravity=android.view.Gravity.CENTER
                    setBackgroundColor(0xff172832.toInt())
                }
                activity.setContentView(host)
                val density=activity.resources.displayMetrics.density
                fun params()=android.widget.LinearLayout.LayoutParams((292*density).toInt(),(166*density).toInt()).apply {
                    bottomMargin=(18*density).toInt()
                }
                snow=restored.apply(activity,host)
                host.addView(snow,params())
                flipper=snow.findViewById(R.id.widget_weather_effect)
                val hours=(0..3).map { hour -> MacroWidgetRow("${12+hour}:00","+${3+hour}°C · Осадки ${hour*5}%",
                    rightTemperature="+${3+hour}°C",rightWeather=if(hour<2) WidgetWeatherIcon.SUN else WidgetWeatherIcon.PARTLY) }
                val hourly=MacroWidgetState.views(activity,AppWidgetManager.INVALID_APPWIDGET_ID,MacroWidgetKind.WEATHER,
                    options.copy(weatherMode=WeatherWidgetMode.HOURS,rowCount=4,liveWeather=false),
                    preview=MacroWidgetCard("Воронеж · °C",hours,0,weather=WidgetWeatherIcon.SUN,dayPart=WeatherDayPart.DAY))
                host.addView(hourly.apply(activity,host),params())
                val today=java.time.LocalDate.now()
                val codes=listOf(0,2,3,61,71,45,95)
                val week=weatherWidgetWeek(codes.mapIndexed { index,code ->
                    app.submarine.net.WeatherDay(today.plusDays(index.toLong()),4.0+index,-2.0+index,code,null,null)
                },today) { value -> "${value?.toInt()}°" }
                val weekly=MacroWidgetState.views(activity,AppWidgetManager.INVALID_APPWIDGET_ID,MacroWidgetKind.WEATHER,
                    options.copy(weatherMode=WeatherWidgetMode.DAYS,liveWeather=false),
                    preview=MacroWidgetCard("Воронеж · °C",week,0,weather=WidgetWeatherIcon.PARTLY,dayPart=WeatherDayPart.DAY))
                host.addView(weekly.apply(activity,host),params())
                assertEquals(WidgetGlass.WEATHER_FRAME_COUNT,flipper.childCount)
            }
            ins.waitForIdleSync()
            var first=0
            scenario.onActivity { first=flipper.displayedChild }
            Thread.sleep(700)
            scenario.onActivity {
                assertTrue(flipper.isFlipping)
                assertNotEquals("The frame sequence must actually advance on screen",first,flipper.displayedChild)
                val image=android.graphics.Bitmap.createBitmap(host.width,host.height,android.graphics.Bitmap.Config.ARGB_8888)
                host.draw(android.graphics.Canvas(image))
                java.io.File(context.cacheDir,"weather-widget-preview.png").outputStream().use {
                    image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
                }
                image.recycle()
                flipper.stopFlipping()
            }
            // Render the actual RemoteViews frames for visual inspection of the loop.
            val frames=java.io.File(context.cacheDir,"weather-widget-frames").apply { mkdirs() }
            repeat(WidgetGlass.WEATHER_FRAME_COUNT) { index ->
                lateinit var frame:android.graphics.Bitmap
                scenario.onActivity {
                    flipper.displayedChild=index
                    val width=snow.width
                    val height=snow.height
                    snow.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
                    snow.layout(snow.left,snow.top,snow.left+width,snow.top+height)
                    val current=flipper.getChildAt(index) as ImageView
                    assertNotNull(current.drawable)
                    assertTrue(current.width>0 && current.height>0)
                    val scale=320f/snow.width
                    frame=android.graphics.Bitmap.createBitmap(320,(snow.height*scale).toInt().coerceAtLeast(1),android.graphics.Bitmap.Config.ARGB_8888)
                    android.graphics.Canvas(frame).apply { scale(scale,scale); snow.draw(this) }
                }
                java.io.File(frames,"%02d.png".format(index)).outputStream().use {
                    frame.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
                }
                frame.recycle()
            }
        }
    }

    @Test fun todayWeatherPreviewPlacesConditionUnderTemperatureBesideIcon() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        ins.runOnMainSync {
            val options=MacroWidgetOptions(weatherMode=WeatherWidgetMode.TODAY)
            val row=weatherWidgetSummaryRow("1° / 0°C",WidgetWeatherIcon.SNOW,23,1.2)
            val sample=MacroWidgetCard("Город",listOf(row),0,weather=WidgetWeatherIcon.SNOW)
            val view=MacroWidgetState.views(context,AppWidgetManager.INVALID_APPWIDGET_ID,MacroWidgetKind.WEATHER,
                options,preview=sample).apply(context,FrameLayout(context))
            val density=context.resources.displayMetrics.density
            val width=(270*density).toInt()
            val height=(166*density).toInt()
            view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
            view.layout(0,0,width,height)
            val summary=view.findViewById<android.widget.LinearLayout>(R.id.macro_widget_preview_rows).getChildAt(0)
            val icon=summary.findViewById<ImageView>(R.id.macro_widget_weather_left)
            val temp=summary.findViewById<TextView>(R.id.macro_widget_item_left)
            val condition=summary.findViewById<TextView>(R.id.macro_widget_item_right)
            assertEquals("1° / 0°C",temp.text.toString())
            assertEquals("Осадки 23% (снег)",condition.text.toString())
            assertEquals(View.VISIBLE,icon.visibility)
            assertTrue(condition.top>=temp.bottom)
            assertEquals(temp.left,condition.left)
            val detail=summary.findViewById<TextView>(R.id.macro_widget_item_detail)
            assertEquals(temp.left,detail.left)
            assertTrue(detail.text.endsWith("мм"))
            assertTrue(detail.top>=condition.bottom)
        }
    }

    @Test fun hourlyWeatherUsesAHorizontalRowWithTemperatureUnderTheTime() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        ins.runOnMainSync {
            val rows=(0..3).map { hour -> MacroWidgetRow("${10+hour}:00","+3°C · Осадки 20%",
                rightTemperature="+3°C",rightWeather=WidgetWeatherIcon.PARTLY) }
            val view=MacroWidgetState.views(context,AppWidgetManager.INVALID_APPWIDGET_ID,MacroWidgetKind.WEATHER,
                MacroWidgetOptions(weatherMode=WeatherWidgetMode.HOURS,rowCount=4),
                preview=MacroWidgetCard("Город · °C",rows,0)).apply(context,FrameLayout(context))
            val density=context.resources.displayMetrics.density
            val width=(270*density).toInt()
            val height=(166*density).toInt()
            view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
            view.layout(0,0,width,height)
            val hours=view.findViewById<android.widget.LinearLayout>(R.id.macro_widget_hours)
            assertEquals(View.VISIBLE,hours.visibility)
            assertEquals(android.widget.LinearLayout.HORIZONTAL,hours.orientation)
            assertTrue(hours.childCount>=2)
            assertEquals(View.GONE,view.findViewById<View>(R.id.macro_widget_list).visibility)
            for(index in 0 until hours.childCount) {
                val cell=hours.getChildAt(index)
                val time=cell.findViewById<TextView>(R.id.macro_widget_hour_time)
                val temp=cell.findViewById<TextView>(R.id.macro_widget_hour_temperature)
                assertEquals("${10+index}:00",time.text.toString())
                assertEquals("+3°",temp.text.toString())
                assertTrue(temp.top>=time.bottom)
                assertTrue(cell.width>0)
                if(index>0) assertTrue(cell.left>=hours.getChildAt(index-1).right)
            }
        }
    }

    @Test fun rendersBothWidgetsWithIndependentThemesAndHidesDepartedTrains() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val manager=AppWidgetManager.getInstance(context)
        val host=AppWidgetHost(context,71636)
        ins.uiAutomation.adoptShellPermissionIdentity("android.permission.BIND_APPWIDGET")
        try {
            for(kind in MacroWidgetKind.entries) {
                val id=host.allocateAppWidgetId()
                assertTrue(manager.bindAppWidgetIdIfAllowed(id,MacroWidgetState.component(context,kind)))
                assertEquals(kind,MacroWidgetState.kind(context,id))
                val now=System.currentTimeMillis()
                val rows=if(kind==MacroWidgetKind.TRAINS) listOf(MacroWidgetRow("Прошла","1",now-10_000),
                    MacroWidgetRow("10:24","2",now+600_000)) else listOf(MacroWidgetRow("+3°C","Ясно",leftWeather=WidgetWeatherIcon.MOON))
                val sample=MacroWidgetCard("Проверка",rows,now)
                ins.runOnMainSync {
                    fun render(theme:MacroWidgetTheme)=MacroWidgetState.views(context,id,kind,MacroWidgetOptions(theme=theme),preview=sample)
                        .apply(context,FrameLayout(context))
                    val dark=render(MacroWidgetTheme.DARK)
                    val light=render(MacroWidgetTheme.LIGHT)
                    fun row(view:View,index:Int)=view.findViewById<android.widget.LinearLayout>(R.id.macro_widget_preview_rows)
                        .getChildAt(index).findViewById<TextView>(R.id.macro_widget_item_left)
                    val refresh=light.findViewById<View>(R.id.macro_widget_refresh_control)
                    val header=refresh.parent as android.view.ViewGroup
                    assertEquals(header.childCount-1,header.indexOfChild(refresh))
                    assertTrue(light.findViewById<View>(R.id.macro_widget_list).isVerticalFadingEdgeEnabled)
                    assertEquals(kind.title,dark.findViewById<TextView>(R.id.macro_widget_title).text.toString())
                    assertNotEquals(dark.findViewById<TextView>(R.id.macro_widget_title).currentTextColor,
                        light.findViewById<TextView>(R.id.macro_widget_title).currentTextColor)
                    assertNotNull(light.findViewById<ImageView>(R.id.widget_back).drawable)
                    assertEquals(View.VISIBLE,light.findViewById<View>(R.id.widget_refresh).visibility)
                    assertEquals(if(kind==MacroWidgetKind.TRAINS) "10:24" else "+3°C",
                        row(light,0).text.toString())
                    val slim=MacroWidgetState.views(context,id,kind,
                        MacroWidgetOptions(showSettings=false,glassButtons=false,textSize=MacroWidgetTextSize.COMPACT,buttonsAtBottom=true),
                        refreshing=true,preview=sample).apply(context,FrameLayout(context))
                    assertEquals(View.GONE,slim.findViewById<View>(R.id.macro_widget_settings_control).visibility)
                    assertEquals(View.VISIBLE,slim.findViewById<View>(R.id.macro_widget_actions_bottom).visibility)
                    assertEquals(View.GONE,slim.findViewById<View>(R.id.macro_widget_actions_top).visibility)
                    assertEquals(View.VISIBLE,slim.findViewById<View>(R.id.macro_widget_refreshing).visibility)
                    assertEquals(View.INVISIBLE,slim.findViewById<View>(R.id.widget_refresh).visibility)
                    assertTrue(slim.findViewById<TextView>(R.id.macro_widget_status).text.contains("Обновляем"))
                    assertTrue(row(light,0).textSize>row(slim,0).textSize)
                    assertTrue(light.findViewById<TextView>(R.id.macro_widget_status).text.contains(
                        android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(now))))
                    if(kind==MacroWidgetKind.WEATHER) {
                        assertEquals(WidgetWeatherIcon.SUN,widgetWeatherIcon(0,true))
                        assertEquals(WidgetWeatherIcon.MOON,widgetWeatherIcon(0,false))
                        val icon=light.findViewById<ImageView>(R.id.macro_widget_weather_left)
                        assertEquals(View.VISIBLE,icon.visibility)
                        assertNotNull(icon.drawable)
                        val iconSize=(24*context.resources.displayMetrics.density+0.5f).toInt()
                        assertEquals(iconSize,icon.layoutParams.width)
                        assertEquals(iconSize,icon.layoutParams.height)
                        val today=java.time.LocalDate.now()
                        val days=(-1L..8L).map { app.submarine.net.WeatherDay(today.plusDays(it),it.toDouble(),0.0,0,null,null) }
                        val week=weatherWidgetWeek(days,today) { "${it?.toInt()}°" }
                        assertEquals((0..6).map { "$it° / 0°" },week.map { it.rightTemperature })
                        val view=MacroWidgetState.views(context,id,kind,MacroWidgetOptions(weatherMode=WeatherWidgetMode.DAYS),
                            preview=sample.copy(rows=week)).apply(context,FrameLayout(context))
                        val weekRows=view.findViewById<android.widget.LinearLayout>(R.id.macro_widget_preview_rows)
                        val dayCells=(0 until weekRows.childCount).flatMap { index ->
                            val row=weekRows.getChildAt(index)
                            val left=row.findViewById<android.widget.FrameLayout>(R.id.macro_widget_week_left)
                            val right=row.findViewById<android.widget.FrameLayout>(R.id.macro_widget_week_right)
                            if(left==null) listOf(row) else listOfNotNull(left.getChildAt(0),right?.getChildAt(0))
                        }
                        assertEquals(7,dayCells.size)
                        val availableWidth=context.resources.configuration.screenWidthDp-56
                        val scale=context.resources.configuration.fontScale.coerceAtLeast(1f)
                        if(availableWidth-19>=220*scale) assertEquals(4,weekRows.childCount)
                        week.forEachIndexed { index, day ->
                            val dayRow=dayCells[index]
                            assertEquals(day.left,dayRow.findViewById<TextView>(R.id.macro_widget_item_left).text.toString())
                            val temperature=dayRow.findViewById<TextView>(R.id.macro_widget_item_right).text as Spanned
                            assertEquals(day.right,temperature.toString())
                            assertEquals(1,temperature.getSpans(0,temperature.length,RelativeSizeSpan::class.java).size)
                            val dayIcon=dayRow.findViewById<ImageView>(R.id.macro_widget_weather_right)
                            assertEquals(View.VISIBLE,dayIcon.visibility)
                            assertEquals((18*context.resources.displayMetrics.density+0.5f).toInt(),dayIcon.layoutParams.width)
                        }
                    }
                }
                host.deleteAppWidgetId(id)
            }
        } finally {
            host.deleteHost()
            ins.uiAutomation.dropShellPermissionIdentity()
        }
    }
}

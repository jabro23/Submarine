package app.submarine

import androidx.core.content.res.use

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.accessibilityservice.AccessibilityService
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

    @Test fun weatherBackgroundSurvivesLauncherUpdates() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        ins.runOnMainSync {
            val sample=MacroWidgetCard("Воронеж",listOf(MacroWidgetRow("0°C","Снег",
                rightWeather=WidgetWeatherIcon.SNOW)),0,weather=WidgetWeatherIcon.SNOW)
            fun transfer(options:MacroWidgetOptions):android.widget.RemoteViews {
                val views=MacroWidgetState.views(context,AppWidgetManager.INVALID_APPWIDGET_ID,
                    MacroWidgetKind.WEATHER,options,preview=sample)
                val parcel=android.os.Parcel.obtain()
                try {
                    views.writeToParcel(parcel,0)
                    parcel.setDataPosition(0)
                    return android.widget.RemoteViews.CREATOR.createFromParcel(parcel)
                } finally { parcel.recycle() }
            }
            fun background(view:View):android.graphics.Bitmap {
                val image=view.findViewById<ImageView>(R.id.widget_back)
                assertEquals(View.VISIBLE,image.visibility)
                return (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap
            }
            val parent=FrameLayout(context)
            val options=MacroWidgetOptions(artwork=WidgetArtwork.WEATHER)
            val view=transfer(options).apply(context,parent)
            for(artwork in WidgetArtwork.entries) {
                val plain=options.copy(artwork=artwork)
                val expected=background(transfer(plain).apply(context,parent))
                assertTrue(android.graphics.Color.alpha(expected.getPixel(expected.width/2,expected.height/2))>0)
                repeat(2) {
                    transfer(plain.copy(liveWeather=true)).reapply(context,view)
                    assertTrue("Background changed for $artwork",expected.sameAs(background(view)))
                }
                transfer(plain).reapply(context,view)
                assertTrue(expected.sameAs(background(view)))
            }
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
            val rows=(0..23).map { hour -> MacroWidgetRow("%02d:00".format((10+hour)%24),"+3°C · Осадки 20%",
                rightTemperature="+3°C",rightWeather=WidgetWeatherIcon.PARTLY) }
            val view=MacroWidgetState.views(context,AppWidgetManager.INVALID_APPWIDGET_ID,MacroWidgetKind.WEATHER,
                MacroWidgetOptions(weatherMode=WeatherWidgetMode.HOURS,rowCount=4),
                preview=MacroWidgetCard("Город · °C",rows,0)).apply(context,FrameLayout(context))
            val scroll=checkNotNull(wrapMacroWidgetPreviewRows(view))
            val density=context.resources.displayMetrics.density
            val width=(270*density).toInt()
            val height=(166*density).toInt()
            view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
            view.layout(0,0,width,height)
            val hours=view.findViewById<android.widget.LinearLayout>(R.id.macro_widget_preview_rows)
            assertEquals(View.VISIBLE,hours.visibility)
            assertEquals(android.widget.LinearLayout.VERTICAL,hours.orientation)
            assertTrue(hours.childCount>1)
            assertTrue(view.findViewById<View>(R.id.macro_widget_list).isVerticalFadingEdgeEnabled)
            val cells=(0 until hours.childCount).flatMap { row ->
                val line=hours.getChildAt(row) as android.widget.LinearLayout
                assertEquals(android.widget.LinearLayout.HORIZONTAL,line.orientation)
                (0 until line.childCount).map(line::getChildAt).filter { it.findViewById<View>(R.id.macro_widget_hour_time)!=null }
            }
            assertEquals(24,cells.size)
            cells.forEachIndexed { index,cell ->
                val time=cell.findViewById<TextView>(R.id.macro_widget_hour_time)
                val temp=cell.findViewById<TextView>(R.id.macro_widget_hour_temperature)
                val chance=cell.findViewById<TextView>(R.id.macro_widget_hour_precipitation)
                assertEquals(rows[index].left,time.text.toString())
                assertEquals("+3°",temp.text.toString())
                assertTrue(temp.top>=time.bottom)
                assertTrue(cell.width>0)
                assertTrue(chance.bottom<=cell.height)
            }
            assertTrue("First complete row must fit in the standard widget",hours.getChildAt(0).bottom<=scroll.height)
            assertTrue(scroll.canScrollVertically(1))
            scroll.scrollTo(0,hours.height)
            assertTrue(scroll.canScrollVertically(-1))
            assertFalse(scroll.canScrollVertically(1))
        }
    }

    @Test fun refreshingForecastRowsDoesNotDuplicateCellsInTheLauncher() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        ins.runOnMainSync {
            fun cells(count:Int)=List(count) { index ->
                android.widget.RemoteViews(context.packageName,R.layout.macro_widget_weather_fact).apply {
                    setTextViewText(R.id.macro_widget_item_left,"Показатель $index")
                    setTextViewText(R.id.macro_widget_item_right,"$index")
                }
            }
            val row=MacroWidgetState.forecastRows(context,cells(3),3).single()
            val view=row.apply(context,FrameLayout(context)) as android.widget.LinearLayout
            assertEquals(3,view.childCount)
            repeat(3) { row.reapply(context,view); assertEquals(3,view.childCount) }
            val updated=MacroWidgetState.forecastRows(context,cells(1),3).single()
            updated.reapply(context,view)
            assertEquals(3,view.childCount)
            assertEquals(1,(0 until view.childCount).count { view.getChildAt(it).findViewById<View>(R.id.macro_widget_item_right)!=null })
        }
    }

    @Test fun currentWeatherGroupsLabelsWithValuesAndExportsPreview() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        ins.runOnMainSync {
            val now=listOf(weatherWidgetSummaryRow("−2°C",WidgetWeatherIcon.SNOW),
                MacroWidgetRow("Ощущается","−6°C"),MacroWidgetRow("Ветер","12 км/ч"),MacroWidgetRow("Влажность","83%"),
                MacroWidgetRow("Мин. / макс.","−5° / +1°"),MacroWidgetRow("Осадки за день","1,2 мм"),MacroWidgetRow("Вероятность осадков","64%"))
            val hours=(0..23).map { hour -> MacroWidgetRow("%02d:00".format((12+hour)%24),"+3°C · Осадки 20%",
                rightTemperature="+3°C",rightWeather=WidgetWeatherIcon.PARTLY) }
            val date=java.time.LocalDate.now()
            val days=weatherWidgetWeek(listOf(0,2,3,61,71,45,95).mapIndexed { index,code ->
                app.submarine.net.WeatherDay(date.plusDays(index.toLong()),4.0+index,-2.0+index,code,null,null)
            },date) { "${it?.toInt()}°" }
            val options=MacroWidgetOptions(theme=MacroWidgetTheme.DARK,artwork=WidgetArtwork.WEATHER,rowCount=5,
                humidity=true,dayRange=true,rainAmount=true)
            val host=android.widget.LinearLayout(context).apply { orientation=android.widget.LinearLayout.VERTICAL; setBackgroundColor(0xff172832.toInt()) }
            val density=context.resources.displayMetrics.density
            val width=(292*density).toInt()
            fun add(mode:WeatherWidgetMode,rows:List<MacroWidgetRow>,height:Int):View {
                val data=MacroWidgetCard(if(mode==WeatherWidgetMode.DAYS) "Воронеж · −2°C" else "Воронеж",rows,0,weather=WidgetWeatherIcon.PARTLY)
                val view=MacroWidgetState.views(context,AppWidgetManager.INVALID_APPWIDGET_ID,MacroWidgetKind.WEATHER,
                    options.copy(weatherMode=mode),preview=data).apply(context,host)
                wrapMacroWidgetPreviewRows(view)
                host.addView(view,android.widget.LinearLayout.LayoutParams(width,(height*density).toInt()).apply { bottomMargin=(8*density).toInt() })
                return view
            }
            val current=add(WeatherWidgetMode.NOW,now,280)
            val defaultRows=listOf(now[0],now[1],now[2],now[6])
            val compact=MacroWidgetState.views(context,AppWidgetManager.INVALID_APPWIDGET_ID,MacroWidgetKind.WEATHER,
                options.copy(weatherMode=WeatherWidgetMode.NOW,humidity=false,dayRange=false,rainAmount=false),
                preview=MacroWidgetCard("Воронеж",defaultRows,0,weather=WidgetWeatherIcon.PARTLY)).apply(context,host)
            val compactScroll=checkNotNull(wrapMacroWidgetPreviewRows(compact))
            host.addView(compact,android.widget.LinearLayout.LayoutParams(width,(166*density).toInt()).apply { bottomMargin=(8*density).toInt() })
            add(WeatherWidgetMode.HOURS,hours,166)
            add(WeatherWidgetMode.DAYS,days,210)
            host.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            host.layout(0,0,width,host.measuredHeight)
            val compactTitle=compact.findViewById<TextView>(R.id.macro_widget_title)
            assertTrue(compactTitle.text.toString().startsWith("−2°C"))
            val compactRows=compact.findViewById<android.widget.LinearLayout>(R.id.macro_widget_preview_rows)
            assertEquals(1,compactRows.childCount)
            val compactLine=compactRows.getChildAt(0) as android.widget.LinearLayout
            assertEquals(3,compactLine.childCount)
            assertTrue(compactLine.bottom<=compactScroll.height)
            assertEquals("64%",compactLine.getChildAt(2).findViewById<TextView>(R.id.macro_widget_item_right).text.toString())
            val groups=current.findViewById<android.widget.LinearLayout>(R.id.macro_widget_preview_rows)
            val facts=(1 until groups.childCount).flatMap { index ->
                val group=groups.getChildAt(index) as android.widget.LinearLayout
                (0 until group.childCount).map(group::getChildAt).filter { it.findViewById<View>(R.id.macro_widget_item_right)!=null }
            }
            assertEquals(6,facts.size)
            facts.forEachIndexed { index,fact ->
                val label=fact.findViewById<TextView>(R.id.macro_widget_item_left)
                val value=fact.findViewById<TextView>(R.id.macro_widget_item_right)
                assertEquals(if(now[index+1].left=="Вероятность осадков") "Осадки" else now[index+1].left,label.text.toString())
                assertEquals(now[index+1].right,value.text.toString())
                assertEquals(label.left,value.left)
                assertTrue(value.top>=label.bottom)
            }
            val scale=720f/width
            val bitmap=android.graphics.Bitmap.createBitmap(720,(host.height*scale).toInt(),android.graphics.Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(bitmap).apply { scale(scale,scale); host.draw(this) }
            java.io.File(context.cacheDir,"weather163-widget-preview.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
            bitmap.recycle()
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
                        val weekRows=view.findViewById<android.widget.LinearLayout>(R.id.macro_widget_week_days)
                        assertEquals(7,weekRows.childCount)
                        assertEquals(android.widget.LinearLayout.HORIZONTAL,weekRows.orientation)
                        val density=context.resources.displayMetrics.density
                        val width=(292*density).toInt()
                        val height=(166*density).toInt()
                        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
                        view.layout(0,0,width,height)
                        week.forEachIndexed { index, day ->
                            val dayRow=weekRows.getChildAt(index)
                            assertEquals(day.left,dayRow.findViewById<TextView>(R.id.macro_widget_item_left).text.toString())
                            assertEquals(day.detail,dayRow.findViewById<TextView>(R.id.macro_widget_week_date).text.toString())
                            assertEquals(day.right.substringBefore(" / "),dayRow.findViewById<TextView>(R.id.macro_widget_item_right).text.toString())
                            assertEquals(day.right.substringAfter(" / "),dayRow.findViewById<TextView>(R.id.macro_widget_week_low).text.toString())
                            val low=dayRow.findViewById<TextView>(R.id.macro_widget_week_low)
                            assertTrue("The low temperature must fit inside the cell",low.height>0 && low.bottom<=dayRow.height)
                            assertTrue("The complete day cell must fit inside the weekly strip",dayRow.top>=0 && dayRow.bottom<=weekRows.height)
                            assertTrue(dayRow.width>0)
                            if(index>0) assertTrue(dayRow.left>=weekRows.getChildAt(index-1).right)
                            val dayIcon=dayRow.findViewById<ImageView>(R.id.macro_widget_weather_right)
                            assertEquals(View.VISIBLE,dayIcon.visibility)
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

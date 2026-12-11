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
                        assertEquals(7,weekRows.childCount)
                        week.forEachIndexed { index, day ->
                            val dayRow=weekRows.getChildAt(index)
                            assertEquals(day.left,row(view,index).text.toString())
                            val temperature=dayRow.findViewById<TextView>(R.id.macro_widget_item_right).text as Spanned
                            assertEquals(day.right,temperature.toString())
                            assertEquals(1,temperature.getSpans(0,temperature.length,RelativeSizeSpan::class.java).size)
                            val dayIcon=dayRow.findViewById<ImageView>(R.id.macro_widget_weather_right)
                            assertEquals(View.VISIBLE,dayIcon.visibility)
                            assertEquals(iconSize,dayIcon.layoutParams.width)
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

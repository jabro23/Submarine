package app.submarine

import android.app.job.JobScheduler
import android.appwidget.*
import android.content.ComponentName
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.widget.*
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.ServiceAccess
import app.submarine.widget.*
import org.junit.Assert.*
import org.junit.Test

class ConnectionWidgetTest {
    @Test fun widgetBindsRendersAndSwitchesToManualRefresh() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val c=ins.targetContext
        val host=AppWidgetHost(c,71622)
        val manager=AppWidgetManager.getInstance(c)
        val id=host.allocateAppWidgetId()
        val component=ComponentName(c,ConnectionWidget::class.java)
        val prefs=WidgetState.prefs(c)
        ins.uiAutomation.adoptShellPermissionIdentity("android.permission.BIND_APPWIDGET")
        try {
            assertTrue(manager.bindAppWidgetIdIfAllowed(id,component))
            val provider=manager.getAppWidgetInfo(id)
            prefs.edit().putInt("minutes",60).putInt("transparency",40).putInt("motion",0).putBoolean("button",true).commit()
            WidgetState.schedule(c)
            assertEquals(3600000L,c.getSystemService(JobScheduler::class.java).getPendingJob(WidgetState.PERIODIC)!!.intervalMillis)
            ins.runOnMainSync {
                WidgetState.draw(c,ServiceAccess.DISK_ONLY)
                WidgetState.draw(c,ServiceAccess.DISK_ONLY,refreshing=true)
                val refreshing=host.createView(c,id,provider)
                assertEquals(View.VISIBLE,refreshing.findViewById<ProgressBar>(R.id.widget_refreshing).visibility)
                assertEquals("Проверка связи",refreshing.findViewById<TextView>(R.id.network_label).text.toString())
                WidgetState.draw(c,ServiceAccess.DISK_ONLY)
                val view=host.createView(c,id,provider)
                assertEquals(View.GONE,view.findViewById<ProgressBar>(R.id.widget_refreshing).visibility)
                assertEquals("Только Диск",view.findViewById<TextView>(R.id.network_label).text.toString())
                val backdrop=(view.findViewById<ImageView>(R.id.widget_back).drawable as BitmapDrawable).bitmap
                assertEquals(0,Color.alpha(backdrop.getPixel(5,5)))
                assertEquals(0,Color.alpha(backdrop.getPixel(3,backdrop.height/4)))
                assertTrue(Color.alpha(backdrop.getPixel(backdrop.width/2,backdrop.height/2))>=153)
            }
            prefs.edit().putInt("minutes",0).putInt("motion",2).commit()
            WidgetState.schedule(c)
            assertNull(c.getSystemService(JobScheduler::class.java).getPendingJob(WidgetState.PERIODIC))
            ins.runOnMainSync {
                WidgetState.draw(c,ServiceAccess.GOOGLE)
                val view=host.createView(c,id,provider)
                assertEquals(View.GONE,view.findViewById<ImageView>(R.id.boat).visibility)
                assertEquals(8,view.findViewById<ViewFlipper>(R.id.waves).childCount)
                for((tap,title) in mapOf("refresh" to "Обновить статус","open" to "Открыть приложение","settings" to "Настройки виджета")) {
                    prefs.edit().putString("tap-$id",tap).commit()
                    WidgetState.draw(c,ServiceAccess.GOOGLE)
                    val actionView=host.createView(c,id,provider).findViewById<View>(R.id.widget_scene)
                    assertTrue(actionView.contentDescription.endsWith(title))
                    assertTrue(actionView.isClickable)
                }
                for(light in listOf(true,false)) {
                    prefs.edit().putBoolean("lightCard-$id",light).commit()
                    WidgetState.draw(c,ServiceAccess.GOOGLE)
                    val card=host.createView(c,id,provider)
                    val label=card.findViewById<TextView>(R.id.network_label)
                    assertEquals(android.graphics.Color.parseColor(if(light) "#102930" else "#FFFFFF"),label.currentTextColor)
                    val glass=(card.findViewById<ImageView>(R.id.widget_back).drawable as BitmapDrawable).bitmap
                    prefs.edit().putBoolean("glass-$id",false).commit()
                    WidgetState.draw(c,ServiceAccess.GOOGLE)
                    val plain=(host.createView(c,id,provider).findViewById<ImageView>(R.id.widget_back).drawable as BitmapDrawable).bitmap
                    assertEquals(153,Color.alpha(plain.getPixel(plain.width/2,plain.height/2)))
                    assertFalse(plain.sameAs(glass))
                    prefs.edit().remove("glass-$id").commit()
                }
                for(style in 0..3) {
                    prefs.edit().putInt("layout-$id",style).putBoolean("detailed-$id",style%2==0).commit()
                    WidgetState.draw(c,ServiceAccess.DISK_ONLY)
                    val variant=host.createView(c,id,provider)
                    assertNotNull(variant.findViewById<View>(R.id.widget_scene))
                    if(style==3) assertNull(variant.findViewById<View>(R.id.network_label)) else {
                        assertEquals(if(style==0) View.VISIBLE else View.GONE,variant.findViewById<View>(R.id.widget_controls).visibility)
                        assertEquals(if(style==2) View.VISIBLE else View.GONE,variant.findViewById<View>(R.id.widget_refresh_large).visibility)
                    }
                }
            }
            val configIntent=android.content.Intent(c,WidgetSettings::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id)
            androidx.test.core.app.ActivityScenario.launch<WidgetSettings>(configIntent).use { scenario ->
                fun node(label:String):android.view.accessibility.AccessibilityNodeInfo {
                    fun find(item:android.view.accessibility.AccessibilityNodeInfo?):android.view.accessibility.AccessibilityNodeInfo? {
                        if(item==null) return null
                        if(item.text?.toString()==label || item.contentDescription?.toString()==label) return item
                        return (0 until item.childCount).firstNotNullOfOrNull { find(item.getChild(it)) }
                    }
                    repeat(60) {
                        if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                        find(ins.uiAutomation.rootInActiveWindow)?.let { return it }
                        Thread.sleep(100)
                    }
                    error("Missing widget setting $label")
                }
                fun click(label:String) {
                    var item=node(label)
                    while(!item.isClickable) item=requireNotNull(item.parent)
                    assertTrue(item.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                }
                node("Вид на рабочем столе")
                click(c.getString(R.string.widget_all_widgets))
                node("Проверять доступность")
                scenario.recreate()
                node("Проверять доступность")
                click(c.getString(R.string.widget_this_widget))
                click("Сохранить")
                ins.waitForIdleSync()
                assertEquals("settings",prefs.getString("tap-$id",null))
            }
        } finally {
            host.deleteHost()
            ConnectionWidget().onDisabled(c)
            prefs.edit().clear().commit()
            ins.uiAutomation.dropShellPermissionIdentity()
        }
    }
}

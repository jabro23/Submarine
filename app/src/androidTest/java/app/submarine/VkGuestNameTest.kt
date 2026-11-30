package app.submarine

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VkGuestNameTest {
    @Test fun fillsLateGuestFieldAndPreservesEditedName() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val loaded=CountDownLatch(1)
        lateinit var web:WebView
        fun evaluate(script:String):String {
            val result=AtomicReference<String>()
            val done=CountDownLatch(1)
            instrumentation.runOnMainSync { web.evaluateJavascript(script) { result.set(it);done.countDown() } }
            check(done.await(5,TimeUnit.SECONDS))
            return result.get()
        }
        instrumentation.runOnMainSync {
            web=WebView(context)
            web.settings.javaScriptEnabled=true
            web.layout(0,0,480,720)
            web.webViewClient=object:WebViewClient() {
                override fun onPageFinished(view:WebView,url:String) { loaded.countDown() }
            }
            web.loadDataWithBaseURL("https://vk.ru/call/join/testname",
                "<html><body><input id='email' placeholder='Email'></body></html>","text/html","UTF-8",null)
        }
        try {
            check(loaded.await(8,TimeUnit.SECONDS))
            val script=context.assets.open("vk-guest-name.js").bufferedReader().use { it.readText() }
            evaluate(script)
            evaluate("document.body.insertAdjacentHTML('beforeend','<input id=guest aria-label=\"Ваше имя\">')")
            assertEquals("true",evaluate("/^Гость [0-9]{5}$/.test(guest.value) && email.value === ''"))
            evaluate("guest.value='Моё имя'; document.body.appendChild(document.createElement('div'))")
            evaluate(script)
            assertEquals("\"Моё имя\"",evaluate("guest.value"))
        } finally { instrumentation.runOnMainSync { web.destroy() } }
    }
}

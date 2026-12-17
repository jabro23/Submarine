package app.submarine

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VkJoinButtonTest {
    @Test fun signedInJoinWaitsForChallengeThenHandlesConnectLabel() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val loaded=CountDownLatch(1)
        lateinit var web:WebView
        fun evaluate(code:String):String {
            val result=AtomicReference<String>()
            val finished=CountDownLatch(1)
            instrumentation.runOnMainSync { web.evaluateJavascript(code) { result.set(it); finished.countDown() } }
            assertTrue(finished.await(5,TimeUnit.SECONDS))
            return result.get()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                web=WebView(activity)
                web.settings.javaScriptEnabled=true
                web.webViewClient=object:WebViewClient() {
                    override fun onPageFinished(view:WebView,url:String) { loaded.countDown() }
                }
                activity.setContentView(web)
                web.loadDataWithBaseURL("https://vk.ru/call/join/test-call",
                    """
                    <html><body>
                    <button id="join" aria-label="Звонок" hidden onclick="window.joined++">Подключиться к звонку</button>
                    <p>Войти в VK</p>
                    <iframe id="captcha" title="captcha" srcdoc="Проверка"></iframe>
                    <script>window.joined=0</script>
                    </body></html>
                    """.trimIndent(),"text/html","UTF-8",null)
            }
            assertTrue(loaded.await(8,TimeUnit.SECONDS))
            val asset=instrumentation.targetContext.assets.open("vk-guest.js").bufferedReader().use { it.readText() }
            evaluate("window.submarineSignedIn=true; window.SubmarineLab={postMessage: m => { if(JSON.parse(m).kind==='login') window.submarineManual=true; }};\n"+asset)
            Thread.sleep(800)
            assertEquals("0",evaluate("window.joined"))
            assertEquals("false",evaluate("window.submarineManual===true"))
            evaluate("document.getElementById('captcha').remove(); document.getElementById('join').hidden=false")
            repeat(30) {
                if(evaluate("window.joined")=="1") return@use
                Thread.sleep(100)
            }
            fail("VK join button was not activated")
        }
    }
}

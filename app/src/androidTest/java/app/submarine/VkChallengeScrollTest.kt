package app.submarine

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VkChallengeScrollTest {
    @Test fun scrollsToChallengeBelowFoldInCompactWebView() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val loaded = CountDownLatch(1)
        lateinit var web: WebView
        fun evaluate(script: String): String {
            val result = AtomicReference<String>()
            val done = CountDownLatch(1)
            instrumentation.runOnMainSync {
                web.evaluateJavascript(script) { result.set(it); done.countDown() }
            }
            check(done.await(5, TimeUnit.SECONDS))
            return result.get()
        }
        instrumentation.runOnMainSync {
            web = WebView(context)
            web.settings.javaScriptEnabled = true
            web.layout(0, 0, 420, 440)
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) { loaded.countDown() }
            }
            web.loadDataWithBaseURL("https://vk.ru/",
                "<body style='height:4000px'><button id='check' style='margin-top:2000px'>Я не робот</button></body>",
                "text/html", "UTF-8", null)
        }
        try {
            check(loaded.await(8, TimeUnit.SECONDS))
            val visible = "check.getBoundingClientRect().top >= 0 && check.getBoundingClientRect().bottom <= innerHeight"
            assertEquals("false", evaluate(visible))
            evaluate("window.challengeEvents=[]; window.SubmarineChallenge={postMessage: message => challengeEvents.push(message)}")
            evaluate(context.assets.open("vk-challenge.js").bufferedReader().use { it.readText() })
            val deadline = android.os.SystemClock.elapsedRealtime() + 5000
            while (evaluate(visible) != "true" && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
            assertEquals("true", evaluate(visible))
            assertEquals("[\"visible\"]", evaluate("JSON.stringify(challengeEvents)").let { org.json.JSONTokener(it).nextValue().toString() })
            evaluate("check.remove()")
            val hiddenDeadline = android.os.SystemClock.elapsedRealtime() + 5000
            while (evaluate("challengeEvents.includes('hidden')") != "true" && android.os.SystemClock.elapsedRealtime() < hiddenDeadline) Thread.sleep(50)
            assertEquals("true", evaluate("challengeEvents.includes('hidden')"))
        } finally {
            instrumentation.runOnMainSync { web.destroy() }
        }
    }
}

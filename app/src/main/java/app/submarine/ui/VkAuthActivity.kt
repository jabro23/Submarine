package app.submarine.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.net.Uri
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.submarine.R
import app.submarine.net.VK_MOBILE_LOGIN
import app.submarine.net.trustedVkPage
import kotlinx.coroutines.flow.MutableStateFlow

private val vkSessionCookieNames=setOf("remixsid","remixsid6")
private val vkAccountLandingHosts=setOf("vk.com","m.vk.com","vk.ru","m.vk.ru")
private val vkVerificationMarkers=listOf("login","auth","captcha","challenge","validate")

internal fun hasVkSessionCookie(header:String):Boolean = header.split(';').any { entry ->
    val cookie=entry.trim()
    cookie.substringBefore('=') in vkSessionCookieNames && cookie.substringAfter('=', "").isNotBlank()
}

internal fun isVkAccountLanding(scheme:String?,host:String?,path:String?,action:String?):Boolean =
    scheme=="https" && host in vkAccountLandingHosts && vkVerificationMarkers.none {
        path.orEmpty().contains(it,ignoreCase=true) || action.orEmpty().contains(it,ignoreCase=true)
    }

internal fun keepCheckingVkLogin(automatic:Boolean,formVisible:Boolean,attempt:Int):Boolean =
    automatic || !formVisible && attempt<24

internal object VkWebSession {
    private val roots = listOf("vk.com", "vk.ru")
    private val hosts = roots.flatMap { root -> listOf(root, "m.$root", "id.$root", "login.$root", "oauth.$root") }
    val signedIn = MutableStateFlow(false)

    fun refresh(): Boolean {
        val cookies = CookieManager.getInstance()
        val present = hosts.any { host ->
            hasVkSessionCookie(cookies.getCookie("https://$host/").orEmpty())
        }
        signedIn.value=present
        return present
    }

    fun signOut(completed:(Boolean)->Unit) {
        val cookies=CookieManager.getInstance()
        val expirations=hosts.flatMap { host -> vkSessionCookieNames.flatMap { name ->
            val expires="$name=; Max-Age=0; Path=/; Secure"
            val root=roots.first { host==it || host.endsWith(".$it") }
            listOf("https://$host/" to expires, "https://$host/" to "$expires; Domain=$host",
                "https://$host/" to "$expires; Domain=$root")
        } }
        var pending=expirations.size
        for((url,cookie) in expirations) cookies.setCookie(url,cookie) {
            if(--pending==0) {
                cookies.flush()
                completed(!refresh())
            }
        }
    }
}

/**
 * VK login lives in its own Activity, not in a Compose Dialog.
 *
 * A WebView inside a full-screen Compose Dialog can lose its surface when the
 * keyboard opens (visible as a black page). A normal Activity with
 * adjustResize keeps the WebView attached and keeps SMS, caller-number and QR
 * auth usable. Cookies stay in the app's WebView cookie store; no password or
 * code is ever copied into native code.
 */
open class VkAuthActivity : Activity() {
    companion object {
        const val EXTRA_URL = "url"
        private const val VK_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private val ALLOWED_HOSTS = setOf("vk.com", "vk.ru", "vk.me", "calls.okcdn.ru")
    }

    private lateinit var holder: FrameLayout
    private var web: WebView? = null
    private var loading: View? = null
    private var currentUrl: String = VK_MOBILE_LOGIN
    private var settledPage:String?=null
    private var loginProbe=0
    private var retriedSilentLanding=false
    protected open val automatic=false
    private val promoScript: String by lazy {
        assets.open("vk-promo.js").bufferedReader().use { it.readText() }
    }
    private val settleScript = """
        (() => {
          const visible = el => {
            if (!el || el.disabled) return false;
            const r = el.getBoundingClientRect();
            if (r.width < 4 || r.height < 4) return false;
            const s = getComputedStyle(el);
            return s.visibility !== 'hidden' && s.display !== 'none';
          };
          const text = ((document.body && document.body.innerText) || '').slice(0, 12000);
          if (/Вход без пароля и кода|Войти через приложение/i.test(text)) {
            const closePattern = /^(отмена|закрыть|close|×|✕|✖|x)$/i;
            const nodes = [...document.querySelectorAll('[aria-label],button,[role="button"]')];
            const close = nodes.find(el => visible(el) && closePattern.test(
              ((el.getAttribute('aria-label') || '') + ' ' + (el.textContent || '')).trim()));
            if (close) { close.click(); return false; }
          }
          const input = document.querySelector('input[type="tel"],input[type="password"],input[type="email"],input[type="text"]');
          if (input) return true;
          return false;
        })()
    """.trimIndent()

    private fun pillButton(label: String, accent: Boolean, action: () -> Unit): Button {
        val fill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 26.dp.toFloat()
            setColor(if (accent) Color.rgb(52, 111, 245) else Color.rgb(38, 51, 61))
        }
        val background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(56, 255, 255, 255)),
            fill,
            null
        )
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            this.background = background
            stateListAnimator = null
            elevation = 0f
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(18.dp, 0, 18.dp, 0)
            setOnClickListener { action() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(if(automatic) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            else WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.statusBarColor = if(automatic) Color.TRANSPARENT else Color.BLACK
        window.navigationBarColor = if(automatic) Color.TRANSPARENT else Color.BLACK
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            if(automatic) alpha=0f
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(12.dp, 10.dp, 12.dp, 10.dp)
        }
        bar.addView(pillButton(getString(R.string.ui_close), false) { finish() },
            LinearLayout.LayoutParams(0, 52.dp, 1f).apply { setMargins(4.dp, 0, 4.dp, 0) })
        bar.addView(pillButton(getString(R.string.ui_start_over), true) { recreateWeb(currentUrl) },
            LinearLayout.LayoutParams(0, 52.dp, 1f).apply { setMargins(4.dp, 0, 4.dp, 0) })
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        holder = FrameLayout(this)
        root.addView(holder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        loading = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(ProgressBar(this@VkAuthActivity).apply { isIndeterminate = true },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER))
            addView(TextView(this@VkAuthActivity).apply {
                text = getString(R.string.ui_vk_loading)
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = android.view.Gravity.CENTER
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER).apply {
                topMargin = 72.dp
            })
        }
        holder.addView(loading, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)

        currentUrl = intent.getStringExtra(EXTRA_URL)?.takeIf(::trustedVkPage) ?: VK_MOBILE_LOGIN
        createWeb(currentUrl)
    }

    private fun retrySilentLanding(view:WebView) {
        if(web!==view || isFinishing || completeOnVerifiedPage(view)) return
        if(retriedSilentLanding || !VkWebSession.refresh()) {
            finish()
            return
        }
        // A VK redirect can finish before the account landing page is ready.
        // Reopen the ordinary VK page once, without submitting any form.
        retriedSilentLanding=true
        CookieManager.getInstance().flush()
        recreateWeb(VK_MOBILE_LOGIN)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWeb(url: String) {
        loginProbe++
        settledPage=null
        web?.let { old ->
            (old.parent as? ViewGroup)?.removeView(old)
            old.stopLoading()
            old.destroy()
        }
        val view = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.userAgentString = VK_MOBILE_UA
            isFocusableInTouchMode = !automatic
            if(automatic) isFocusable=false
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    if(web!==view) return
                    loginProbe++
                    settledPage=null
                    currentUrl = url
                    loading?.visibility = View.VISIBLE
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if(web!==view || view.url!=url) return
                    settledPage=url
                    runCatching { view.evaluateJavascript(promoScript, null) }
                    CookieManager.getInstance().flush()
                    settleLogin(view,++loginProbe,0)
                }

                override fun onPageCommitVisible(view: WebView, url: String) {
                    runCatching { view.evaluateJavascript(promoScript, null) }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: android.webkit.WebResourceError
                ) {
                    if(automatic && request.isForMainFrame) view.post { retrySilentLanding(view) }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    response: WebResourceResponse
                ) {
                    if(automatic && request.isForMainFrame && response.statusCode !in setOf(401,403)) finish()
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    // Never launch market://, vk:// or intent:// from the auth page:
                    // that is what opens the "install VK" prompt. SMS, QR and the
                    // web login all stay inside this WebView.
                    if (uri.scheme != "https") return true
                    val host = uri.host.orEmpty()
                    val allowed = host in ALLOWED_HOSTS ||
                        listOf(".vk.com", ".vk.ru", ".vk.me").any { host.endsWith(it) }
                    return !allowed
                }
            }
        }
        web = view
        holder.removeAllViews()
        holder.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loading?.let { holder.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        view.postDelayed({
            if (web === view) view.loadUrl(url)
        }, 250)
        if(automatic) view.postDelayed({
            retrySilentLanding(view)
        },if(retriedSilentLanding) 7_000L else 15_000L)
    }

    private fun recreateWeb(url: String) {
        val target = url.takeIf(::trustedVkPage) ?: VK_MOBILE_LOGIN
        createWeb(target)
    }

    private fun completeOnVerifiedPage(view:WebView):Boolean {
        if(settledPage==null || view.url!=settledPage) return false
        val page=Uri.parse(view.url.orEmpty())
        val action=if(page.isHierarchical) page.getQueryParameter("act") else null
        if(isVkAccountLanding(page.scheme,page.host,page.path,action) && VkWebSession.refresh()) {
            CookieManager.getInstance().flush()
            setResult(RESULT_OK)
            finish()
            return true
        }
        return false
    }

    private fun settleLogin(view:WebView,probe:Int,attempt:Int) {
        if(web!==view || isFinishing || loginProbe!=probe || completeOnVerifiedPage(view)) return
        view.evaluateJavascript(settleScript) { result ->
            if(web!==view || isFinishing || loginProbe!=probe) return@evaluateJavascript
            if(automatic && attempt==12 && !retriedSilentLanding && VkWebSession.refresh() && result?.trim()!="true") {
                retrySilentLanding(view)
            } else if(keepCheckingVkLogin(automatic,result?.trim()=="true",attempt)) {
                view.postDelayed({ settleLogin(view,probe,attempt+1) },250)
            } else loading?.visibility=View.GONE
        }
    }

    override fun onBackPressed() {
        val view = web
        if (view != null && view.canGoBack()) view.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        web?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
            view.destroy()
        }
        web = null
        super.onDestroy()
    }

    private val Int.dp: Int
        get() = (this * resources.displayMetrics.density).toInt()
}

class VkSilentAuthActivity : VkAuthActivity() {
    override val automatic=true
}

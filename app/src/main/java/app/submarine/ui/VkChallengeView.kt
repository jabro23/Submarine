package app.submarine.ui

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

internal fun WebView.observeVkChallenge(
    origins: Set<String>,
    onVisible: () -> Unit,
    onExpiredLink: () -> Unit,
    onHidden: () -> Unit = {}
) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
        WebViewCompat.addWebMessageListener(this, "SubmarineChallenge", origins) { _, message, _, mainFrame, _ ->
            when (message.data) {
                "visible" -> onVisible()
                "hidden" -> onHidden()
                "expiredLink" -> if (mainFrame) onExpiredLink()
            }
        }
    }
    val layout = context.assets.open("vk-challenge.js").bufferedReader().use { it.readText() }
    WebViewCompat.addDocumentStartJavaScript(this, layout, origins)
}

internal fun WebView.focusVkChallenge(focused: Boolean) {
    evaluateJavascript("window.submarineFocusChallenge?.($focused)", null)
}

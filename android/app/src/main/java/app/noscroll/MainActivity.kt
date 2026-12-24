package app.noscroll

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import app.noscroll.shield.ShieldSettings
import app.noscroll.shield.StatusActivity
import app.noscroll.web.EngineInjector
import app.noscroll.web.SessionCookieJar
import app.noscroll.web.WrappedWebViewClient
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private fun otherService(current: String) = if (current == "instagram") "youtube" else "instagram"
private fun serviceLabel(service: String) = if (service == "youtube") "YouTube" else "Instagram"

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var rootContainer: FrameLayout
    private lateinit var popupMenuAnchor: View
    private lateinit var wrappedClient: WrappedWebViewClient
    private lateinit var cookieJar: SessionCookieJar
    private var currentService = "instagram"
    private var webViewPageScale = 1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startApp()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startApp() {
        cookieJar = SessionCookieJar(this)
        val shieldSettings = ShieldSettings(this)
        shieldSettings.ensureDefaultsInitialized()

        wrappedClient = WrappedWebViewClient(
            onRouteChange = { /* engine handles SPA routing in-page */ },
            isMediaBlockingEnabled = { true },
        )

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = wrappedClient
            addJavascriptInterface(EngineInjector.Bridge {
                xCss: Float, yCss: Float ->
                runOnUiThread {
                    val host = runCatching { Uri.parse(webView.url).host.orEmpty().lowercase() }
                        .getOrDefault("")
                    val expectedDomain = if (currentService == "youtube") "youtube.com" else "instagram.com"
                    if (host == expectedDomain || host.endsWith(".$expectedDomain")) {
                        showAppMenu(xCss, yCss)
                    }
                }
            }, "NoScrollAndroid")
        }

        rootContainer = FrameLayout(this).apply {
            addView(webView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
        }
        popupMenuAnchor = View(this).apply {
            alpha = 0f
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        rootContainer.addView(
            popupMenuAnchor,
            FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.LEFT),
        )

        setContentView(rootContainer)

        lifecycleScope.launch {
            cookieJar.switchTo(DEFAULT_ACCOUNT)
            loadService(currentService)
        }
    }
    private fun showAppMenu(xCss: Float, yCss: Float) {
        val density = resources.displayMetrics.density
        val cssToScreenPixels = density * webViewPageScale
        val webViewScreenLocation = IntArray(2)
        val rootScreenLocation = IntArray(2)
        webView.getLocationOnScreen(webViewScreenLocation)
        rootContainer.getLocationOnScreen(rootScreenLocation)

        val localX = (
            webViewScreenLocation[0] + (xCss * cssToScreenPixels).roundToInt() - rootScreenLocation[0]
        ).coerceIn(0, (rootContainer.width - 1).coerceAtLeast(0))
        val localY = (
            webViewScreenLocation[1] + (yCss * cssToScreenPixels).roundToInt() - rootScreenLocation[1]
        ).coerceIn(0, (rootContainer.height - 1).coerceAtLeast(0))
        popupMenuAnchor.x = localX.toFloat()
        popupMenuAnchor.y = localY.toFloat()

        PopupMenu(this, popupMenuAnchor, Gravity.END).apply {
            menu.add(0, MENU_SWITCH, 0, "Switch to ${serviceLabel(otherService(currentService))}")
            menu.add(0, MENU_STATUS, 1, "Status")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_SWITCH -> {
                        switchService(otherService(currentService))
                        true
                    }
                    MENU_STATUS -> {
                        startActivity(Intent(this@MainActivity, StatusActivity::class.java))
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    private fun switchService(service: String) {
        if (service == currentService) return
        currentService = service
        loadService(service)
    }

    private fun loadService(service: String) {
    if (!EngineInjector.install(this, webView, wrappedClient, service) { scale ->
        webViewPageScale = scale
    }) {
        android.widget.Toast.makeText(
            this,
            "NoScroll security verification failed. The page was not loaded.",
            android.widget.Toast.LENGTH_LONG,
        ).show()
        return
    }

    webView.loadUrl(homeUrl(service))
}

    private fun homeUrl(service: String) = when (service) {
        "youtube" -> "https://m.youtube.com/"
        else -> "https://www.instagram.com/"
    }

    override fun onPause() {
        super.onPause()
        if (::cookieJar.isInitialized) {
            cookieJar.currentAccountId()?.let { cookieJar.save(it) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    companion object {
        private const val DEFAULT_ACCOUNT = "default"
        private const val MENU_SWITCH = 1
        private const val MENU_STATUS = 2
    }
}

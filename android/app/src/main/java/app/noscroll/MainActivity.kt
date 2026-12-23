package app.noscroll

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import app.noscroll.shield.ShieldSettings
import app.noscroll.shield.StatusActivity
import app.noscroll.web.EngineInjector
import app.noscroll.web.SessionCookieJar
import app.noscroll.web.WrappedWebViewClient
import kotlinx.coroutines.launch

private fun otherService(current: String) = if (current == "instagram") "youtube" else "instagram"
private fun serviceLabel(service: String) = if (service == "youtube") "YouTube" else "Instagram"

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var wrappedClient: WrappedWebViewClient
    private lateinit var cookieJar: SessionCookieJar
    private lateinit var switchMenuButton: ImageButton

    private var currentService = "instagram"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startApp()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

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
            addJavascriptInterface(EngineInjector.Bridge(), "NoScrollAndroid")
        }

        switchMenuButton = ImageButton(this).apply {
            contentDescription = "NoScroll menu"
            setImageResource(android.R.drawable.ic_menu_more)
            setColorFilter(Color.DKGRAY)
            scaleType = android.widget.ImageView.ScaleType.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xEFFFFFFF.toInt())
            }
            elevation = dp(4).toFloat()
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { showAppMenu(this) }
        }

        val root = FrameLayout(this).apply {
            addView(webView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(switchMenuButton, FrameLayout.LayoutParams(
                dp(44), dp(44),
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(12)
                rightMargin = dp(12)
            })
        }

        setContentView(root)

        lifecycleScope.launch {
            cookieJar.switchTo(DEFAULT_ACCOUNT)
            loadService(currentService)
        }
    }

    private fun showAppMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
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
        EngineInjector.install(this, webView, wrappedClient, service)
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

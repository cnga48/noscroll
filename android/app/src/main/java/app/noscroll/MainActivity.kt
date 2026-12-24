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
import android.view.MotionEvent
import android.view.ViewConfiguration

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
                val prefs = getSharedPreferences("menu_position", MODE_PRIVATE)
                topMargin = prefs.getInt("top", dp(12))
                rightMargin = prefs.getInt("right", dp(12))
            })
        }

        setContentView(root)
        enableMenuDragging(root)

        lifecycleScope.launch {
            cookieJar.switchTo(DEFAULT_ACCOUNT)
            loadService(currentService)
        }
    }
    
    private fun enableMenuDragging(root: FrameLayout) {
    val button = switchMenuButton
    val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

    var downX = 0f
    var downY = 0f
    var startTop = 0
    var startRight = 0
    var dragging = false
    var moved = false

    val longPress = Runnable {
        dragging = true
    }

    button.setOnTouchListener { view, event ->
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY

                val params = view.layoutParams as FrameLayout.LayoutParams
                startTop = params.topMargin
                startRight = params.rightMargin

                dragging = false
                moved = false

                view.postDelayed(longPress, 450)
                true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY

                if (!dragging &&
                    (kotlin.math.abs(dx) > touchSlop ||
                     kotlin.math.abs(dy) > touchSlop)
                ) {
                    moved = true
                    view.removeCallbacks(longPress)
                }

                if (dragging) {
                    val params = view.layoutParams as FrameLayout.LayoutParams

                    params.topMargin = (startTop + dy.toInt())
                        .coerceIn(0, (root.height - view.height).coerceAtLeast(0))

                    params.rightMargin = (startRight - dx.toInt())
                        .coerceIn(0, (root.width - view.width).coerceAtLeast(0))

                    view.layoutParams = params
                }

                true
            }

            MotionEvent.ACTION_UP -> {
                view.removeCallbacks(longPress)

                if (dragging) {
                    val params = view.layoutParams as FrameLayout.LayoutParams

                    getSharedPreferences("menu_position", MODE_PRIVATE)
                        .edit()
                        .putInt("top", params.topMargin)
                        .putInt("right", params.rightMargin)
                        .apply()
                } else if (!moved) {
                    view.performClick()
                }

                dragging = false
                true
            }

            MotionEvent.ACTION_CANCEL -> {
                view.removeCallbacks(longPress)
                dragging = false
                true
            }

            else -> true
        }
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
    if (!EngineInjector.install(this, webView, wrappedClient, service)) {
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

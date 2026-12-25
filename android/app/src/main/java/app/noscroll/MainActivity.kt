package app.noscroll

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import app.noscroll.shield.ShieldSettings
import app.noscroll.shield.StatusActivity
import app.noscroll.web.EngineInjector
import app.noscroll.web.PageCommitValidator
import app.noscroll.web.SessionCookieJar
import app.noscroll.web.UsageActivityCallbackGuard
import app.noscroll.web.WrappedWebViewClient
import app.noscroll.usage.ServiceUsageController
import app.noscroll.usage.ServiceUsageEligibility
import app.noscroll.usage.ServiceUsageRuntime
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

private fun otherService(current: String) = if (current == "instagram") "youtube" else "instagram"
private fun serviceLabel(service: String) = if (service == "youtube") "YouTube" else "Instagram"

internal class PopupMenuOpenGate {
    private var showing = false

    fun tryOpen(activityValid: Boolean, requestRevision: Long, currentRevision: Long): Boolean {
        if (!activityValid || requestRevision != currentRevision || showing) return false
        showing = true
        return true
    }

    fun onDismiss() { showing = false }
}

internal class CallbackCompletionGate<T : Any> {
    private val completed = Collections.newSetFromMap(WeakHashMap<T, Boolean>())

    fun completeOnce(value: T, completion: () -> Unit): Boolean {
        if (!completed.add(value)) return false
        completion()
        return true
    }
}

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var rootContainer: FrameLayout
    private lateinit var popupMenuAnchor: View
    private lateinit var wrappedClient: WrappedWebViewClient
    private lateinit var cookieJar: SessionCookieJar
    private var currentService = "instagram"
    private var webViewPageScale = 1f
    private lateinit var usageController: ServiceUsageController
    private val usageHandler = Handler(Looper.getMainLooper())
    private var activityResumed = false
    private var activityClosing = false
    private var pageReadyGeneration = -1L
    private var loadGeneration = 0L
    private var usageRevision = 0L
    private var requestedStartRevision: Long? = null
    private var startedPageGeneration: Long? = null
    private var checkpointRunnable: Runnable? = null
    private var startRetryRunnable: Runnable? = null
    private var committedPageHost: String? = null
    @Volatile private var menuLifecycleRevision = 0L
    private val popupMenuGate = PopupMenuOpenGate()
    private var activePopupMenu: PopupMenu? = null
    private var activeFullscreenView: View? = null
    private var activeFullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var savedSystemUiVisibility: Int? = null
    private val fullscreenCallbackGate = CallbackCompletionGate<WebChromeClient.CustomViewCallback>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startApp()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startApp() {
        usageController = ServiceUsageRuntime.controller(applicationContext)
        cookieJar = SessionCookieJar(this)
        val shieldSettings = ShieldSettings(this)
        shieldSettings.ensureDefaultsInitialized()

        wrappedClient = createWrappedWebViewClient(loadGeneration)

        webView = object : WebView(this) {
            override fun onVisibilityChanged(changedView: View, visibility: Int) {
                super.onVisibilityChanged(changedView, visibility)
                if (::webView.isInitialized) onWebViewVisibilityMayHaveChanged()
            }

            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(visibility)
                if (::webView.isInitialized) onWebViewVisibilityMayHaveChanged()
            }
        }.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = wrappedClient
            addJavascriptInterface(EngineInjector.Bridge {
                xCss: Float, yCss: Float ->
                val requestRevision = menuLifecycleRevision
                runOnUiThread {
                    showAppMenu(xCss, yCss, requestRevision)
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
    private fun showAppMenu(xCss: Float, yCss: Float, requestRevision: Long) {
        if (!popupMenuGate.tryOpen(
                activityValid = isMenuWindowValid(),
                requestRevision = requestRevision,
                currentRevision = menuLifecycleRevision,
            )) return

        try {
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

            val menu = PopupMenu(this, popupMenuAnchor, Gravity.END)
            activePopupMenu = menu
            menu.menu.add(0, MENU_SWITCH, 0, "Switch to ${serviceLabel(otherService(currentService))}")
            menu.menu.add(0, MENU_STATUS, 1, "Status")
            menu.setOnDismissListener {
                if (activePopupMenu === menu) activePopupMenu = null
                popupMenuGate.onDismiss()
            }
            menu.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_SWITCH -> { switchService(otherService(currentService)); true }
                    MENU_STATUS -> { startActivity(Intent(this@MainActivity, StatusActivity::class.java)); true }
                    else -> false
                }
            }
            menu.show()
        } catch (failure: RuntimeException) {
            activePopupMenu = null
            popupMenuGate.onDismiss()
            Log.e(MENU_LOG_TAG, "Could not show the service menu", failure)
        }
    }

    private fun isMenuWindowValid(): Boolean {
        if (activityClosing || isFinishing || isDestroyed || !activityResumed) return false
        if (!::webView.isInitialized || !::rootContainer.isInitialized || !::popupMenuAnchor.isInitialized) return false
        if (!webView.isAttachedToWindow || !webView.isShown || webView.windowVisibility != View.VISIBLE) return false
        if (!popupMenuAnchor.isAttachedToWindow || !popupMenuAnchor.isShown) return false
        if (!rootContainer.isAttachedToWindow || !rootContainer.isShown) return false
        val decorToken = window.decorView.windowToken ?: return false
        return webView.windowToken == decorToken &&
            popupMenuAnchor.windowToken == decorToken &&
            rootContainer.windowToken == decorToken &&
            currentWebViewMatchesService()
    }

    private fun currentWebViewMatchesService(): Boolean {
        val host = runCatching { Uri.parse(webView.url).host }.getOrNull()
        return ServiceUsageEligibility.hostMatches(currentService, host)
    }

    private fun dismissActivePopupMenu() {
        activePopupMenu?.dismiss()
        activePopupMenu = null
        popupMenuGate.onDismiss()
    }

    private fun switchService(service: String) {
        if (service == currentService) return
        stopUsageSession()
        currentService = service
        loadService(service)
    }

    private fun loadService(service: String) {
        menuLifecycleRevision += 1
        dismissActivePopupMenu()
        loadGeneration += 1
        pageReadyGeneration = -1L
        committedPageHost = null
        hideFullscreenCustomView(completeCallback = true)
        webView.stopLoading()
        wrappedClient = createWrappedWebViewClient(loadGeneration)
        webView.webViewClient = wrappedClient
        val callbackGeneration = loadGeneration
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (newProgress == 100) view?.url?.let { onServicePageCommitted(it, callbackGeneration) }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (callback == null) return
                if (view == null) {
                    completeFullscreenCallback(callback)
                    return
                }
                showFullscreenCustomView(view, callback)
            }

            @Deprecated("Deprecated in Java")
            override fun onShowCustomView(view: View?, requestedOrientation: Int, callback: CustomViewCallback?) {
                onShowCustomView(view, callback)
            }

            override fun onHideCustomView() {
                hideFullscreenCustomView(completeCallback = true)
            }
        }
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

    private fun createWrappedWebViewClient(generation: Long) = WrappedWebViewClient(
        onRouteChange = { /* engine handles SPA routing in-page */ },
        isMediaBlockingEnabled = { true },
        loadGeneration = generation,
        onPageReady = ::onServicePageCommitted,
    )

    private fun onServicePageCommitted(url: String, callbackGeneration: Long) {
        runOnUiThread {
            if (activityClosing || isDestroyed || !PageCommitValidator.accepts(
                    callbackGeneration = callbackGeneration,
                    currentGeneration = loadGeneration,
                    callbackUrl = url,
                    currentWebViewUrl = if (::webView.isInitialized) webView.url else null,
                    serviceId = currentService,
                )) return@runOnUiThread
            val host = runCatching { Uri.parse(url).host }.getOrNull()?.lowercase()
            committedPageHost = host
            pageReadyGeneration = callbackGeneration
            reevaluateUsageStart()
        }
    }

    private fun webViewIsVisible(): Boolean =
        activeFullscreenView?.let {
            it.isAttachedToWindow && it.isShown && it.windowVisibility == View.VISIBLE
        } ?: (::webView.isInitialized && webView.isAttachedToWindow && webView.isShown &&
            webView.visibility == View.VISIBLE && webView.windowVisibility == View.VISIBLE &&
            webView.width > 0 && webView.height > 0)

    private fun canCountCurrentPage(): Boolean {
        if (!activityResumed || pageReadyGeneration != loadGeneration || !webViewIsVisible()) return false
        val currentHost = runCatching { Uri.parse(webView.url).host }.getOrNull()
        return ServiceUsageEligibility.canStart(
            serviceId = currentService,
            pageHost = currentHost,
            activityResumed = activityResumed,
            pageCommitted = ServiceUsageEligibility.hostMatches(currentService, committedPageHost),
            webViewVisible = webViewIsVisible(),
        ) && ServiceUsageEligibility.hostMatches(currentService, currentHost)
    }

    private fun reevaluateUsageStart() {
        if (!canCountCurrentPage()) return
        val revision = usageRevision
        if (requestedStartRevision == revision || startedPageGeneration == loadGeneration) return
        requestedStartRevision = revision
        val pageGeneration = loadGeneration
        val service = currentService
        usageController.enqueueStartSession(service).whenComplete { started, failure ->
            runOnUiThread {
                if (!UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, revision, usageRevision)) return@runOnUiThread
                if (pageGeneration != loadGeneration) return@runOnUiThread
                if (failure != null) {
                    if (requestedStartRevision == revision) requestedStartRevision = null
                    reportUsageFailure("start", failure)
                    scheduleStartRetry(pageGeneration, revision)
                    return@runOnUiThread
                }
                if (revision != usageRevision || pageGeneration != loadGeneration || !canCountCurrentPage()) {
                    return@runOnUiThread
                }
                requestedStartRevision = null
                if (started == true) {
                    startedPageGeneration = pageGeneration
                    scheduleUsageCheckpoint(pageGeneration, revision)
                }
            }
        }
    }

    private fun stopUsageSession() {
        usageRevision += 1
        requestedStartRevision = null
        startedPageGeneration = null
        removeUsageCheckpoint()
        removeStartRetry()
        val callbackRevision = usageRevision
        usageController.enqueueStopSession().whenComplete { _, failure ->
            runOnUiThread {
                if (!UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, callbackRevision, usageRevision)) return@runOnUiThread
                if (failure != null) reportUsageFailure("stop", failure)
            }
        }
    }

    private fun scheduleStartRetry(pageGeneration: Long, revision: Long) {
        removeStartRetry()
        val retry = Runnable {
            startRetryRunnable = null
            if (UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, revision, usageRevision) &&
                pageGeneration == loadGeneration && canCountCurrentPage()) {
                reevaluateUsageStart()
            }
        }
        startRetryRunnable = retry
        usageHandler.postDelayed(retry, USAGE_CHECKPOINT_INTERVAL_MS)
    }

    private fun removeStartRetry() {
        startRetryRunnable?.let(usageHandler::removeCallbacks)
        startRetryRunnable = null
    }

    private fun onWebViewVisibilityMayHaveChanged() {
        if (activityClosing || isDestroyed) return
        if (canCountCurrentPage()) reevaluateUsageStart()
        else if (requestedStartRevision != null || startedPageGeneration != null) stopUsageSession()
    }

    private fun scheduleUsageCheckpoint(pageGeneration: Long, revision: Long) {
        removeUsageCheckpoint()
        val task = Runnable {
            if (pageGeneration != loadGeneration || revision != usageRevision || !canCountCurrentPage()) {
                if (startedPageGeneration != null) stopUsageSession()
                return@Runnable
            }
            usageController.enqueueCheckpoint().whenComplete { state, failure ->
                runOnUiThread {
                    if (!UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, revision, usageRevision)) return@runOnUiThread
                    if (pageGeneration != loadGeneration) return@runOnUiThread
                    if (failure != null) reportUsageFailure("checkpoint", failure)
                    if (pageGeneration != loadGeneration || revision != usageRevision || !canCountCurrentPage()) return@runOnUiThread
                    if (state?.isLimitReached == true) {
                        startedPageGeneration = null
                        removeUsageCheckpoint()
                    } else if (startedPageGeneration == pageGeneration) {
                        scheduleUsageCheckpoint(pageGeneration, revision)
                    }
                }
            }
        }
        checkpointRunnable = task
        usageHandler.postDelayed(task, USAGE_CHECKPOINT_INTERVAL_MS)
    }

    private fun removeUsageCheckpoint() {
        checkpointRunnable?.let(usageHandler::removeCallbacks)
        checkpointRunnable = null
    }

    private fun reportUsageFailure(operation: String, failure: Throwable) {
        Log.e(USAGE_LOG_TAG, "Daily usage $operation failed; the controller will retry when possible", failure)
        if (!activityClosing && !isFinishing && !isDestroyed) {
            android.widget.Toast.makeText(
                this,
                "Daily usage could not be saved. NoScroll will retry.",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onResume() {
        super.onResume()
        menuLifecycleRevision += 1
        activityResumed = true
        usageRevision += 1
        reevaluateUsageStart()
    }

    private fun homeUrl(service: String) = when (service) {
        "youtube" -> "https://m.youtube.com/"
        else -> "https://www.instagram.com/"
    }

    override fun onPause() {
        menuLifecycleRevision += 1
        activityResumed = false
        dismissActivePopupMenu()
        hideFullscreenCustomView(completeCallback = true)
        stopUsageSession()
        super.onPause()
        if (::cookieJar.isInitialized) {
            cookieJar.currentAccountId()?.let { cookieJar.save(it) }
        }
    }

    override fun onDestroy() {
        menuLifecycleRevision += 1
        activityClosing = true
        activityResumed = false
        dismissActivePopupMenu()
        hideFullscreenCustomView(completeCallback = true)
        stopUsageSession()
        usageHandler.removeCallbacksAndMessages(null)
        checkpointRunnable = null
        startRetryRunnable = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeFullscreenView != null) hideFullscreenCustomView(completeCallback = true)
        else if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    private fun showFullscreenCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (activeFullscreenView != null) {
            if (callback !== activeFullscreenCallback) completeFullscreenCallback(callback)
            return
        }
        if (activityClosing || isFinishing || isDestroyed || !activityResumed ||
            !::rootContainer.isInitialized || !rootContainer.isAttachedToWindow || view.parent != null) {
            completeFullscreenCallback(callback)
            return
        }

        activeFullscreenView = view
        activeFullscreenCallback = callback
        savedSystemUiVisibility = window.decorView.systemUiVisibility
        try {
            rootContainer.addView(
                view,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
            webView.visibility = View.GONE
        } catch (failure: RuntimeException) {
            hideFullscreenCustomView(completeCallback = true)
            Log.e(MENU_LOG_TAG, "Could not show YouTube fullscreen content", failure)
        }
    }

    private fun hideFullscreenCustomView(completeCallback: Boolean) {
        val view = activeFullscreenView
        val callback = activeFullscreenCallback
        activeFullscreenView = null
        activeFullscreenCallback = null

        if (view != null && ::rootContainer.isInitialized && view.parent === rootContainer) {
            rootContainer.removeView(view)
        }
        if (::webView.isInitialized) webView.visibility = View.VISIBLE
        savedSystemUiVisibility?.let { window.decorView.systemUiVisibility = it }
        savedSystemUiVisibility = null

        if (completeCallback && callback != null) completeFullscreenCallback(callback)
    }

    private fun completeFullscreenCallback(callback: WebChromeClient.CustomViewCallback) {
        runCatching { fullscreenCallbackGate.completeOnce(callback) { callback.onCustomViewHidden() } }
            .onFailure { Log.w(MENU_LOG_TAG, "Fullscreen callback completion failed", it) }
    }

    companion object {
        private const val MENU_LOG_TAG = "NoScrollMenu"
        private const val USAGE_LOG_TAG = "NoScrollUsage"
        private const val USAGE_CHECKPOINT_INTERVAL_MS = 10_000L
        private const val DEFAULT_ACCOUNT = "default"
        private const val MENU_SWITCH = 1
        private const val MENU_STATUS = 2
    }
}

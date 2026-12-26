package app.noscroll

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.noscroll.shield.ShieldSettings
import app.noscroll.shield.StatusActivity
import app.noscroll.web.EngineInjector
import app.noscroll.web.PageCommitValidator
import app.noscroll.web.SessionCookieJar
import app.noscroll.web.UsageActivityCallbackGuard
import app.noscroll.web.WrappedWebViewClient
import app.noscroll.usage.DailyLimitDurationParts
import app.noscroll.usage.DailyLimitsActivity
import app.noscroll.usage.ServiceDailyLimitState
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
    private var nextDayCheckRunnable: Runnable? = null
    private var committedPageHost: String? = null
    private var accountReady = false
    private var loadedService: String? = null
    private var lockedService: String? = null
    private var webViewPausedForLock = false
    private var unlockInFlight = false
    private var dayChangeReceiverRegistered = false
    private lateinit var lockOverlay: ScrollView
    private lateinit var lockTitleView: TextView
    private lateinit var lockSummaryView: TextView
    private lateinit var lockErrorView: TextView
    private lateinit var lockUnlockButton: Button
    private lateinit var lockSwitchButton: Button
    private val dayChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!activityResumed || activityClosing || isDestroyed || !accountReady) return
            scheduleNextDayBoundaryCheck()
            checkAndApplyLimitState(currentService, loadIfMissing = true)
        }
    }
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
        lockOverlay = buildLockOverlay()
        rootContainer.addView(
            lockOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        setContentView(rootContainer)

        lifecycleScope.launch {
            cookieJar.switchTo(DEFAULT_ACCOUNT)
            accountReady = true
            if (!activityClosing && !isDestroyed) {
                checkAndApplyLimitState(currentService, loadIfMissing = true)
                if (activityResumed) scheduleNextDayBoundaryCheck()
            }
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
            menu.menu.add(0, MENU_SWITCH, 0, getString(R.string.switch_service_button, serviceLabel(otherService(currentService))))
            menu.menu.add(0, MENU_STATUS, 1, getString(R.string.status_button))
            menu.menu.add(0, MENU_DAILY_LIMITS, 2, getString(R.string.daily_limits_menu))
            menu.setOnDismissListener {
                if (activePopupMenu === menu) activePopupMenu = null
                popupMenuGate.onDismiss()
            }
            menu.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_SWITCH -> { switchService(otherService(currentService)); true }
                    MENU_STATUS -> { startActivity(Intent(this@MainActivity, StatusActivity::class.java)); true }
                    MENU_DAILY_LIMITS -> { startActivity(Intent(this@MainActivity, DailyLimitsActivity::class.java)); true }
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
        loadedService = null
        checkAndApplyLimitState(service, loadIfMissing = true)
    }

    private fun loadService(service: String) {
        menuLifecycleRevision += 1
        dismissActivePopupMenu()
        loadGeneration += 1
        pageReadyGeneration = -1L
        committedPageHost = null
        loadedService = service
        hideFullscreenCustomView(completeCallback = true)
        if (lockedService != null) hideLimitLockScreen()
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
            loadedService = null
            android.widget.Toast.makeText(
                this,
                getString(R.string.security_verification_failed),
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
            if (activityClosing || isDestroyed || lockedService == currentService || !PageCommitValidator.accepts(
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
        if (!activityResumed || lockedService == currentService || pageReadyGeneration != loadGeneration || !webViewIsVisible()) return false
        val currentHost = runCatching { Uri.parse(webView.url).host }.getOrNull()
        return ServiceUsageEligibility.canStart(
            serviceId = currentService,
            pageHost = currentHost,
            activityResumed = activityResumed,
            pageCommitted = ServiceUsageEligibility.hostMatches(currentService, committedPageHost),
            webViewVisible = webViewIsVisible(),
        ) && ServiceUsageEligibility.hostMatches(currentService, currentHost)
    }

    private fun checkAndApplyLimitState(service: String, loadIfMissing: Boolean) {
        if (!::usageController.isInitialized || activityClosing || isDestroyed) return
        val revision = usageRevision
        usageController.enqueueStateFor(service).whenComplete { state, failure ->
            runOnUiThread {
                if (!UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, revision, usageRevision)) return@runOnUiThread
                if (service != currentService) return@runOnUiThread
                if (failure != null) {
                    reportUsageFailure("read", failure)
                    if (loadIfMissing && loadedService != service && lockedService == null) {
                        loadService(service)
                    }
                    scheduleStartRetry(loadGeneration, revision)
                    return@runOnUiThread
                }
                if (state != null && state.isLocked) {
                    showLimitLockScreen(service, state)
                    return@runOnUiThread
                }
                if (lockedService != null) hideLimitLockScreen()
                if (loadIfMissing && loadedService != service) {
                    loadService(service)
                } else if (activityResumed) {
                    reevaluateUsageStart()
                }
            }
        }
    }

    private fun reevaluateUsageStart() {
        if (!canCountCurrentPage()) return
        val revision = usageRevision
        if (requestedStartRevision == revision || startedPageGeneration == loadGeneration) return
        requestedStartRevision = revision
        val pageGeneration = loadGeneration
        val service = currentService
        usageController.enqueueStartSessionWithState(service).whenComplete { result, failure ->
            if (failure == null && result?.started == true) {
                Log.i(USAGE_LOG_TAG, "START ${serviceLabel(service)}")
            }
            runOnUiThread {
                if (!UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, revision, usageRevision)) return@runOnUiThread
                if (pageGeneration != loadGeneration || service != currentService) return@runOnUiThread
                if (failure != null) {
                    if (requestedStartRevision == revision) requestedStartRevision = null
                    reportUsageFailure("start", failure)
                    scheduleStartRetry(pageGeneration, revision)
                    return@runOnUiThread
                }
                if (result == null) {
                    requestedStartRevision = null
                    return@runOnUiThread
                }
                requestedStartRevision = null
                if (result.state.isLocked) {
                    showLimitLockScreen(service, result.state)
                    return@runOnUiThread
                }
                if (revision != usageRevision || pageGeneration != loadGeneration || !canCountCurrentPage()) {
                    return@runOnUiThread
                }
                if (result.started) {
                    startedPageGeneration = pageGeneration
                    scheduleUsageCheckpoint(pageGeneration, revision, result.state)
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
        usageController.enqueueStopSession().whenComplete { state, failure ->
            if (failure == null && state != null) {
                Log.i(USAGE_LOG_TAG, "STOP ${serviceLabel(state.serviceId)}")
            }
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
            if (!UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, revision, usageRevision)) return@Runnable
            if (pageGeneration != loadGeneration || !activityResumed) return@Runnable
            if (lockedService == currentService || loadedService != currentService) {
                checkAndApplyLimitState(currentService, loadIfMissing = true)
            } else if (canCountCurrentPage()) {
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

    private fun scheduleNextDayBoundaryCheck() {
        removeNextDayBoundaryCheck()
        if (!::usageController.isInitialized || activityClosing || isDestroyed) return
        usageController.enqueueMillisUntilNextDayBoundary().whenComplete { delayMs, failure ->
            if (failure != null || delayMs == null) return@whenComplete
            runOnUiThread {
                if (!activityResumed || activityClosing || isDestroyed) return@runOnUiThread
                removeNextDayBoundaryCheck()
                val boundedDelay = (delayMs + DAY_BOUNDARY_BUFFER_MS).coerceIn(DAY_BOUNDARY_BUFFER_MS, MAX_DAY_BOUNDARY_DELAY_MS)
                val check = Runnable {
                    nextDayCheckRunnable = null
                    if (!activityResumed || activityClosing || isDestroyed || !accountReady) return@Runnable
                    checkAndApplyLimitState(currentService, loadIfMissing = true)
                    scheduleNextDayBoundaryCheck()
                }
                nextDayCheckRunnable = check
                usageHandler.postDelayed(check, boundedDelay)
            }
        }
    }

    private fun removeNextDayBoundaryCheck() {
        nextDayCheckRunnable?.let(usageHandler::removeCallbacks)
        nextDayCheckRunnable = null
    }

    private fun onWebViewVisibilityMayHaveChanged() {
        if (activityClosing || isDestroyed || lockedService == currentService) return
        if (canCountCurrentPage()) reevaluateUsageStart()
        else if (requestedStartRevision != null || startedPageGeneration != null) stopUsageSession()
    }

    private fun scheduleUsageCheckpoint(
        pageGeneration: Long,
        revision: Long,
        state: ServiceDailyLimitState? = null,
    ) {
        removeUsageCheckpoint()
        val delayMs = if (state != null && state.dailyLimitEnabled && !state.isUnlockedForCurrentDay) {
            (state.remainingLimitMilliseconds ?: 0L).coerceIn(MIN_CHECKPOINT_INTERVAL_MS, USAGE_CHECKPOINT_INTERVAL_MS)
        } else {
            USAGE_CHECKPOINT_INTERVAL_MS
        }
        val task = Runnable {
            if (pageGeneration != loadGeneration || revision != usageRevision || !canCountCurrentPage()) {
                if (startedPageGeneration != null) stopUsageSession()
                return@Runnable
            }
            usageController.enqueueCheckpoint().whenComplete { nextState, failure ->
                if (failure == null && nextState != null) {
                    Log.i(
                        USAGE_LOG_TAG,
                        "CHECKPOINT ${serviceLabel(nextState.serviceId)} used_today_ms=${nextState.usedMilliseconds}",
                    )
                }
                runOnUiThread {
                    if (!UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, revision, usageRevision)) return@runOnUiThread
                    if (pageGeneration != loadGeneration) return@runOnUiThread
                    if (failure != null) reportUsageFailure("checkpoint", failure)
                    if (pageGeneration != loadGeneration || revision != usageRevision || !canCountCurrentPage()) return@runOnUiThread
                    if (nextState?.isLocked == true) {
                        showLimitLockScreen(nextState.serviceId, nextState)
                    } else if (startedPageGeneration == pageGeneration) {
                        scheduleUsageCheckpoint(pageGeneration, revision, nextState)
                    }
                }
            }
        }
        checkpointRunnable = task
        usageHandler.postDelayed(task, delayMs)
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
                getString(R.string.daily_usage_save_error),
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onResume() {
        super.onResume()
        menuLifecycleRevision += 1
        activityResumed = true
        usageRevision += 1
        registerDayChangeReceiver()
        if (accountReady) {
            checkAndApplyLimitState(currentService, loadIfMissing = true)
            scheduleNextDayBoundaryCheck()
        }
    }

    private fun registerDayChangeReceiver() {
        if (dayChangeReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(this, dayChangeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        dayChangeReceiverRegistered = true
    }

    private fun unregisterDayChangeReceiver() {
        if (!dayChangeReceiverRegistered) return
        runCatching { unregisterReceiver(dayChangeReceiver) }
        dayChangeReceiverRegistered = false
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildLockOverlay(): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(48), dp(28), dp(36))
        }

        lockTitleView = TextView(this).apply {
            textSize = 24f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF202124.toInt())
        }
        content.addView(lockTitleView)

        content.addView(TextView(this).apply {
            text = getString(R.string.limit_lock_message)
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(0xFF5F6368.toInt())
            setPadding(0, dp(14), 0, dp(14))
        })

        lockSummaryView = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(0xFF3C4043.toInt())
            setPadding(0, 0, 0, dp(24))
        }
        content.addView(lockSummaryView)

        lockErrorView = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(0xFFB3261E.toInt())
            visibility = View.GONE
            setPadding(0, 0, 0, dp(12))
        }
        content.addView(lockErrorView)

        val buttonParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }

        lockUnlockButton = Button(this).apply {
            isAllCaps = false
            text = getString(R.string.limit_lock_unlock_button)
            setOnClickListener { unlockCurrentServiceForToday() }
        }
        content.addView(lockUnlockButton, buttonParams)

        lockSwitchButton = Button(this).apply {
            isAllCaps = false
            setOnClickListener { switchService(otherService(currentService)) }
        }
        content.addView(lockSwitchButton, LinearLayout.LayoutParams(buttonParams))

        content.addView(Button(this).apply {
            isAllCaps = false
            text = getString(R.string.limit_lock_open_limits)
            setOnClickListener { startActivity(Intent(this@MainActivity, DailyLimitsActivity::class.java)) }
        }, LinearLayout.LayoutParams(buttonParams))

        content.addView(Button(this).apply {
            isAllCaps = false
            text = getString(R.string.limit_lock_open_status)
            setOnClickListener { startActivity(Intent(this@MainActivity, StatusActivity::class.java)) }
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        return ScrollView(this).apply {
            isFillViewport = true
            isClickable = true
            isFocusable = true
            setBackgroundColor(0xFFF8F9FA.toInt())
            visibility = View.GONE
            addView(content, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL,
            ))
        }
    }

    private fun showLimitLockScreen(service: String, state: ServiceDailyLimitState) {
        if (!::lockOverlay.isInitialized) return
        if (startedPageGeneration != null || requestedStartRevision != null) {
            stopUsageSession()
        } else {
            removeUsageCheckpoint()
            removeStartRetry()
        }
        dismissActivePopupMenu()
        hideFullscreenCustomView(completeCallback = true)
        stopWebViewMediaPlayback()
        if (::webView.isInitialized) webView.visibility = View.INVISIBLE

        lockedService = service
        unlockInFlight = false
        lockUnlockButton.isEnabled = true
        lockErrorView.visibility = View.GONE
        lockTitleView.text = getString(R.string.limit_lock_title, serviceLabel(service))
        lockSummaryView.text = getString(
            R.string.limit_lock_usage_summary,
            formatDuration(state.usedMilliseconds / 1_000),
            formatDuration(state.dailyLimitSeconds),
        )
        lockSwitchButton.text = getString(
            R.string.limit_lock_switch_service,
            serviceLabel(otherService(service)),
        )
        lockOverlay.visibility = View.VISIBLE
        Log.i(USAGE_LOG_TAG, "LOCK ${serviceLabel(service)} used_today_ms=${state.usedMilliseconds}")
    }

    private fun hideLimitLockScreen() {
        lockedService = null
        unlockInFlight = false
        if (::lockOverlay.isInitialized) lockOverlay.visibility = View.GONE
        if (::webView.isInitialized) {
            if (webViewPausedForLock) {
                webView.onResume()
                webViewPausedForLock = false
            }
            webView.visibility = View.VISIBLE
        }
    }

    private fun stopWebViewMediaPlayback() {
        if (!::webView.isInitialized) return
        webView.stopLoading()
        runCatching {
            webView.evaluateJavascript(PAUSE_MEDIA_SCRIPT, null)
        }
        if (!webViewPausedForLock) {
            webView.onPause()
            webViewPausedForLock = true
        }
    }

    private fun unlockCurrentServiceForToday() {
        val service = lockedService ?: return
        if (unlockInFlight || service != currentService) return
        unlockInFlight = true
        lockUnlockButton.isEnabled = false
        lockErrorView.visibility = View.GONE
        val revision = usageRevision
        usageController.enqueueUnlockForCurrentDay(service).whenComplete { state, failure ->
            runOnUiThread {
                if (!UsageActivityCallbackGuard.accepts(activityClosing || isDestroyed, revision, usageRevision)) return@runOnUiThread
                if (service != currentService) return@runOnUiThread
                unlockInFlight = false
                if (failure != null || state == null) {
                    lockUnlockButton.isEnabled = true
                    lockErrorView.text = getString(R.string.limit_lock_unlock_error)
                    lockErrorView.visibility = View.VISIBLE
                    if (failure != null) Log.e(USAGE_LOG_TAG, "Unlock failed for $service", failure)
                    return@runOnUiThread
                }
                if (state.isLocked) {
                    showLimitLockScreen(service, state)
                    return@runOnUiThread
                }
                Log.i(USAGE_LOG_TAG, "UNLOCK_TODAY ${serviceLabel(service)} used_today_ms=${state.usedMilliseconds}")
                hideLimitLockScreen()
                if (loadedService != service) {
                    loadService(service)
                } else if (activityResumed) {
                    reevaluateUsageStart()
                }
            }
        }
    }

    private fun formatDuration(secondsValue: Long): String {
        val parts = DailyLimitDurationParts.fromSeconds(secondsValue)
        return when {
            parts.hours > 0 -> getString(R.string.daily_limit_hours_format, parts.hours, parts.minutes)
            parts.minutes > 0 -> getString(R.string.daily_limit_minutes_format, parts.minutes, parts.seconds)
            else -> getString(R.string.daily_limit_seconds_format, parts.seconds)
        }
    }

    private fun homeUrl(service: String) = when (service) {
        "youtube" -> "https://m.youtube.com/"
        else -> "https://www.instagram.com/"
    }

    override fun onPause() {
        menuLifecycleRevision += 1
        activityResumed = false
        removeNextDayBoundaryCheck()
        unregisterDayChangeReceiver()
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
        removeNextDayBoundaryCheck()
        unregisterDayChangeReceiver()
        dismissActivePopupMenu()
        hideFullscreenCustomView(completeCallback = true)
        stopUsageSession()
        usageHandler.removeCallbacksAndMessages(null)
        checkpointRunnable = null
        startRetryRunnable = null
        nextDayCheckRunnable = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeFullscreenView != null) hideFullscreenCustomView(completeCallback = true)
        else if (lockedService != null) super.onBackPressed()
        else if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    private fun showFullscreenCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (activeFullscreenView != null) {
            if (callback !== activeFullscreenCallback) completeFullscreenCallback(callback)
            return
        }
        if (activityClosing || isFinishing || isDestroyed || !activityResumed || lockedService != null ||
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
        private const val MIN_CHECKPOINT_INTERVAL_MS = 50L
        private const val DAY_BOUNDARY_BUFFER_MS = 250L
        private const val MAX_DAY_BOUNDARY_DELAY_MS = 6L * 60 * 60 * 1_000
        private const val PAUSE_MEDIA_SCRIPT =
            "(function(){try{document.querySelectorAll('video,audio').forEach(function(m){m.pause();});}catch(e){}})();"
        private const val DEFAULT_ACCOUNT = "default"
        private const val MENU_SWITCH = 1
        private const val MENU_STATUS = 2
        private const val MENU_DAILY_LIMITS = 3
    }
}

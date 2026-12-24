package app.noscroll.web

import android.content.Context
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import app.noscroll.BuildConfig
import org.json.JSONObject

object EngineInjector {

    private const val TAG = "NoScroll"
    private const val ENGINE_ASSET = "noscroll.js"

    fun install(
        context: Context,
        webView: WebView,
        wrapped: WrappedWebViewClient,
        service: String,
        onScaleChanged: (Float) -> Unit,
    ): Boolean {
        return try {
            val engine = context.assets.open(ENGINE_ASSET)
                .bufferedReader().use { it.readText() }

            val bundle = loadBundle(context, service)

            val config = JSONObject().apply {
                put("bundle", JSONObject(bundle))
                put("settings", JSONObject())
                put("telemetry", BuildConfig.DEBUG)
            }

            val bootstrap = """
                window.__NOSCROLL_CONFIG = $config;
                $engine
            """.trimIndent()

            webView.webViewClient = object : WebViewClient() {
                override fun onScaleChanged(
                    view: WebView?,
                    oldScale: Float,
                    newScale: Float,
                ) {
                    super.onScaleChanged(view, oldScale, newScale)
                    onScaleChanged(newScale)
                }

                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?,
                ) {
                    super.onPageStarted(view, url, favicon)
                    view?.evaluateJavascript(bootstrap, null)
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?,
                ) = wrapped.shouldInterceptRequest(view, request)

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?,
                ) = wrapped.shouldOverrideUrlLoading(view, request)
            }

            true
        } catch (error: Exception) {
            Log.e(TAG, "Engine installation rejected for $service", error)
            false
        }
    }

    private fun loadBundle(context: Context, service: String): String {
        require(service == "instagram" || service == "youtube") {
            "Unsupported service"
        }

        val cached = context.cacheDir.resolve("noscroll-rules/$service.json")

        if (cached.exists()) {
            val cachedBundle = runCatching { cached.readText() }.getOrNull()

            if (cachedBundle != null &&
                RuleBundleVerifier.verify(context, cachedBundle)
            ) {
                return cachedBundle
            }

            Log.w(TAG, "Invalid cached rules for $service; using bundled rules")
            cached.delete()
        }

        val bundled = context.assets.open("rules/$service.json")
            .bufferedReader().use { it.readText() }

        check(RuleBundleVerifier.verify(context, bundled)) {
            "Bundled rules failed signature verification for $service"
        }

        return bundled
    }

    class Bridge(private val onOpenMenu: (Float, Float) -> Unit) {
        @JavascriptInterface
        fun postMessage(json: String) {
            runCatching {
                val msg = JSONObject(json)
                when (msg.optString("type")) {
                    "open-menu" -> {
                        val x = msg.optDouble("x", Double.NaN)
                        val y = msg.optDouble("y", Double.NaN)
                        if (x.isFinite() && y.isFinite()) {
                            onOpenMenu(x.toFloat(), y.toFloat())
                        }
                    }
                    "probe" -> RuleHealth.report(
                        msg.optString("ruleId"),
                        msg.optInt("expected"),
                        msg.optInt("actual"),
                    )
                    else -> Unit
                }
            }
        }
    }
}

object RuleHealth {
    private val stale = mutableSetOf<String>()

    fun report(ruleId: String, expected: Int, actual: Int) {
        if (expected > 0 && actual == 0) stale += ruleId
    }

    fun staleRules(): Set<String> = stale.toSet()
}

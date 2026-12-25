package app.noscroll.usage

import android.content.Context

/** Lazily creates one process-lifetime value, safe across Activity recreation. */
internal class SingleInstanceOwner<T>(private val factory: () -> T) {
    @Volatile private var value: T? = null

    fun get(): T = value ?: synchronized(this) {
        value ?: factory().also { value = it }
    }
}

/** The one Store/Controller pair for this app process. */
internal object ServiceUsageRuntime {
    @Volatile private var controllerOwner: SingleInstanceOwner<ServiceUsageController>? = null

    fun controller(context: Context): ServiceUsageController {
        var current = controllerOwner
        if (current == null) {
            synchronized(this) {
                current = controllerOwner
                if (current == null) {
                    val appContext = context.applicationContext
                    current = SingleInstanceOwner {
                        ServiceUsageController(ServiceUsageStore(appContext))
                    }.also { controllerOwner = it }
                }
            }
        }
        return checkNotNull(current).get()
    }
}

/** Shared readiness predicate so Activity lifecycle edges can be tested without WebView. */
internal object ServiceUsageEligibility {
    fun canStart(
        serviceId: String,
        pageHost: String?,
        activityResumed: Boolean,
        pageCommitted: Boolean,
        webViewVisible: Boolean,
    ): Boolean = activityResumed && pageCommitted && webViewVisible && hostMatches(serviceId, pageHost)

    fun hostMatches(serviceId: String, hostValue: String?): Boolean {
        val host = hostValue?.lowercase()?.trimEnd('.') ?: return false
        val domain = when (serviceId) {
            ServiceUsageStore.INSTAGRAM -> "instagram.com"
            ServiceUsageStore.YOUTUBE -> "youtube.com"
            else -> return false
        }
        return host == domain || host.endsWith(".$domain")
    }
}

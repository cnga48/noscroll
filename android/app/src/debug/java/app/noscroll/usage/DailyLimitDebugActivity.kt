package app.noscroll.usage

import android.app.Activity
import android.os.Bundle
import android.util.Log
import app.noscroll.BuildConfig

/** Explicit, debug-only entry point for configuring or clearing local usage test data. */
class DailyLimitDebugActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.DEBUG) {
            finish()
            return
        }

        when (intent.getStringExtra(EXTRA_ACTION)) {
            ACTION_CONFIGURE -> configureService(intent.getStringExtra(EXTRA_SERVICE))
            ACTION_CLEAR -> clearUsageData()
            else -> finish()
        }
    }

    private fun configureService(serviceId: String?) {
        if (serviceId != ServiceUsageStore.INSTAGRAM && serviceId != ServiceUsageStore.YOUTUBE) {
            Log.e(TEST_LOG_TAG, "Invalid daily usage test service; expected instagram or youtube")
            finish()
            return
        }

        ServiceUsageRuntime.controller(applicationContext)
            .enqueueConfigureLimit(serviceId, enabled = true, limitSeconds = TEST_LIMIT_SECONDS)
            .whenComplete { _, failure ->
                runOnUiThread {
                    if (failure != null) {
                        Log.e(TEST_LOG_TAG, "Could not configure daily usage test limit", failure)
                    } else {
                        Log.i(TEST_LOG_TAG, "Configured ${serviceLabel(serviceId)} daily usage test limit: ${TEST_LIMIT_SECONDS}s")
                    }
                    finish()
                }
            }
    }

    private fun clearUsageData() {
        val controller = ServiceUsageRuntime.controller(applicationContext)
        controller.enqueueClearDailyUsage().whenComplete { _, clearFailure ->
            if (clearFailure != null) {
                runOnUiThread {
                    Log.e(TEST_LOG_TAG, "Could not safely clear daily usage test data", clearFailure)
                    finish()
                }
            }
            else {
                runOnUiThread {
                    Log.i(TEST_LOG_TAG, "Cleared daily usage test data")
                    finish()
                }
            }
        }
    }

    private fun serviceLabel(serviceId: String): String =
        if (serviceId == ServiceUsageStore.YOUTUBE) "YouTube" else "Instagram"

    private companion object {
        const val EXTRA_ACTION = "noscroll.debug.daily_usage.action"
        const val EXTRA_SERVICE = "noscroll.debug.daily_usage.service"
        const val ACTION_CONFIGURE = "configure"
        const val ACTION_CLEAR = "clear"
        const val TEST_LIMIT_SECONDS = 1_800L
        const val TEST_LOG_TAG = "NoScrollUsageTest"
    }
}

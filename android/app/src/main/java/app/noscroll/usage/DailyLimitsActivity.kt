package app.noscroll.usage

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import app.noscroll.R

/** Rejects stale per-service requests and all callbacks after Activity teardown. */
internal class DailyLimitUiRequestGate {
    private val revisions = mutableMapOf<String, Long>()
    private var destroyed = false

    @Synchronized
    fun begin(serviceId: String): Long {
        val next = (revisions[serviceId] ?: 0L) + 1L
        revisions[serviceId] = next
        return next
    }

    @Synchronized
    fun accepts(serviceId: String, revision: Long): Boolean =
        !destroyed && revisions[serviceId] == revision

    @Synchronized
    fun destroy() {
        destroyed = true
        revisions.clear()
    }
}

internal data class DailyLimitDurationParts(val hours: Long, val minutes: Long, val seconds: Long) {
    companion object {
        fun fromSeconds(value: Long): DailyLimitDurationParts {
            val seconds = value.coerceAtLeast(0)
            return DailyLimitDurationParts(
                hours = seconds / 3_600,
                minutes = (seconds % 3_600) / 60,
                seconds = seconds % 60,
            )
        }
    }
}

class DailyLimitsActivity : Activity() {
    private data class ServicePanel(
        val serviceId: String,
        val toggle: Switch,
        val durationButton: Button,
        val used: TextView,
        val remaining: TextView,
        val detail: TextView,
        val error: TextView,
        var state: ServiceDailyLimitState? = null,
        var busy: Boolean = false,
        var binding: Boolean = false,
    )

    private val requestGate = DailyLimitUiRequestGate()
    private val uiHandler = Handler(Looper.getMainLooper())
    private var nextDayRefreshRunnable: Runnable? = null
    private lateinit var controller: ServiceUsageController
    private lateinit var root: LinearLayout
    private val panels = linkedMapOf<String, ServicePanel>()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = ServiceUsageRuntime.controller(applicationContext)
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
        scheduleNextDayRefresh()
    }

    override fun onPause() {
        removeNextDayRefresh()
        super.onPause()
    }

    override fun onDestroy() {
        removeNextDayRefresh()
        requestGate.destroy()
        super.onDestroy()
    }

    private fun buildScreen() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(24))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "‹"
            textSize = 38f
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.daily_limit_back)
            setTextColor(0xFF202124.toInt())
            setPadding(0, 0, dp(20), dp(4))
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(52)))
        header.addView(TextView(this).apply {
            text = getString(R.string.daily_limits_title)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF202124.toInt())
        })
        root.addView(header)

        root.addView(TextView(this).apply {
            text = getString(R.string.daily_limits_intro)
            textSize = 14f
            setTextColor(0xFF5F6368.toInt())
            setPadding(0, dp(8), 0, dp(16))
        })

        addServicePanel(ServiceUsageStore.INSTAGRAM, getString(R.string.status_service_instagram))
        addServicePanel(ServiceUsageStore.YOUTUBE, getString(R.string.status_service_youtube))

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        })
    }

    private fun addServicePanel(serviceId: String, label: String) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(0xFFFFFFFF.toInt())
                setStroke(dp(1), 0xFFE0E3E7.toInt())
            }
        }
        val cardParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(14) }

        card.addView(TextView(this).apply {
            text = label
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF202124.toInt())
        })

        val toggle = Switch(this).apply {
            text = getString(R.string.daily_limit_switch)
            isEnabled = false
            setPadding(0, dp(8), 0, dp(8))
        }
        card.addView(toggle)

        val durationButton = Button(this).apply {
            isAllCaps = false
            isEnabled = false
            text = getString(R.string.daily_limit_loading)
        }
        card.addView(durationButton)

        val used = addPanelText(card)
        val remaining = addPanelText(card)
        val detail = addPanelText(card).apply { setTextColor(0xFF5F6368.toInt()) }
        val error = addPanelText(card).apply {
            setTextColor(0xFFB3261E.toInt())
            visibility = View.GONE
        }

        val panel = ServicePanel(serviceId, toggle, durationButton, used, remaining, detail, error)
        panels[serviceId] = panel
        root.addView(card, cardParams)

        toggle.setOnCheckedChangeListener { _: CompoundButton, enabled ->
            if (panel.binding || panel.busy) return@setOnCheckedChangeListener
            val state = panel.state
            if (state == null) {
                renderToggle(panel, false)
                return@setOnCheckedChangeListener
            }
            if (enabled && state.dailyLimitSeconds == 0L) {
                renderToggle(panel, false)
                showDurationPicker(panel, enableAfterSave = true)
            } else {
                configure(panel, enabled, state.dailyLimitSeconds)
            }
        }
        durationButton.setOnClickListener { showDurationPicker(panel, enableAfterSave = false) }
    }

    private fun addPanelText(parent: LinearLayout) = TextView(this).apply {
        textSize = 14f
        setTextColor(0xFF202124.toInt())
        setPadding(0, dp(6), 0, 0)
        parent.addView(this)
    }

    private fun refreshAll() {
        panels.keys.forEach(::refreshService)
    }

    private fun scheduleNextDayRefresh() {
        removeNextDayRefresh()
        controller.enqueueMillisUntilNextDayBoundary().whenComplete { delayMs, failure ->
            if (failure != null || delayMs == null) return@whenComplete
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                removeNextDayRefresh()
                val boundedDelay = (delayMs + 250L).coerceIn(250L, MAX_BOUNDARY_DELAY_MS)
                val task = Runnable {
                    nextDayRefreshRunnable = null
                    if (isFinishing || isDestroyed) return@Runnable
                    refreshAll()
                    scheduleNextDayRefresh()
                }
                nextDayRefreshRunnable = task
                uiHandler.postDelayed(task, boundedDelay)
            }
        }
    }

    private fun removeNextDayRefresh() {
        nextDayRefreshRunnable?.let(uiHandler::removeCallbacks)
        nextDayRefreshRunnable = null
    }

    private fun refreshService(serviceId: String) {
        val panel = panels[serviceId] ?: return
        val revision = requestGate.begin(serviceId)
        panel.error.visibility = View.GONE
        try {
            controller.enqueueStateFor(serviceId).whenComplete { state, failure ->
                runOnUiThread {
                    if (!acceptCallback(serviceId, revision)) return@runOnUiThread
                    if (failure != null) {
                        panel.busy = false
                        panel.toggle.isEnabled = panel.state != null
                        panel.durationButton.isEnabled = panel.state != null
                        showFailure(panel, "read", R.string.daily_limit_read_error, failure)
                    }
                    else if (state != null) render(panel, state)
                }
            }
        } catch (failure: RuntimeException) {
            if (acceptCallback(serviceId, revision)) {
                showFailure(panel, "read", R.string.daily_limit_read_error, failure)
            }
        }
    }

    private fun configure(panel: ServicePanel, enabled: Boolean, limitSeconds: Long) {
        val revision = requestGate.begin(panel.serviceId)
        panel.busy = true
        renderToggle(panel, panel.state?.dailyLimitEnabled == true)
        panel.toggle.isEnabled = false
        panel.durationButton.isEnabled = false
        panel.error.visibility = View.GONE
        try {
            controller.enqueueConfigureLimit(panel.serviceId, enabled, limitSeconds)
                .whenComplete { state, failure ->
                    runOnUiThread {
                        if (!acceptCallback(panel.serviceId, revision)) return@runOnUiThread
                        panel.busy = false
                        if (failure != null) {
                            panel.state?.let { render(panel, it) }
                            showFailure(panel, "configure", R.string.daily_limit_save_error, failure)
                        } else if (state != null) {
                            render(panel, state)
                        }
                    }
                }
        } catch (failure: RuntimeException) {
            if (acceptCallback(panel.serviceId, revision)) {
                panel.busy = false
                panel.state?.let { render(panel, it) }
                showFailure(panel, "configure", R.string.daily_limit_save_error, failure)
            }
        }
    }

    private fun showDurationPicker(panel: ServicePanel, enableAfterSave: Boolean) {
        val state = panel.state ?: return
        val picker = NumberPicker(this).apply {
            minValue = 1
            maxValue = 1_440
            value = if (state.dailyLimitSeconds > 0) {
                ((state.dailyLimitSeconds + 59) / 60).coerceIn(1, 1_440).toInt()
            } else {
                30
            }
            wrapSelectorWheel = false
            contentDescription = getString(R.string.daily_limit_minutes_label)
        }
        val pickerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@DailyLimitsActivity).apply {
                text = getString(R.string.daily_limit_minutes_label)
                textSize = 14f
                setPadding(0, 0, 0, dp(4))
            })
            addView(picker, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.daily_limit_choose_duration)
            .setView(pickerContainer)
            .setNegativeButton(R.string.daily_limit_cancel, null)
            .setPositiveButton(R.string.daily_limit_save) { _, _ ->
                val enabled = enableAfterSave || state.dailyLimitEnabled
                configure(panel, enabled, picker.value * 60L)
            }
            .show()
    }

    private fun render(panel: ServicePanel, state: ServiceDailyLimitState) {
        panel.state = state
        panel.busy = false
        renderToggle(panel, state.dailyLimitEnabled)
        panel.toggle.isEnabled = true
        panel.durationButton.isEnabled = true
        panel.durationButton.text = getString(
            R.string.daily_limit_duration,
            formatSeconds(state.dailyLimitSeconds),
        )
        panel.used.text = getString(R.string.daily_limit_used, formatMilliseconds(state.usedMilliseconds))
        panel.remaining.text = if (state.dailyLimitEnabled) {
            getString(
                R.string.daily_limit_remaining,
                formatMilliseconds(state.remainingLimitMilliseconds ?: 0L),
            )
        } else {
            getString(R.string.daily_limit_remaining_off)
        }
        panel.detail.text = getString(
            when {
                state.isLocked -> R.string.daily_limit_locked_detail
                state.isLimitReached && state.isUnlockedForCurrentDay -> R.string.daily_limit_unlocked_detail
                state.dailyLimitEnabled -> R.string.daily_limit_on_detail
                else -> R.string.daily_limit_off_detail
            },
        )
        panel.error.visibility = View.GONE
    }

    private fun renderToggle(panel: ServicePanel, checked: Boolean) {
        panel.binding = true
        panel.toggle.isChecked = checked
        panel.binding = false
    }

    private fun showFailure(panel: ServicePanel, operation: String, messageId: Int, failure: Throwable) {
        Log.e(TAG, "Daily limit $operation failed for ${panel.serviceId}", failure)
        panel.error.text = getString(messageId)
        panel.error.visibility = View.VISIBLE
    }

    private fun acceptCallback(serviceId: String, revision: Long): Boolean =
        !isFinishing && !isDestroyed && requestGate.accepts(serviceId, revision)

    private fun formatMilliseconds(milliseconds: Long): String = formatSeconds(milliseconds.coerceAtLeast(0) / 1_000)

    private fun formatSeconds(secondsValue: Long): String {
        val parts = DailyLimitDurationParts.fromSeconds(secondsValue)
        return if (parts.hours > 0) {
            getString(R.string.daily_limit_hours_format, parts.hours, parts.minutes)
        } else if (parts.minutes > 0) {
            getString(R.string.daily_limit_minutes_format, parts.minutes, parts.seconds)
        } else {
            getString(R.string.daily_limit_seconds_format, parts.seconds)
        }
    }

    companion object {
        private const val TAG = "NoScrollUsage"
        private const val MAX_BOUNDARY_DELAY_MS = 6L * 60 * 60 * 1_000
    }
}

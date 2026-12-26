package app.noscroll.shield

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import app.noscroll.R
import app.noscroll.web.RuleHealth

class StatusActivity : Activity() {

    private lateinit var settings: ShieldSettings
    private lateinit var bannerText: TextView
    private lateinit var bannerDetail: TextView
    private lateinit var openSettingsButton: Button
    private lateinit var ruleWarning: TextView

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = ShieldSettings(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val backButton = TextView(this).apply {
            text = "‹"
            textSize = 38f
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.daily_limit_back)
            setTextColor(0xFF202124.toInt())
            setPadding(0, 0, dp(20), dp(4))
            setOnClickListener { finish() }
        }
        header.addView(backButton, LinearLayout.LayoutParams(
            dp(48), dp(52),
        ))

        header.addView(TextView(this).apply {
            text = getString(R.string.status_title)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(header)

        bannerText = TextView(this).apply {
            textSize = 17f
            setPadding(0, dp(24), 0, dp(8))
        }
        root.addView(bannerText)

        bannerDetail = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, dp(20))
        }
        root.addView(bannerDetail)

        openSettingsButton = Button(this).apply {
            text = getString(R.string.status_open_settings)
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        root.addView(openSettingsButton)

        root.addView(TextView(this).apply {
            text = getString(R.string.status_shielded_apps)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(32), 0, dp(12))
        })

        root.addView(serviceRow("com.instagram.android", getString(R.string.status_service_instagram)))
        root.addView(serviceRow("com.google.android.youtube", getString(R.string.status_service_youtube)))

        ruleWarning = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(24), 0, 0)
            visibility = View.GONE
        }
        root.addView(ruleWarning)

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val enabled = AccessibilityStatus.isForegroundMonitorEnabled(this)
        if (enabled) {
            bannerText.text = getString(R.string.status_enabled)
            bannerText.setTextColor(0xFF1B8A3F.toInt())
            bannerDetail.text = ""
            openSettingsButton.visibility = View.GONE
        } else {
            bannerText.text = getString(R.string.status_disabled)
            bannerText.setTextColor(0xFFB3261E.toInt())
            bannerDetail.text = getString(R.string.status_disabled_detail)
            openSettingsButton.visibility = View.VISIBLE
        }

        val stale = RuleHealth.staleRules()
        if (stale.isEmpty()) {
            ruleWarning.visibility = View.GONE
        } else {
            ruleWarning.visibility = View.VISIBLE
            ruleWarning.text = getString(R.string.status_rule_warning, stale.joinToString(", "))
        }
    }

    private fun serviceRow(pkg: String, label: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        row.addView(
            TextView(this).apply { text = label; textSize = 16f },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(Switch(this).apply {
            isChecked = settings.isShielded(pkg)
            setOnCheckedChangeListener { _: CompoundButton, checked: Boolean ->
                val current = settings.shieldedPackages().toMutableSet()
                if (checked) current += pkg else current -= pkg
                settings.setShielded(current)
            }
        })
        return row
    }
}

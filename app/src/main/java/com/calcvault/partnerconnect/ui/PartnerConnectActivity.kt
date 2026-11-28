package com.calcvault.partnerconnect.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.calcvault.emotional.themes.ThemeApplicator
import com.calcvault.partnerconnect.core.AvailabilityStatus
import com.calcvault.partnerconnect.security.PartnerConnectManager
import com.calcvault.ui.common.GlassUi

/**
 * PartnerConnectActivity
 *
 * Hub of CalcVault Partner Connect ("Our Space"): trusted partner status,
 * availability sharing and navigation to every Partner Connect module.
 */
class PartnerConnectActivity : AppCompatActivity() {

    private lateinit var manager: PartnerConnectManager
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        manager = PartnerConnectManager.getInstance(this)
        buildUI()
        ThemeApplicator.applyActive(this)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun buildUI() {
        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 64, 40, 96)
        }
        scroll.addView(layout)
        setContentView(scroll)

        layout.addView(TextView(this).apply {
            text = "Partner Connect"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })

        layout.addView(TextView(this).apply {
            text = "Understand each other. Be there for each other."
            textSize = 14f
            setTextColor(Color.parseColor("#B0BEC5"))
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 24)
        })

        statusText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#C5E1A5"))
            setPadding(24, 16, 24, 16)
        }
        layout.addView(statusText)

        layout.addView(sectionTitle("Availability"))
        val availabilityRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        AvailabilityStatus.values().take(3).forEach { status ->
            availabilityRow.addView(
                smallButton(status.label.substringBefore(" ").ifEmpty { status.name }) {
                    manager.moments.setAvailability(status)
                    refreshStatus()
                    Toast.makeText(this, "Availability: ${status.label}", Toast.LENGTH_SHORT).show()
                }
            )
        }
        layout.addView(availabilityRow)
        val availabilityRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        AvailabilityStatus.values().drop(3).forEach { status ->
            availabilityRow2.addView(
                smallButton(status.label.substringBefore(" ").ifEmpty { status.name }) {
                    manager.moments.setAvailability(status)
                    refreshStatus()
                    Toast.makeText(this, "Availability: ${status.label}", Toast.LENGTH_SHORT).show()
                }
            )
        }
        layout.addView(availabilityRow2)

        layout.addView(sectionTitle("Our Space"))
        layout.addView(navButton("🔗  Trusted partner & pairing", "#4DD0E1") {
            startActivity(Intent(this, PartnerPairingActivity::class.java))
        })
        layout.addView(navButton("📖  Daily Moments & Shared Journal", "#81C784") {
            startActivity(Intent(this, SharedMomentsActivity::class.java))
        })
        layout.addView(navButton("🤝  Live Assistance & Emergency", "#FFB74D") {
            startActivity(Intent(this, LiveAssistanceActivity::class.java))
        })
        layout.addView(navButton("🛡️  Security Command Center", "#E57373") {
            startActivity(Intent(this, SecurityCenterActivity::class.java))
        })

        layout.addView(sectionTitle("Quick help"))
        layout.addView(navButton("🚨  Emergency assistance", "#D32F2F") {
            startActivity(
                Intent(this, LiveAssistanceActivity::class.java).putExtra(
                    LiveAssistanceActivity.EXTRA_OPEN_EMERGENCY,
                    true
                )
            )
        })
    }

    private fun refreshStatus() {
        val devices = manager.devices.active()
        val availability = manager.moments.availability()
        val sessionCount = manager.sessions.activeSessions().size
        val lines = mutableListOf<String>()
        lines.add(
            if (devices.isEmpty()) {
                "No trusted partner paired yet. Pair a device to begin."
            } else {
                "Trusted partner: ${devices.joinToString { it.displayName }}"
            }
        )
        availability?.let { lines.add("Your availability: ${it.first.label}") }
        if (sessionCount > 0) lines.add("Active live sessions: $sessionCount")
        if (manager.isSuspended()) lines.add("⚠️ Partner Connect is suspended (Security Center)")
        statusText.text = lines.joinToString("\n")
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 17f
        setTextColor(Color.parseColor("#90CAF9"))
        setPadding(0, 28, 0, 10)
    }

    private fun navButton(label: String, accent: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            setBackgroundColor(Color.parseColor(accent))
            setTextColor(Color.WHITE)
            setPadding(24, 18, 24, 18)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.setMargins(0, 10, 0, 10)
            layoutParams = params
            setOnClickListener { onClick() }
        }

    private fun smallButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setOnClickListener { onClick() }
            GlassUi.styleButton(this)
        }
}

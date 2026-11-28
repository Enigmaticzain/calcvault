package com.calcvault.partnerconnect.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.calcvault.emotional.themes.ThemeApplicator
import com.calcvault.partnerconnect.core.AuditSource
import com.calcvault.partnerconnect.core.DeviceTrustState
import com.calcvault.partnerconnect.core.SensitiveCapability
import com.calcvault.partnerconnect.security.PartnerConnectManager

/**
 * SecurityCenterActivity
 *
 * Android surface of the CalcVault Security Command Center: access ledger,
 * live security state, alerts and emergency controls. The full desktop
 * investigation interface lives in the CalcVault Companion app (scc.html).
 */
class SecurityCenterActivity : AppCompatActivity() {

    private lateinit var manager: PartnerConnectManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        manager = PartnerConnectManager.getInstance(this)
        ThemeApplicator.applyActive(this)
        refresh()
    }

    /** Rebuilds the whole screen from current state. */
    private fun refresh() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 56, 40, 96)
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(header("Security Command Center"))
        root.addView(button("🔄  Refresh", "#90A4AE") { refresh() })
        root.addView(button("📤  Export audit ledger", "#4DD0E1") { exportLedger() })

        root.addView(header("Emergency controls"))
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(button("⏹ End all sessions", "#EF9A9A") {
            manager.terminateAllSessions()
            toast("All sessions terminated")
            refresh()
        })
        controls.addView(button("⏸ Suspend", "#FFCC80") {
            manager.suspendPartnerConnect()
            toast("Partner Connect suspended")
            refresh()
        })
        root.addView(controls)

        val controls2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls2.addView(button("🎙 Disable mic", "#F48FB1") {
            manager.setCapabilityGloballyEnabled(SensitiveCapability.MICROPHONE, false)
            toast("Microphone disabled")
            refresh()
        })
        controls2.addView(button("📹 Disable camera", "#F48FB1") {
            manager.setCapabilityGloballyEnabled(SensitiveCapability.CAMERA, false)
            toast("Camera disabled")
            refresh()
        })
        root.addView(controls2)

        val controls3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls3.addView(button("🖥 Disable screen share", "#F48FB1") {
            manager.setCapabilityGloballyEnabled(SensitiveCapability.SCREEN_SHARE, false)
            toast("Screen sharing disabled")
            refresh()
        })
        controls3.addView(button("🖱 Disable remote input", "#F48FB1") {
            manager.setCapabilityGloballyEnabled(SensitiveCapability.REMOTE_INPUT, false)
            toast("Remote input disabled")
            refresh()
        })
        root.addView(controls3)

        root.addView(button("▶️  Resume Partner Connect & capabilities", "#A5D6A7") {
            manager.resumePartnerConnect()
            SensitiveCapability.values().forEach {
                manager.setCapabilityGloballyEnabled(it, true)
            }
            toast("Partner Connect resumed")
            refresh()
        })

        root.addView(header("Trusted devices"))
        val devices = manager.devices.list()
        if (devices.isEmpty()) {
            root.addView(text("No devices paired."))
        }
        devices.forEach { device ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(
                TextView(this).apply {
                    text = "${device.displayName} [${device.state.name}] epoch=${device.trustEpoch}"
                    textSize = 13f
                    setTextColor(Color.parseColor("#CFD8DC"))
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (device.state == DeviceTrustState.ACTIVE) {
                row.addView(button("Revoke", "#E57373") {
                    AlertDialog.Builder(this)
                        .setTitle("Revoke device?")
                        .setMessage(
                            "Sessions end immediately. This device cannot re-pair without your explicit approval."
                        )
                        .setPositiveButton("Revoke") { _, _ ->
                            manager.revokeDevice(device.deviceId)
                            refresh()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                })
            }
            root.addView(row)
        }

        // Ledger integrity
        val report = manager.ledger.verify()
        root.addView(header("Audit ledger"))
        root.addView(
            card(
                "Ledger integrity",
                if (report.ok) {
                    "Verified - ${report.eventCount} events, chain intact."
                } else {
                    "PROBLEM: ${report.reason} (first broken seq: ${report.firstBrokenSeq})"
                },
                if (report.ok) Color.parseColor("#A5D6A7") else Color.parseColor("#EF9A9A")
            )
        )

        val alerts = manager.securityAlerts()
        if (alerts.isNotEmpty()) {
            root.addView(subHeader("Security alerts"))
            alerts.take(10).forEach { alert ->
                root.addView(card(alert.title, "${alert.message}\n-> ${alert.actionHint}"))
            }
        }

        val sessions = manager.sessions.activeSessions()
        root.addView(subHeader("Active sessions (${sessions.size})"))
        if (sessions.isEmpty()) {
            root.addView(text("No active sessions."))
        }
        sessions.forEach { session ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(
                TextView(this).apply {
                    text = "Session ${session.sessionId.take(8)}... device=${session.deviceId}"
                    textSize = 13f
                    setTextColor(Color.parseColor("#CFD8DC"))
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(button("Terminate", "#E57373") {
                manager.terminateSession(session.sessionId)
                refresh()
            })
            root.addView(row)
        }

        root.addView(subHeader("Recent access events"))
        manager.recentAuditEvents(40).reversed().forEach { event ->
            val provenance = when (event.source) {
                AuditSource.VERIFIED -> "[verified]"
                AuditSource.CLIENT_REPORTED -> "[client-reported]"
                AuditSource.UNVERIFIED -> "[UNVERIFIED]"
            }
            val capability = event.capability?.let { " ${it.label}" } ?: ""
            val phase = event.phase?.let { " ${it.name}" } ?: ""
            root.addView(
                card(
                    "$provenance ${event.type.label}$capability$phase",
                    "seq=${event.seq} · session=${event.sessionId.ifEmpty { "-" }} · " +
                        "actor=${event.actorDeviceId.take(12)}" +
                        (if (event.detail.isNotEmpty()) "\n${event.detail}" else "")
                )
            )
        }
    }

    private fun exportLedger() {
        val export = manager.ledger.exportJson()
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("calcvault-audit-export", export))
        toast("Audit export copied to clipboard (${export.length} chars)")
    }

    private fun card(titleLine: String, body: String, titleColor: Int = Color.parseColor("#80CBC4")): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#22334455"))
            setPadding(24, 16, 24, 16)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.setMargins(0, 8, 0, 8)
            layoutParams = params
        }
        card.addView(TextView(this).apply {
            text = titleLine
            textSize = 13f
            setTextColor(titleColor)
        })
        card.addView(TextView(this).apply {
            text = body
            textSize = 13f
            setTextColor(Color.parseColor("#ECEFF1"))
        })
        return card
    }

    private fun header(t: String) = TextView(this).apply {
        text = t
        textSize = 20f
        setTextColor(Color.WHITE)
        setPadding(0, 28, 0, 10)
    }

    private fun subHeader(t: String) = TextView(this).apply {
        text = t
        textSize = 16f
        setTextColor(Color.parseColor("#90CAF9"))
        setPadding(0, 22, 0, 6)
    }

    private fun text(t: String) = TextView(this).apply {
        text = t
        textSize = 14f
        setTextColor(Color.parseColor("#B0BEC5"))
    }

    private fun button(label: String, accent: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setBackgroundColor(Color.parseColor(accent))
            setTextColor(Color.WHITE)
            setPadding(18, 12, 18, 12)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.setMargins(4, 6, 4, 6)
            layoutParams = params
            setOnClickListener { onClick() }
        }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}

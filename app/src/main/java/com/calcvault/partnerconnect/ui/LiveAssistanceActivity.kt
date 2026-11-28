package com.calcvault.partnerconnect.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.calcvault.emotional.themes.ThemeApplicator
import com.calcvault.partnerconnect.core.LiveSessionType
import com.calcvault.partnerconnect.core.SensitiveCapability
import com.calcvault.partnerconnect.core.SessionEndReason
import com.calcvault.partnerconnect.security.PartnerAssistAccessibilityService
import com.calcvault.partnerconnect.security.PartnerConnectManager
import com.calcvault.ui.call.CallActivity
import com.calcvault.ui.settings.ScreenShareActivity

/**
 * LiveAssistanceActivity
 *
 * Live partner assistance: two-way voice/video (existing CallActivity),
 * screen sharing (existing ScreenShareActivity + MediaProjection consent),
 * permitted remote assistance (explicit accessibility activation) and the
 * emergency support flow.
 *
 * Every capability is requested per session with a clear explanation and is
 * tracked through the permission lifecycle (granted ≠ active). Nothing runs
 * in the background; each session is visible and immediately revocable.
 */
class LiveAssistanceActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_EMERGENCY = "open_emergency"
    }

    private lateinit var manager: PartnerConnectManager
    private lateinit var statusText: TextView
    private var activeSessionId: String = ""
    private var activeSessionType: LiveSessionType? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        manager = PartnerConnectManager.getInstance(this)
        buildUI()
        ThemeApplicator.applyActive(this)
        if (intent.getBooleanExtra(EXTRA_OPEN_EMERGENCY, false)) {
            showEmergencyDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        endActiveSession(SessionEndReason.APP_TERMINATED)
        super.onDestroy()
    }

    private fun buildUI() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 56, 40, 96)
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(header("Live Assistance"))
        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#C5E1A5"))
            setPadding(0, 8, 0, 16)
        }
        root.addView(statusText)

        root.addView(button("🎙  Start voice conversation", "#4DD0E1") {
            confirmAndStart(
                capability = SensitiveCapability.MICROPHONE,
                explanation = "Your microphone will be active during the call only. " +
                    "It stops the moment the call ends and is shown in the Security Command Center.",
                sessionType = LiveSessionType.AUDIO
            ) {
                startActivity(
                    Intent(this, CallActivity::class.java).apply {
                        putExtra("is_incoming", false)
                        putExtra("is_video", false)
                    }
                )
            }
        })

        root.addView(button("📹  Start video conversation", "#81C784") {
            confirmAndStart(
                capability = SensitiveCapability.CAMERA,
                explanation = "Camera and microphone will be active during the call only, with a " +
                    "visible indicator. Nothing is recorded automatically and nothing runs in the background.",
                sessionType = LiveSessionType.VIDEO
            ) {
                manager.permissions.request(activeSessionId, SensitiveCapability.MICROPHONE)
                manager.permissions.grant(activeSessionId, SensitiveCapability.MICROPHONE)
                manager.permissions.activate(activeSessionId, SensitiveCapability.MICROPHONE)
                startActivity(
                    Intent(this, CallActivity::class.java).apply {
                        putExtra("is_incoming", false)
                        putExtra("is_video", true)
                    }
                )
            }
        })

        root.addView(button("🖥  Share my screen", "#FFB74D") {
            confirmAndStart(
                capability = SensitiveCapability.SCREEN_SHARE,
                explanation = "Android will ask for screen-capture permission. Your partner will see " +
                    "your screen until you stop sharing. Stop at any time from the notification or here.",
                sessionType = LiveSessionType.SCREEN_SHARE
            ) {
                startActivity(
                    Intent(this, ScreenShareActivity::class.java).apply {
                        putExtra(ScreenShareActivity.EXTRA_ROLE, ScreenShareActivity.ROLE_SHARER)
                        putExtra(ScreenShareActivity.EXTRA_SESSION_ID, activeSessionId)
                    }
                )
            }
        })

        root.addView(button("👀  View partner's screen", "#9575CD") {
            if (!hasTrustedPartner()) {
                toast("Pair with a trusted partner first")
                return@button
            }
            startSession(LiveSessionType.SCREEN_SHARE) {
                startActivity(
                    Intent(this, ScreenShareActivity::class.java).apply {
                        putExtra(ScreenShareActivity.EXTRA_ROLE, ScreenShareActivity.ROLE_VIEWER)
                        putExtra(ScreenShareActivity.EXTRA_SESSION_ID, activeSessionId)
                    }
                )
            }
        })

        root.addView(header("Remote assistance"))
        root.addView(text(
            "Remote assistance lets your partner navigate or type on your phone with your " +
                "explicit approval, only while a session is active. Android requires an " +
                "Accessibility Service for this — it is OFF until you enable it, and input " +
                "stays disarmed until you arm it per session."
        ))
        root.addView(button("♿  Open accessibility settings", "#B0BEC5") {
            AlertDialog.Builder(this)
                .setTitle("Enable Partner Assist?")
                .setMessage(
                    "After enabling 'Partner Assist' in Accessibility settings, remote input is " +
                        "still disarmed by default. It works only during an approved session while " +
                        "you keep it armed, never on the lock screen, and every action is audited."
                )
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        root.addView(button("🔓  Arm remote input for this session", "#EF9A9A") {
            if (!PartnerAssistAccessibilityService.isServiceEnabled(this)) {
                toast("Enable Partner Assist in Accessibility settings first")
                return@button
            }
            if (activeSessionId.isEmpty()) {
                startSession(LiveSessionType.REMOTE_ASSIST) {
                    PartnerAssistAccessibilityService.armInput(activeSessionId)
                    toast("Remote input armed for this session only")
                    refreshStatus()
                }
            } else {
                PartnerAssistAccessibilityService.armInput(activeSessionId)
                toast("Remote input armed for this session only")
                refreshStatus()
            }
        })
        root.addView(button("🔒  Disarm remote input now", "#E57373") {
            PartnerAssistAccessibilityService.disarmInput()
            toast("Remote input disarmed")
            refreshStatus()
        })

        root.addView(header("Emergency support"))
        root.addView(button("🚨  Request emergency assistance", "#D32F2F") { showEmergencyDialog() })
        root.addView(button("⏹  End active session", "#78909C") {
            endActiveSession(SessionEndReason.LOCAL_HANGUP)
            toast("Session ended")
            refreshStatus()
        })
    }

    private fun confirmAndStart(
        capability: SensitiveCapability,
        explanation: String,
        sessionType: LiveSessionType,
        onApproved: () -> Unit
    ) {
        if (!hasTrustedPartner()) {
            toast("Pair with a trusted partner first")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("${capability.label} permission")
            .setMessage(explanation)
            .setPositiveButton("Continue") { _, _ ->
                startSession(sessionType) {
                    manager.permissions.request(activeSessionId, capability, "user_consented")
                    manager.permissions.grant(activeSessionId, capability, "user_consented")
                    manager.permissions.activate(activeSessionId, capability, "session_started")
                    onApproved()
                    refreshStatus()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startSession(type: LiveSessionType, onStarted: () -> Unit) {
        val partner = manager.devices.active().firstOrNull()
        if (partner == null) {
            toast("Pair with a trusted partner first")
            return
        }
        try {
            endActiveSession(SessionEndReason.NORMAL)
            val session = manager.startLiveSession(partner.deviceId, type)
            activeSessionId = session.sessionId
            activeSessionType = type
            onStarted()
            refreshStatus()
        } catch (e: Exception) {
            toast(e.message ?: "Could not start session")
        }
    }

    private fun endActiveSession(reason: SessionEndReason) {
        if (activeSessionId.isEmpty()) return
        manager.endLiveSession(activeSessionId, reason)
        PartnerAssistAccessibilityService.endSession()
        activeSessionId = ""
        activeSessionType = null
    }

    private fun hasTrustedPartner(): Boolean = manager.devices.active().isNotEmpty()

    private fun showEmergencyDialog() {
        val messageInput = EditText(this).apply {
            hint = "What is happening? (sent to your partner)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
        }
        val shareLocation = CheckBox(this).apply {
            text = "Include my approximate location (optional)"
        }
        val preciseLocation = CheckBox(this).apply {
            text = "Share precise location"
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 8, 32, 0)
            addView(messageInput)
            addView(shareLocation)
            addView(preciseLocation)
        }
        AlertDialog.Builder(this)
            .setTitle("Emergency assistance")
            .setMessage("Your partner is notified immediately. Location is shared only if you tick the box.")
            .setView(container)
            .setPositiveButton("Send request") { _, _ ->
                try {
                    manager.raiseEmergency(
                        message = messageInput.text.toString().ifEmpty { "I need help." },
                        includeLocation = shareLocation.isChecked,
                        locationText = if (shareLocation.isChecked) "approximate location attached" else null,
                        locationPrecise = preciseLocation.isChecked && shareLocation.isChecked
                    )
                    toast("Emergency request sent")
                } catch (e: Exception) {
                    toast(e.message ?: "Could not send request")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshStatus() {
        if (!::statusText.isInitialized) return
        val lines = mutableListOf<String>()
        if (activeSessionId.isNotEmpty()) {
            lines.add("Active session: ${activeSessionType?.label ?: ""} ($activeSessionId)")
            lines.add("Active: ${manager.permissions.activeCapabilities(activeSessionId).joinToString { it.label }}")
            val grantedIdle = manager.permissions.grantedNotActive(activeSessionId).joinToString { it.label }
            lines.add("Granted but not active: $grantedIdle")
        } else {
            lines.add("No active live session.")
        }
        val armed = PartnerAssistAccessibilityService.inputArmed
        val enabled = PartnerAssistAccessibilityService.isServiceEnabled(this)
        val armedText = if (armed) "ARMED" else "disarmed"
        val serviceText = if (enabled) "" else " (service disabled)"
        lines.add("Remote input: $armedText$serviceText")
        val activeEmergencies = manager.emergency.activeRequests()
        if (activeEmergencies.isNotEmpty()) {
            lines.add("⚠️ ${activeEmergencies.size} active emergency request(s)")
        }
        statusText.text = lines.joinToString("\n")
    }

    private fun header(t: String) = TextView(this).apply {
        text = t
        textSize = 20f
        setTextColor(Color.WHITE)
        setPadding(0, 28, 0, 10)
    }

    private fun text(t: String) = TextView(this).apply {
        text = t
        textSize = 14f
        setTextColor(Color.parseColor("#B0BEC5"))
        setPadding(0, 6, 0, 6)
    }

    private fun button(label: String, accent: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 14f
            isAllCaps = false
            setBackgroundColor(Color.parseColor(accent))
            setTextColor(Color.WHITE)
            setPadding(24, 16, 24, 16)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.setMargins(0, 8, 0, 8)
            layoutParams = params
            setOnClickListener { onClick() }
        }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}

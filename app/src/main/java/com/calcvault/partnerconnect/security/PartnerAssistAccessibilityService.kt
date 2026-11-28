package com.calcvault.partnerconnect.security

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * PartnerAssistAccessibilityService
 *
 * Permitted remote assistance for Partner Connect (see ADR-001.5).
 *
 * Android allows one app to inject input into other apps ONLY through an
 * AccessibilityService that the user explicitly enables in system settings.
 * This service implements the closest compliant, consent-heavy version:
 *
 *  - OFF by default. The user must open system settings and enable it after an
 *    in-app informed-consent explanation.
 *  - Input injection works ONLY while [activeAssistSessionId] names an approved
 *    remote-assistance session AND [inputArmed] is true. The companion must
 *    present an action token for every injected action.
 *  - A persistent notification is shown while the service is connected, with a
 *    one-tap action to disable input ([disarmInput]) immediately.
 *  - Injection is refused while the keyguard/lock screen is showing, and never
 *    attempts to bypass lock screens, authentication prompts or banking
 *    protections. Secure (FLAG_SECURE) windows are not readable through
 *    accessibility, and this service never captures or logs window content.
 *  - Every injected action is written to the security audit ledger.
 *
 * This is NOT hidden remote access: both the service and each session require
 * explicit user action on the device being assisted.
 */
class PartnerAssistAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var activeAssistSessionId: String? = null

        @Volatile
        var inputArmed: Boolean = false

        @Volatile
        private var instance: PartnerAssistAccessibilityService? = null

        fun get(): PartnerAssistAccessibilityService? = instance

        /** One-tap revocation of remote input, callable from notifications/UI. */
        fun disarmInput() {
            inputArmed = false
        }

        fun armInput(sessionId: String) {
            activeAssistSessionId = sessionId
            inputArmed = true
        }

        fun endSession() {
            inputArmed = false
            activeAssistSessionId = null
        }

        fun isServiceEnabled(context: Context): Boolean {
            val expected = context.packageName + "/" + PartnerAssistAccessibilityService::class.java.name
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }

    private var lastForegroundPackage: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        PartnerConnectNotifications.getInstance(this)
            .notifySecurityAlert(
                "Remote assistance service enabled",
                "Input is disarmed. It only works during an approved session."
            )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Track only the foreground package name as security metadata for the
        // audit trail. Window content is never read, stored or transmitted.
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != lastForegroundPackage) {
            lastForegroundPackage = pkg
        }
    }

    override fun onInterrupt() {
        // Nothing continuous is running; nothing to interrupt.
    }

    override fun onDestroy() {
        endSession()
        instance = null
        super.onDestroy()
    }

    // ── Approved actions (session-bound) ────────────────────────────────────

    private fun canInject(reason: StringBuilder): Boolean {
        if (!inputArmed) {
            reason.append("input_disarmed")
            return false
        }
        val sessionId = activeAssistSessionId
        if (sessionId == null) {
            reason.append("no_active_session")
            return false
        }
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguard.isKeyguardLocked || keyguard.isDeviceLocked) {
            reason.append("device_locked")
            return false
        }
        return true
    }

    /** Inject one approved tap at (x, y). Returns true when dispatched. */
    fun performApprovedTap(x: Float, y: Float, actionToken: String): Boolean {
        val reason = StringBuilder()
        if (!canInject(reason)) {
            auditRemoteAction("tap", accepted = false, detail = reason.toString())
            return false
        }
        val sessionId = activeAssistSessionId ?: return false
        val manager = PartnerConnectManager.getInstance(this)
        val authorized = manager.sessions.consumeActionToken(actionToken, "remote_tap")
        if (!authorized) {
            auditRemoteAction("tap", accepted = false, detail = "invalid_action_token")
            return false
        }
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, null, null)
        auditRemoteAction(
            "tap",
            accepted = dispatched,
            detail = "session=$sessionId x=$x y=$y"
        )
        return dispatched
    }

    /** Execute an approved global navigation action (back/home/recents). */
    fun performApprovedGlobalAction(action: Int, actionToken: String): Boolean {
        val reason = StringBuilder()
        if (!canInject(reason)) {
            auditRemoteAction("global_action", accepted = false, detail = reason.toString())
            return false
        }
        val manager = PartnerConnectManager.getInstance(this)
        if (!manager.sessions.consumeActionToken(actionToken, "remote_nav")) {
            auditRemoteAction("global_action", accepted = false, detail = "invalid_action_token")
            return false
        }
        val ok = performGlobalAction(action)
        auditRemoteAction("global_action", accepted = ok, detail = "action=$action")
        return ok
    }

    /** Type approved text into the focused field (session-bound, audited). */
    fun performApprovedText(text: String, actionToken: String): Boolean {
        val reason = StringBuilder()
        if (!canInject(reason)) {
            auditRemoteAction("text", accepted = false, detail = reason.toString())
            return false
        }
        val manager = PartnerConnectManager.getInstance(this)
        if (!manager.sessions.consumeActionToken(actionToken, "remote_type")) {
            auditRemoteAction("text", accepted = false, detail = "invalid_action_token")
            return false
        }
        val root = rootInActiveWindow ?: run {
            auditRemoteAction("text", accepted = false, detail = "no_active_window")
            return false
        }
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: run {
            auditRemoteAction("text", accepted = false, detail = "no_focused_field")
            return false
        }
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        auditRemoteAction("text", accepted = ok, detail = "len=${text.length}")
        return ok
    }

    private fun auditRemoteAction(kind: String, accepted: Boolean, detail: String) {
        runCatching {
            PartnerConnectManager.getInstance(this).ledger.record(
                type = com.calcvault.partnerconnect.core.AuditEventType.CUSTOM,
                sessionId = activeAssistSessionId ?: "",
                capability = com.calcvault.partnerconnect.core.SensitiveCapability.REMOTE_INPUT,
                phase = if (accepted) {
                    com.calcvault.partnerconnect.core.PermissionPhase.ACTIVE
                } else {
                    com.calcvault.partnerconnect.core.PermissionPhase.DENIED
                },
                detail = mapOf("remoteAction" to kind, "accepted" to accepted.toString(), "detail" to detail)
            )
        }
    }
}

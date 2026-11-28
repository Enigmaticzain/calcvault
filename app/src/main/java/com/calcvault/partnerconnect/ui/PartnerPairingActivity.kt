package com.calcvault.partnerconnect.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.calcvault.emotional.themes.ThemeApplicator
import com.calcvault.partnerconnect.core.DeviceTrustState
import com.calcvault.partnerconnect.core.PairingException
import com.calcvault.partnerconnect.security.PartnerConnectManager
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

/**
 * PartnerPairingActivity
 *
 * Secure pairing flow UI. Messages are exchanged via QR code (nearby devices)
 * or copy/paste (any transport the user trusts). Every step is driven by
 * [PartnerConnectManager], which audits each transition.
 */
class PartnerPairingActivity : AppCompatActivity() {

    private lateinit var manager: PartnerConnectManager
    private lateinit var logText: TextView
    private lateinit var codeText: TextView
    private lateinit var qrImage: ImageView
    private lateinit var messageInput: EditText
    private lateinit var codeInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        manager = PartnerConnectManager.getInstance(this)
        buildUI()
        ThemeApplicator.applyActive(this)
        renderDevices()
    }

    private fun buildUI() {
        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 56, 40, 96)
        }
        scroll.addView(layout)
        setContentView(scroll)

        layout.addView(title("Trusted partner pairing"))

        layout.addView(text(
            "Both of you must approve the same safety number to pair. " +
                "Never continue if the numbers differ."
        ))

        // ── Initiator ──────────────────────────────────────────────────────
        layout.addView(subtitle("Step 1 — Start pairing"))
        layout.addView(actionButton("Create pairing offer", "#4DD0E1") {
            try {
                val pending = manager.beginPairing()
                codeText.text = "Pairing code: ${pending.pairingCode}"
                codeText.visibility = TextView.VISIBLE
                logText.append("\nOffer created. Show the QR/code to your partner.\n")
                showQr(pending.offerOrResponse)
            } catch (e: Exception) {
                toast(e.message ?: "Could not create offer")
            }
        })

        codeText = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.parseColor("#FFE082"))
            gravity = Gravity.CENTER
            visibility = TextView.GONE
            setPadding(0, 16, 0, 8)
        }
        layout.addView(codeText)

        qrImage = ImageView(this).apply {
            visibility = ImageView.GONE
            setPadding(16, 8, 16, 8)
        }
        layout.addView(qrImage)

        // ── Responder ──────────────────────────────────────────────────────
        layout.addView(subtitle("Step 2 — Join a partner's offer"))
        codeInput = EditText(this).apply {
            hint = "Pairing code from partner's screen"
        }
        layout.addView(codeInput)
        messageInput = EditText(this).apply {
            hint = "Paste partner's message (or scan their QR)"
            minLines = 2
        }
        layout.addView(messageInput)

        layout.addView(actionButton("Accept partner's offer", "#81C784") {
            val raw = messageInput.text.toString().trim()
            if (raw.isEmpty()) {
                toast("Paste the partner's offer first")
                return@actionButton
            }
            try {
                val pending = manager.acceptPairingOffer(raw, codeInput.text.toString())
                logText.append("\nOffer accepted. Send this reply to your partner:\n${pending.offerOrResponse}\n")
                showQr(pending.offerOrResponse)
            } catch (e: PairingException) {
                logText.append("\nPairing failed: ${e.reason}\n")
                toast("Pairing failed: ${e.reason}")
            }
        })

        layout.addView(actionButton("Process partner's message", "#9575CD") {
            val raw = messageInput.text.toString().trim()
            if (raw.isEmpty()) {
                toast("Paste the partner's message first")
                return@actionButton
            }
            try {
                val reply = manager.advancePairing(raw)
                if (reply != null) {
                    logText.append("\nSend this to your partner:\n$reply\n")
                    showQr(reply)
                } else {
                    logText.append("\nMessage processed.\n")
                    qrImage.visibility = ImageView.GONE
                }
                manager.pairingSafetyNumber()?.let { safety ->
                    logText.append("\nSafety number (compare out loud!):\n${formatSafety(safety)}\n")
                }
            } catch (e: PairingException) {
                logText.append("\nPairing failed: ${e.reason}\n")
                toast("Pairing failed: ${e.reason}")
            }
        })

        // ── Safety confirmation ────────────────────────────────────────────
        layout.addView(subtitle("Step 3 — Confirm the safety number"))
        val confirmRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        confirmRow.addView(actionButton("It matches", "#66BB6A") {
            try {
                val message = manager.confirmSafetyNumber(true)
                if (message != null) {
                    logText.append("\nApproved. Send confirmation:\n$message\n")
                    showQr(message)
                }
            } catch (e: Exception) {
                toast(e.message ?: "Confirm failed")
            }
        })
        confirmRow.addView(actionButton("It does NOT match", "#EF5350") {
            manager.confirmSafetyNumber(false)
            logText.append("\nPairing declined — no keys were shared.\n")
            qrImage.visibility = ImageView.GONE
        })
        layout.addView(confirmRow)

        layout.addView(actionButton("Complete pairing", "#FFB74D") {
            try {
                val device = manager.completePairing()
                logText.append("\nPaired with ${device.displayName} ✓\n")
                renderDevices()
            } catch (e: Exception) {
                toast(e.message ?: "Pairing not ready")
            }
        })

        // ── Device list ────────────────────────────────────────────────────
        layout.addView(subtitle("Trusted devices"))
        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(deviceList)

        logText = TextView(this).apply {
            setTextColor(Color.parseColor("#CFD8DC"))
            textSize = 13f
            setPadding(0, 24, 0, 0)
        }
        layout.addView(logText)
    }

    private lateinit var deviceList: LinearLayout

    private fun renderDevices() {
        if (!::deviceList.isInitialized) return
        deviceList.removeAllViews()
        val devices = manager.devices.list()
        if (devices.isEmpty()) {
            deviceList.addView(text("No devices paired."))
            return
        }
        devices.forEach { device ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(
                text("${device.displayName} [${device.state.name}] epoch ${device.trustEpoch}"),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (device.state == DeviceTrustState.ACTIVE) {
                row.addView(actionButton("Revoke", "#EF5350") {
                    AlertDialog.Builder(this)
                        .setTitle("Revoke ${device.displayName}?")
                        .setMessage(
                            "All sessions end immediately and this device cannot re-pair without your approval."
                        )
                        .setPositiveButton("Revoke") { _, _ ->
                            manager.revokeDevice(device.deviceId)
                            renderDevices()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                })
            }
            deviceList.addView(row)
        }
    }

    private fun showQr(payload: String) {
        try {
            val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 512, 512)
            val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            for (x in 0 until 512) {
                for (y in 0 until 512) {
                    bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            qrImage.setImageBitmap(bitmap)
            qrImage.visibility = ImageView.VISIBLE
        } catch (e: Exception) {
            qrImage.visibility = ImageView.GONE
        }
    }

    private fun formatSafety(safety: String): String =
        safety.uppercase().chunked(6).take(6).joinToString(" ")

    private fun title(t: String) = TextView(this).apply {
        text = t
        textSize = 24f
        setTextColor(Color.WHITE)
    }

    private fun subtitle(t: String) = TextView(this).apply {
        text = t
        textSize = 17f
        setTextColor(Color.parseColor("#90CAF9"))
        setPadding(0, 28, 0, 8)
    }

    private fun text(t: String) = TextView(this).apply {
        text = t
        textSize = 14f
        setTextColor(Color.parseColor("#B0BEC5"))
        setPadding(0, 6, 0, 6)
    }

    private fun actionButton(label: String, accent: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            setBackgroundColor(Color.parseColor(accent))
            setTextColor(Color.WHITE)
            setPadding(20, 14, 20, 14)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.setMargins(6, 8, 6, 8)
            layoutParams = params
            setOnClickListener { onClick() }
        }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}

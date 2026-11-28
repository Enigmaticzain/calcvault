package com.calcvault.partnerconnect.ui

import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.calcvault.emotional.themes.ThemeApplicator
import com.calcvault.partnerconnect.core.CheckInMood
import com.calcvault.partnerconnect.core.JournalEntry
import com.calcvault.partnerconnect.core.NeedType
import com.calcvault.partnerconnect.core.Visibility
import com.calcvault.partnerconnect.security.PartnerConnectManager

/**
 * SharedMomentsActivity
 *
 * Daily Moments: emotional check-ins, shared journal and communication-context
 * marks. Everything is private by default; sharing is an explicit per-item
 * choice. The daily summary uses only explicitly shared items.
 */
class SharedMomentsActivity : AppCompatActivity() {

    private lateinit var manager: PartnerConnectManager
    private lateinit var listLayout: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        manager = PartnerConnectManager.getInstance(this)
        buildUI()
        ThemeApplicator.applyActive(this)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun buildUI() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 56, 40, 96)
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(header("Daily Moments"))

        root.addView(button("➕  New check-in", "#81C784") { newCheckIn() })
        root.addView(button("📝  New journal entry", "#4DD0E1") { newJournalEntry() })
        root.addView(button("💬  Mark a message as important", "#FFB74D") { newContextMark() })
        root.addView(button("📊  Today's shared summary", "#CE93D8") { showDailySummary() })

        root.addView(header("Recent moments"))
        listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listLayout)

        root.addView(header("Reflection"))
        root.addView(text(manager.moments.reflectionPromptForDay(System.currentTimeMillis())))
    }

    private fun refresh() {
        if (!::listLayout.isInitialized) return
        listLayout.removeAllViews()

        manager.moments.checkIns().take(5).forEach { checkIn ->
            listLayout.addView(
                card(
                    "Check-in · ${checkIn.mood.label}" +
                        (if (checkIn.need != NeedType.NONE) " · ${checkIn.need.label}" else "") +
                        " · ${if (checkIn.visibility == Visibility.SHARED) "shared" else "private"}",
                    checkIn.customText
                )
            )
        }
        manager.moments.journalEntries().take(5).forEach { entry: JournalEntry ->
            listLayout.addView(
                card(
                    "Journal · ${if (entry.visibility == Visibility.SHARED) "shared" else "private"}",
                    entry.body
                )
            )
        }
        manager.moments.contextMarks().take(5).forEach { mark ->
            val response = mark.partnerResponse?.let { "\nPartner: $it" } ?: ""
            listLayout.addView(
                card(
                    "Context · ${if (mark.visibility == Visibility.SHARED) "shared" else "private"}",
                    "${mark.relatedText}\n${mark.explanation}$response"
                )
            )
        }
        if (listLayout.childCount == 0) {
            listLayout.addView(text("Nothing yet — share what you want your partner to see."))
        }
    }

    private fun newCheckIn() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 8, 32, 0)
        }

        container.addView(text("How are you feeling?"))
        val moodGroup = android.widget.RadioGroup(this).apply { orientation = android.widget.RadioGroup.VERTICAL }
        CheckInMood.values().forEachIndexed { index, mood ->
            moodGroup.addView(android.widget.RadioButton(this).apply {
                text = mood.label
                id = index + 100
            })
        }
        moodGroup.check(100)
        container.addView(moodGroup)

        container.addView(text("What do you need from your partner?"))
        val needGroup = android.widget.RadioGroup(this).apply { orientation = android.widget.RadioGroup.VERTICAL }
        NeedType.values().forEachIndexed { index, need ->
            needGroup.addView(android.widget.RadioButton(this).apply {
                text = need.label
                id = index + 200
            })
        }
        needGroup.check(200)
        container.addView(needGroup)

        val input = EditText(this).apply {
            hint = "Anything you want to say? (optional)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("New check-in")
            .setView(container)
            .setPositiveButton("Save privately") { _, _ ->
                val mood = CheckInMood.values()[moodGroup.checkedRadioButtonId - 100]
                val need = NeedType.values()[needGroup.checkedRadioButtonId - 200]
                manager.moments.addCheckIn(mood, input.text.toString(), need, Visibility.PRIVATE)
                refresh()
            }
            .setNeutralButton("Save & share") { _, _ ->
                val mood = CheckInMood.values()[moodGroup.checkedRadioButtonId - 100]
                val need = NeedType.values()[needGroup.checkedRadioButtonId - 200]
                manager.moments.addCheckIn(mood, input.text.toString(), need, Visibility.SHARED)
                Toast.makeText(this, "Check-in shared with your partner", Toast.LENGTH_SHORT).show()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun newJournalEntry() {
        val input = EditText(this).apply {
            hint = "What happened? How did it feel?"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
        }
        AlertDialog.Builder(this)
            .setTitle("New journal entry")
            .setView(input)
            .setPositiveButton("Save privately") { _, _ ->
                manager.moments.createJournalEntry(input.text.toString(), visibility = Visibility.PRIVATE)
                refresh()
            }
            .setNeutralButton("Save & share") { _, _ ->
                manager.moments.createJournalEntry(input.text.toString(), visibility = Visibility.SHARED)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun newContextMark() {
        val messageInput = EditText(this).apply {
            hint = "The message or moment that mattered"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val whyInput = EditText(this).apply {
            hint = "Why it affected you (your partner reads this without pressure)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 8, 32, 0)
            addView(messageInput)
            addView(whyInput)
        }
        AlertDialog.Builder(this)
            .setTitle("Mark as emotionally important")
            .setView(container)
            .setPositiveButton("Share with partner") { _, _ ->
                manager.moments.addContextMark(
                    messageInput.text.toString(),
                    whyInput.text.toString(),
                    Visibility.SHARED
                )
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDailySummary() {
        val dayStart = System.currentTimeMillis() / (24 * 60 * 60_000L) * (24 * 60 * 60_000L)
        val summary = manager.moments.dailySummary(dayStart)
        val body = buildString {
            appendLine("Shared journal entries: ${summary.sharedJournalCount}")
            appendLine("Shared check-ins: ${summary.sharedCheckInCount}")
            appendLine("Context marks: ${summary.contextMarkCount}")
            summary.availability?.let { appendLine("Availability: ${it.label}") }
            appendLine()
            appendLine("Based only on what you both explicitly shared:")
            summary.lines.forEach { appendLine("• $it") }
        }
        AlertDialog.Builder(this)
            .setTitle("Today's shared summary")
            .setMessage(body)
            .setPositiveButton("OK", null)
            .show()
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

    private fun card(titleLine: String, body: String): LinearLayout {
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
            setTextColor(Color.parseColor("#80CBC4"))
        })
        card.addView(TextView(this).apply {
            text = body
            textSize = 15f
            setTextColor(Color.parseColor("#ECEFF1"))
            gravity = Gravity.START
        })
        return card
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
}

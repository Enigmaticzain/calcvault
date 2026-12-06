package com.calcvault.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity

/** Host configuration is intentionally limited to non-sensitive shortcut preferences. */
class WidgetSettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val manager = AppWidgetManager.getInstance(this)
        val surface = if (id != AppWidgetManager.INVALID_APPWIDGET_ID) QuickWidgetProvider.surface(manager, id) else null
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        setContentView(ScrollView(this).apply { addView(layout) })
        fun text(value: String) { layout.addView(TextView(this).apply { text = value; setPadding(0, 16, 0, 16) }) }
        text("Quick action widgets")
        text("Opt in separately for each screen. Shortcuts reveal that the app has private features. No messages or contact names are shown. Every action requires vault unlock; reply opens chat, and snap opens the camera without taking a photo automatically.")
        text("Lock-screen widgets require a compatible Android version and widget host. Add them from your device’s lock-screen editor; this app cannot force placement.")
        val checks = mutableMapOf<String, Pair<Switch, List<Pair<String, CheckBox>>>>()
        listOf("home", "lock").filter { surface == null || it == surface }.forEach { target ->
            val toggle = Switch(this).apply {
                text = if (target == "home") "Enable home-screen widget" else "Enable lock-screen widget"
                isChecked = QuickWidgetProvider.enabled(this@WidgetSettingsActivity, target)
            }
            layout.addView(toggle)
            val items = QuickWidgetProvider.actions.map { (key, label) ->
                val check = CheckBox(this).apply {
                    text = label
                    isChecked = QuickWidgetProvider.selected(this@WidgetSettingsActivity, target).contains(key)
                    isEnabled = toggle.isChecked
                }
                layout.addView(check)
                key to check
            }
            toggle.setOnCheckedChangeListener { _, checked -> items.forEach { it.second.isEnabled = checked } }
            checks[target] = toggle to items
        }
        layout.addView(Button(this).apply {
            text = "Save choices"
            setOnClickListener {
                if (checks.any { (_, value) -> value.first.isChecked && value.second.none { it.second.isChecked } }) {
                    Toast.makeText(this@WidgetSettingsActivity, "Choose at least one action for each enabled widget", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                QuickWidgetProvider.prefs(this@WidgetSettingsActivity).edit().apply {
                    checks.forEach { (target, value) ->
                        putBoolean("${target}_enabled", value.first.isChecked)
                        putStringSet("${target}_actions", value.second.filter { it.second.isChecked }.map { it.first }.toSet())
                    }
                }.apply()
                QuickWidgetProvider.refresh(this@WidgetSettingsActivity)
                setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                finish()
            }
        })
        if (surface == null && manager.isRequestPinAppWidgetSupported) {
            layout.addView(Button(this).apply {
                text = "Add home-screen widget"
                setOnClickListener {
                    manager.requestPinAppWidget(ComponentName(this@WidgetSettingsActivity, QuickWidgetProvider::class.java), null, null)
                }
            })
        }
    }
}

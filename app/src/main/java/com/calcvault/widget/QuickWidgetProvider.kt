package com.calcvault.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.calcvault.R
import com.calcvault.ui.unlock.PassphraseActivity

/** No message previews, contact names or vault contents are published to widget hosts. */
open class QuickWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { render(context, manager, it) }
    }

    companion object {
        const val EXTRA_ACTION = "widget_action"
        const val EXTRA_SURFACE = "widget_surface"
        val actions = linkedMapOf(
            "call" to "Quick call", "reply" to "Quick reply", "snap" to "Quick snap",
            "video" to "Video call", "notes" to "Notes", "vault" to "Open vault"
        )
        private val slots = intArrayOf(R.id.widget_action_0, R.id.widget_action_1,
            R.id.widget_action_2, R.id.widget_action_3, R.id.widget_action_4, R.id.widget_action_5)

        fun prefs(context: Context) = context.getSharedPreferences("quick_widgets", Context.MODE_PRIVATE)
        fun surface(manager: AppWidgetManager, id: Int): String =
            if (manager.getAppWidgetInfo(id)?.provider?.className == LockQuickWidgetProvider::class.java.name) "lock" else "home"
        fun enabled(context: Context, surface: String) = prefs(context).getBoolean("${surface}_enabled", false)
        fun selected(context: Context, surface: String): Set<String> =
            prefs(context).getStringSet("${surface}_actions", setOf("call", "reply", "snap"))!!.toSet()
        fun allowed(context: Context, surface: String?, action: String?): Boolean =
            surface in setOf("home", "lock") && actions.containsKey(action) &&
                enabled(context, surface!!) && selected(context, surface).contains(action)

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            listOf(QuickWidgetProvider::class.java, LockQuickWidgetProvider::class.java).forEach { cls ->
                manager.getAppWidgetIds(ComponentName(context, cls)).forEach { render(context, manager, it) }
            }
        }

        private fun render(context: Context, manager: AppWidgetManager, id: Int) {
            val surface = surface(manager, id)
            val active = enabled(context, surface)
            val chosen = actions.keys.filter { active && selected(context, surface).contains(it) }
            val views = RemoteViews(context.packageName, R.layout.widget_quick_actions)
            views.setTextViewText(R.id.widget_title, if (active) "Quick actions · unlock to use" else "Quick actions disabled")
            val configure = Intent(context, WidgetSettingsActivity::class.java)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            views.setOnClickPendingIntent(R.id.widget_settings, PendingIntent.getActivity(context, id,
                configure, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            slots.forEachIndexed { index, slot ->
                val action = chosen.getOrNull(index)
                views.setViewVisibility(slot, if (action == null) View.GONE else View.VISIBLE)
                if (action != null) {
                    views.setTextViewText(slot, actions[action])
                    val intent = Intent(context, PassphraseActivity::class.java)
                        .setData(android.net.Uri.parse("calcvault-widget://$surface/$id/$action"))
                        .putExtra(EXTRA_ACTION, action).putExtra(EXTRA_SURFACE, surface)
                    views.setOnClickPendingIntent(slot, PendingIntent.getActivity(context, id, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                }
            }
            manager.updateAppWidget(id, views)
        }
    }
}

class LockQuickWidgetProvider : QuickWidgetProvider()

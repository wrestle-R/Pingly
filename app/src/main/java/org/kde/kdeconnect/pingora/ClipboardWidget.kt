/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect_tp.R

class ClipboardWidget : AppWidgetProvider() {
    companion object {
        private val labels = mutableMapOf<Int, String>()

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, ClipboardWidget::class.java))
            ClipboardWidget().onUpdate(context, manager, ids)
        }

        fun label(context: Context, id: Int, value: String, reset: Boolean = false) {
            if (id == AppWidgetManager.INVALID_APPWIDGET_ID) {
                android.widget.Toast.makeText(context, value, android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            synchronized(labels) { labels[id] = value }
            val manager = AppWidgetManager.getInstance(context)
            ClipboardWidget().onUpdate(context, manager, intArrayOf(id))
            if (reset) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                val resetLabel = synchronized(labels) { if (labels[id] == value) labels.remove(id) else null }
                if (resetLabel != null) ClipboardWidget().onUpdate(context, manager, intArrayOf(id))
            }, 3500)
        }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(context, manager, intArrayOf(id))
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val peers = KdeConnect.getInstance().devices.values
        val peer = clipboardLaptop(context, peers)
        val laptopsAvailable = peers.any { it.canBeClipboardLaptop }
        val buttonHeight = maxOf(48, 2 * context.widgetLineHeight(14f) + 8)
        val expandedHeight = 36 + buttonHeight + context.widgetLineHeight(15f) + context.widgetLineHeight(12f)
        for (id in ids) {
            val label = synchronized(labels) { labels[id] }
            val views = widgetViews(context, manager, id) { size ->
                val compact = size.height < expandedHeight
                val layout = if (compact) R.layout.pingora_clipboard_widget_compact else R.layout.pingora_clipboard_widget
                val view = RemoteViews(context.packageName, layout)
                if (!compact) {
                    val statusText = peer?.let {
                        val bridge = it.getPlugin<BridgePlugin>()
                        val status = when {
                            !it.isReachable -> "Offline"
                            bridge?.isReady != true -> "Connecting…"
                            !bridge.canSend("clipboard") -> "Clipboard unavailable"
                            else -> it.connectionLabel
                        }
                        "${it.name} · $status"
                    } ?: if (laptopsAvailable) "Choose your clipboard laptop" else "Pair a laptop in Pingly"
                    val statusWidth = size.width - 24 - if (peer?.usesPrivateVpn == true) 20 else 0
                    val visibleStatus = if (context.widgetTextWidth(statusText, 12f) <= statusWidth) {
                        statusText
                    } else when {
                        peer == null -> if (laptopsAvailable) "Choose a laptop" else "Pair a laptop"
                        !peer.isReachable -> "Offline"
                        peer.getPlugin<BridgePlugin>()?.isReady != true -> "Connecting…"
                        peer.getPlugin<BridgePlugin>()?.canSend("clipboard") != true -> "Unavailable"
                        else -> peer.name
                    }
                    view.setTextViewText(R.id.pingora_widget_status, visibleStatus)
                    view.setContentDescription(R.id.pingora_widget_status, statusText)
                    view.setTextViewCompoundDrawables(R.id.pingora_widget_status, if (peer?.usesPrivateVpn == true) R.drawable.ic_widget_vpn else 0, 0, 0, 0)
                }
                val action = if (peer == null && laptopsAvailable) "Choose laptop" else "Send clipboard"
                val fullLabel = label ?: action
                var visibleLabel = fullLabel
                if (compact) {
                    context.setCompactWidgetPadding(view, size)
                    val available = size.width - 28 // Root and button insets plus the gap.
                    val titleWidth = context.widgetTextWidth("Clipboard", 14f, bold = true)
                    if (label == null && context.widgetTextWidth(fullLabel, 13f, bold = true) > size.width - 20) {
                        visibleLabel = if (action == "Send clipboard") "Send" else "Choose"
                    }
                    val needed = context.widgetTextWidth(visibleLabel, 13f, bold = true)
                    val showTitle = needed + titleWidth <= available
                    val showIcon = !showTitle && needed + 24 <= available
                    view.setViewVisibility(R.id.clipboard_widget_title, if (showTitle) View.VISIBLE else View.GONE)
                    view.setViewVisibility(R.id.clipboard_widget_icon, if (showIcon) View.VISIBLE else View.GONE)
                    view.setViewVisibility(R.id.clipboard_widget_header, if (showTitle || showIcon) View.VISIBLE else View.GONE)
                }
                view.setTextViewText(R.id.pingora_widget_send, visibleLabel)
                view.setContentDescription(R.id.pingora_widget_send, fullLabel)
                view.setOnClickPendingIntent(R.id.widget_root, widgetOpenApp(context, id))
                view.setOnClickPendingIntent(R.id.clipboard_widget_header, widgetOpenApp(context, id))
                view.setOnClickPendingIntent(R.id.pingora_widget_send, widgetActivity(context, id, "clipboard-send"))
                view
            }
            manager.updateAppWidget(id, views)
        }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        WidgetAppearance.remove(context, ids)
        val editor = widgetPreferences(context).edit()
        ids.forEach { editor.remove("clipboard.$it") }
        editor.apply()
        synchronized(labels) { ids.forEach(labels::remove) }
    }
}

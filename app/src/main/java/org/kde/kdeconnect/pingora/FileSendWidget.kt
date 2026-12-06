/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import org.kde.kdeconnect_tp.R

class FileSendWidget : AppWidgetProvider() {
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(context, manager, intArrayOf(id))
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) {
            val open = PendingIntent.getActivity(context, id, Intent(context, FileSendActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val views = widgetViews(context, manager, id) { size ->
                RemoteViews(context.packageName, R.layout.pingora_file_send_widget).apply {
                    context.setCompactWidgetPadding(this, size)
                    val label = context.getString(R.string.pingora_file_send_widget)
                    val showIcon = context.widgetTextWidth(label, 14f, bold = true) + 64 <= size.width
                    setTextViewCompoundDrawablesRelative(R.id.pingora_widget_send,
                        if (showIcon) R.drawable.ic_pingly_file_24 else 0, 0, 0, 0)
                    setContentDescription(R.id.widget_root, label)
                    setOnClickPendingIntent(R.id.widget_root, open)
                }
            }
            manager.updateAppWidget(id, views)
        }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        WidgetAppearance.remove(context, ids)
    }
}

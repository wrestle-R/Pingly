/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.util.SizeF
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.core.os.BundleCompat
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.ui.MainActivity
import org.kde.kdeconnect_tp.R
import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class WidgetSize(val width: Int, val height: Int)

internal fun Context.widgetTextWidth(text: String, sp: Float, bold: Boolean = false): Int {
    val metrics = resources.displayMetrics
    val paint = Paint().apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
    return ceil(paint.measureText(text) / metrics.density).toInt()
}

internal fun Context.widgetLineHeight(sp: Float): Int {
    val metrics = resources.displayMetrics
    val paint = Paint().apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics) }
    val font = paint.fontMetrics
    return ceil((font.descent - font.ascent) / metrics.density).toInt()
}

internal fun Context.setCompactWidgetPadding(view: RemoteViews, size: WidgetSize) {
    val density = resources.displayMetrics.density
    val horizontal = (6 * density).roundToInt()
    val vertical = ((size.height - 48).coerceIn(0, 12) * density / 2).roundToInt()
    view.setViewPadding(R.id.widget_root, horizontal, vertical, horizontal, vertical)
}

internal fun widgetViews(
    context: Context,
    manager: AppWidgetManager,
    id: Int,
    render: (WidgetSize) -> RemoteViews,
): RemoteViews {
    val alpha = (WidgetAppearance.opacity(context, id) * 255 / 100f).roundToInt()
    fun renderWithOpacity(size: WidgetSize) = render(size).apply {
        setInt(R.id.widget_surface, "setImageAlpha", alpha)
    }
    val options = manager.getAppWidgetOptions(id)
    if (Build.VERSION.SDK_INT >= 31) {
        val sizes = BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
        val valid = sizes.orEmpty().filter { it.width.isFinite() && it.height.isFinite() && it.width >= 1 && it.height >= 1 }.distinct()
        if (valid.isNotEmpty() && valid.size <= 16) {
            return RemoteViews(valid.associateWith { renderWithOpacity(WidgetSize(it.width.toInt(), it.height.toInt())) })
        }
    }
    val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 }
    val maxWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH).takeIf { it > 0 }
    val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT).takeIf { it > 0 }
    val maxHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 }
    val portrait = WidgetSize(minWidth ?: maxWidth ?: 132, maxHeight ?: minHeight ?: 60)
    val landscape = WidgetSize(maxWidth ?: portrait.width, minHeight ?: portrait.height)
    return if (portrait == landscape) {
        renderWithOpacity(portrait)
    } else {
        RemoteViews(renderWithOpacity(landscape), renderWithOpacity(portrait))
    }
}

internal val Device.connectionLabel: String
    get() = when {
        !isReachable -> "Offline"
        usesTailscale -> "Connected via Tailscale"
        usesPrivateVpn -> "Connected via VPN"
        else -> "Connected"
    }

internal fun widgetPreferences(context: Context) =
    context.getSharedPreferences("pingora_widgets", Context.MODE_PRIVATE)

internal fun widgetOpenApp(
    context: Context,
    id: Int,
    peer: String? = widgetPreferences(context).let {
        it.getString("peer.$id", null)
    },
): PendingIntent = PendingIntent.getActivity(context, id, Intent(context, MainActivity::class.java)
    .setData(android.net.Uri.Builder().scheme("pingora-widget").authority("open")
        .appendPath(id.toString()).appendPath(peer.orEmpty()).build())
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    .putExtra("pingora_sharing", true).putExtra("pingora_peer", peer),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

internal fun widgetActivity(context: Context, id: Int, action: String): PendingIntent =
    PendingIntent.getActivity(context, id, Intent(context, ClipboardSendActivity::class.java)
        .setAction("io.github.wrestle_r.pingora.$action")
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

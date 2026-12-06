/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import org.json.JSONObject
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect_tp.R

/** Controls use explicit broadcasts, never navigate to an activity. One card lists paired devices and opens their details. */
class LaptopWidget : AppWidgetProvider() {
    companion object {
        private const val ACTION = "io.github.wrestle_r.pingora.LAPTOP_WIDGET"
        fun profileLabel(value: String)=when(value) {"power-saver"->"Battery saving";"balanced"->"Efficiency";"performance"->"Powerful";else->"Unknown"}
        private fun metricValues(data: JSONObject): Pair<String, String> {
            val cpu=data.optDouble("cpu_percent",Double.NaN)
            val used=data.optDouble("ram_used_bytes",Double.NaN);val total=data.optDouble("ram_total_bytes",Double.NaN)
            val cpuText=if(cpu.isFinite() && cpu in 0.0..100.0) "${cpu.toInt()}%" else "—"
            val ramText=if(used.isFinite() && total>0 && used in 0.0..total) "${(used/total*100).toInt()}%" else "—"
            return cpuText to ramText
        }
        fun metrics(data: JSONObject): String {
            val (cpu, ram) = metricValues(data)
            return "CPU $cpu · RAM $ram"
        }

        fun hasWidgets(context: Context) = AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context,LaptopWidget::class.java)).isNotEmpty()
        fun refresh(context: Context) {
            val manager=AppWidgetManager.getInstance(context)
            val ids=manager.getAppWidgetIds(ComponentName(context,LaptopWidget::class.java))
            if(ids.isNotEmpty()) LaptopWidget().onUpdate(context,manager,ids)
        }
    }
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(context, manager, intArrayOf(id))
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val preferences=context.getSharedPreferences("pingora_widgets",Context.MODE_PRIVATE)
        val peers = KdeConnect.getInstance().devices.values.filter { it.isPaired }
        for(id in ids) {
            var target=preferences.getString("peer.$id",null)
            if(target==null) {
                target=peers.singleOrNull()?.deviceId
                if(target!=null) preferences.edit().putString("peer.$id",target).apply()
            }
            if (peers.size > 1) {
                val rows = widgetDeviceRows(peers, target)
                val views = widgetViews(context, manager, id) { devicesView(context, id, rows, it) }
                manager.updateAppWidget(id, views)
                continue
            }
            val peer = peers.singleOrNull()
            target = peer?.deviceId ?: target
            val bridge=peer?.getPlugin<BridgePlugin>()
            val age=bridge?.let {SystemClock.elapsedRealtime()-it.laptopStatusAt} ?: Long.MAX_VALUE
            val fresh=peer?.isReachable==true && bridge?.isReady==true && bridge.laptopStatusAt>0 && age in 0..90_000
            val saved=target?.let {LaptopTelemetry.read(context,it)} ?: LaptopTelemetry.Snapshot(JSONObject(),0)
            val status=saved.data
            val battery=status.optJSONObject("battery")
            val level=battery?.optInt("level",-1) ?: -1
            val slumber=status.optJSONObject("slumber")
            val views = widgetViews(context, manager, id) { size ->
                val metricWidth = context.widgetTextWidth("100%", 24f, bold = true)
                val showMetrics = size.width >= 28 + 3 * (metricWidth + 8)
                val detailHeight = context.widgetLineHeight(12f) + 2
                val largeMetricsHeight = context.widgetLineHeight(24f)
                val headerHeight = maxOf(48, context.widgetLineHeight(16f) + 4)
                val baseHeight = 16 + headerHeight + 6 + largeMetricsHeight
                val hasReading = peer != null || saved.receivedAt > 0
                val showMetricLabels = hasReading && size.height >= baseHeight + 8 + 2 * detailHeight
                val metricLabelHeight = if (showMetricLabels) detailHeight else 0
                val detailRows = (size.height - baseHeight - 8 - metricLabelHeight) / detailHeight
                val showConnection = !hasReading || detailRows >= 1
                val showInternet = detailRows >= 2 && saved.receivedAt > 0
                val showSync = detailRows >= 3 && saved.receivedAt > 0
                val showLid = detailRows >= 4 && showSync && slumber?.optBoolean("available") == true
                val showElapsed = detailRows >= (if (showLid) 5 else 4) && showSync && System.currentTimeMillis() >= saved.receivedAt
                val view=RemoteViews(context.packageName,R.layout.pingora_laptop_widget)
                view.setOnClickPendingIntent(R.id.widget_root, widgetOpenApp(context, id))
                view.setOnClickPendingIntent(R.id.laptop_widget_power, widgetOpenApp(context, id))
                val metricsVisibility = if (showMetrics && hasReading) View.VISIBLE else View.GONE
                view.setViewVisibility(R.id.laptop_widget_metrics, if (hasReading) View.VISIBLE else View.GONE)
                view.setViewVisibility(R.id.laptop_widget_cpu_column, metricsVisibility)
                view.setViewVisibility(R.id.laptop_widget_ram_column, metricsVisibility)
                val metricLabelVisibility = if (showMetricLabels) View.VISIBLE else View.GONE
                view.setViewVisibility(R.id.laptop_widget_battery_label, metricLabelVisibility)
                view.setViewVisibility(R.id.laptop_widget_cpu_label, metricLabelVisibility)
                view.setViewVisibility(R.id.laptop_widget_ram_label, metricLabelVisibility)
                val (cpu, ram) = metricValues(status)
                view.setTextViewText(R.id.laptop_widget_cpu, cpu)
                view.setTextViewText(R.id.laptop_widget_ram, ram)
                view.setContentDescription(R.id.laptop_widget_cpu, "CPU $cpu")
                view.setContentDescription(R.id.laptop_widget_ram, "RAM $ram")
                view.setTextViewText(R.id.laptop_widget_name, peer?.name ?: "Devices")
                view.setTextViewText(R.id.laptop_widget_battery,if(level in 0..100) "$level%" else "—")
                view.setContentDescription(R.id.laptop_widget_battery, if (level in 0..100) "Battery $level%" else "Battery unavailable")
                view.setTextViewText(R.id.laptop_widget_connection,when {peer==null->if(peers.isEmpty()) "Pair in Pingly" else "Choose a laptop";peer.isReachable!=true->"Offline · Saved reading";!fresh->"Updating · Saved reading";else->peer.connectionLabel})
                view.setTextViewText(R.id.laptop_widget_internet,(if(battery?.optBoolean("charging")==true) "Charging · " else "")+when(status.optString("internet")) {"full"->"Internet online";"portal"->"Sign-in needed";"limited"->"Internet limited";"none"->"No internet";else->"Internet unknown"})
                val profile=status.optString("power_profile")
                view.setImageViewResource(R.id.laptop_widget_power,when(profile) {"power-saver"->R.drawable.ic_profile_saver;"performance"->R.drawable.ic_profile_performance;else->R.drawable.ic_profile_balanced})
                view.setViewVisibility(R.id.laptop_widget_power,if(profile in listOf("power-saver","balanced","performance")) android.view.View.VISIBLE else View.GONE)
                view.setContentDescription(R.id.laptop_widget_power,"Last reported profile: ${profileLabel(profile)}")
                view.setTextViewText(R.id.laptop_widget_lid,if(slumber?.optBoolean("available")==true) "Lid mode · ${slumber.optString("lid_action","unknown")}" else "Lid mode unavailable")
                view.setTextViewText(R.id.laptop_widget_age,if(saved.receivedAt>0) "Last sync · ${android.text.format.DateFormat.format("d MMM, HH:mm",saved.receivedAt)}" else "Not synced yet")
                view.setChronometer(R.id.laptop_widget_elapsed,SystemClock.elapsedRealtime()-(System.currentTimeMillis()-saved.receivedAt).coerceAtLeast(0),"%s since last sync",showElapsed)
                view.setOnClickPendingIntent(R.id.laptop_widget_refresh, refreshIntent(context, id))
                view.setViewVisibility(R.id.laptop_widget_internet, if (showInternet) View.VISIBLE else View.GONE)
                view.setViewVisibility(R.id.laptop_widget_age, if (showSync) View.VISIBLE else View.GONE)
                view.setViewVisibility(R.id.laptop_widget_elapsed, if (showElapsed) View.VISIBLE else View.GONE)
                view.setViewVisibility(R.id.laptop_widget_lid, if (showLid) View.VISIBLE else View.GONE)
                view.setViewVisibility(R.id.laptop_widget_connection, if (showConnection) View.VISIBLE else View.GONE)
                if (!showMetrics) view.setViewVisibility(R.id.laptop_widget_power, View.GONE)
                view.setTextViewCompoundDrawables(R.id.laptop_widget_connection, if (peer?.usesPrivateVpn == true) R.drawable.ic_widget_vpn else 0, 0, 0, 0)
                view
            }
            manager.updateAppWidget(id, views)
        }
    }
    private fun devicesView(context: Context, id: Int, peers: List<Device>, size: WidgetSize): RemoteViews {
        val view = RemoteViews(context.packageName, R.layout.pingora_devices_widget)
        view.setOnClickPendingIntent(R.id.widget_root, widgetOpenApp(context, id, null))
        view.setOnClickPendingIntent(R.id.laptop_widget_refresh, refreshIntent(context, id))
        val fontScale = context.resources.configuration.fontScale.coerceAtLeast(1f)
        val rowSpace = size.height - 60 // 48dp header and 6dp of padding at either edge.
        val nameHeight = context.widgetLineHeight(14f)
        val detailedRowHeight = nameHeight + context.widgetLineHeight(11f) + 8
        val compactRowHeight = maxOf(26, nameHeight + 4)
        val maxRows = (rowSpace / compactRowHeight).coerceIn(0, minOf(4, peers.size))
        val showDetails = maxRows > 0 && rowSpace >= detailedRowHeight * maxRows
        if (maxRows < peers.size) {
            view.setContentDescription(R.id.devices_widget_title, "Devices, showing $maxRows of ${peers.size}")
        }
        view.removeAllViews(R.id.devices_widget_rows)
        for (peer in peers.take(maxRows)) {
            val saved = LaptopTelemetry.read(context, peer.deviceId)
            val data = saved.data
            val level = data.optJSONObject("battery")?.optInt("level", -1) ?: -1
            val connection = if (peer.isReachable && peer.getPlugin<BridgePlugin>()?.isReady != true) "Connecting…" else peer.connectionLabel
            val status = if (size.width < 280 * fontScale) connection.removePrefix("Connected via ") else connection
            val compactOffline = !showDetails && !peer.isReachable
            val readingValue = when {
                compactOffline -> "Offline"
                level in 0..100 -> "$level%"
                else -> ""
            }
            val (cpu, ram) = metricValues(data)
            val reading = "CPU $cpu · RAM $ram"
            val readingFits = context.widgetTextWidth(reading, 11f) * 2 + 32 <= size.width
            val usage = if (showDetails && readingFits && (cpu != "—" || ram != "—")) reading else ""
            val row = deviceWidgetRow(context, peer.name, status, readingValue, usage)
            if (!showDetails) {
                val inset = (2 * context.resources.displayMetrics.density).toInt()
                row.setViewPadding(R.id.devices_widget_row, 0, inset, 0, inset)
                row.setViewVisibility(R.id.devices_widget_status, View.GONE)
                row.setContentDescription(R.id.devices_widget_name, "${peer.name}, $connection")
                if (compactOffline) {
                    row.setTextViewTextSize(R.id.devices_widget_reading, android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
                }
            }
            val routeView = if (showDetails) R.id.devices_widget_status else R.id.devices_widget_name
            row.setTextViewCompoundDrawables(routeView, if (peer.usesPrivateVpn) R.drawable.ic_widget_vpn else 0, 0, 0, 0)
            row.setOnClickPendingIntent(R.id.devices_widget_row, widgetOpenApp(context, id, peer.deviceId))
            view.addView(R.id.devices_widget_rows, row)
        }
        return view
    }

    private fun refreshIntent(context: Context, id: Int): PendingIntent = PendingIntent.getBroadcast(
        context, id, Intent(context, LaptopWidget::class.java).setAction(ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION) return
        org.kde.kdeconnect.BackgroundService.ForceRefreshConnections(context)
        KdeConnect.getInstance().devices.values.filter { it.isPaired && it.isReachable }
            .forEach { it.getPlugin<BridgePlugin>()?.requestLaptopStatus() }
        refresh(context)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        WidgetAppearance.remove(context, ids)
        val editor=context.getSharedPreferences("pingora_widgets",Context.MODE_PRIVATE).edit()
        ids.forEach {editor.remove("peer.$it")};editor.apply()
    }
}

/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.button.MaterialButton as Button
import com.google.android.material.materialswitch.MaterialSwitch as CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.google.android.material.R as MaterialR
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import org.json.JSONObject
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.pingora.BridgePlugin
import org.kde.kdeconnect.pingora.WidgetPreviews
import org.kde.kdeconnect.pingora.SharingPolicy
import org.kde.kdeconnect.pingora.connectionLabel
import org.kde.kdeconnect.pingora.sendClipboardFrom
import org.kde.kdeconnect_tp.R

class SharingFragment : Fragment() {
    private var selectedPeer: String? = null
    private var page = 0
    private var showActivity = false
    private val back = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = openHomePage(0)
    }
    private val linkDrafts = mutableMapOf<String, String>()
    private var snackbar: com.google.android.material.snackbar.Snackbar? = null
    private var lastLiveState = ""
    private var connectionLabel: TextView? = null
    private var batteryLabel: TextView? = null
    private var telemetryLabel: TextView? = null
    private var syncLabel: TextView? = null
    private val profileButtons = mutableMapOf<String, Button>()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refreshStatus = object : Runnable {
        override fun run() {
            val bridge = selectedPeer?.let { KdeConnect.getInstance().devices[it]?.getPlugin<BridgePlugin>() }
            val peer=selectedPeer?.let {KdeConnect.getInstance().devices[it]}
            connectionLabel?.text = connectionStatus(peer, bridge)
            val liveState=liveState()
            if(page!=3 && lastLiveState!=liveState) render()
            selectedPeer?.let {id ->
                val saved=org.kde.kdeconnect.pingora.LaptopTelemetry.read(requireContext(),id)
                val level=saved.data.optJSONObject("battery")?.optInt("level",-1) ?: -1
                batteryLabel?.text=if(level in 0..100) "$level%" else "—"
                telemetryLabel?.text=org.kde.kdeconnect.pingora.LaptopWidget.metrics(saved.data).replace(" · ","\n")
                syncLabel?.text=saved.age()+if(peer?.isReachable==true && bridge?.isReady==true && bridge.laptopStatusAt>0 && android.os.SystemClock.elapsedRealtime()-bridge.laptopStatusAt in 0..90_000) " · Live reading" else " · Saved reading"
                val profile = saved.data.optString("power_profile")
                profileButtons.forEach { (value, button) -> button.isSelected = value == profile }
            }
            if (content != null) handler.postDelayed(this, 2000)
        }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        selectedPeer = state?.getString("peer") ?: arguments?.getString("peer")
        page = state?.getInt("page") ?: arguments?.getInt("page", 0) ?: 0
        showActivity = state?.getBoolean("showActivity") ?: false
        state?.getBundle("drafts")?.let { b -> b.keySet().forEach { linkDrafts[it] = b.getString(it).orEmpty() } }
    }
    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString("peer", selectedPeer)
        state.putInt("page", page)
        state.putBoolean("showActivity", showActivity)
        state.putBundle("drafts", Bundle().apply { linkDrafts.forEach { (id, text) -> putString(id, text) } })
    }
    private fun liveState(): String {
        val peer=selectedPeer?.let {KdeConnect.getInstance().devices[it]}
        val bridge=peer?.getPlugin<BridgePlugin>()
        return "${peer?.deviceId}:${peer?.isReachable}:" + SharingPolicy.features.joinToString {bridge?.canSend(it).toString()} +
            if(page==0 && showActivity) bridge?.files?.snapshot()?.joinToString {"${it.id}:${it.state}:${it.received}"}.orEmpty()+bridge?.receivedLinks()?.size else ""
    }
    private fun message(value: String) {
        val layout = content ?: return
        snackbar?.dismiss()
        snackbar = com.google.android.material.snackbar.Snackbar.make(layout, value, com.google.android.material.snackbar.Snackbar.LENGTH_LONG).also { it.show() }
    }
    private val filePicker=registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) {uri->
        if(uri!=null) selectedPeer?.let {id->KdeConnect.getInstance().devices[id]?.getPlugin<BridgePlugin>()?.let {bridge->
            message("Preparing file. See Transfers & received links.")
            Thread {bridge.files.offer(uri);handler.post {if(content!=null) message(bridge.files.status.ifEmpty {"File prepared. See Transfers & received links."})}}.start()
        }}
    }
    private val folderPicker=registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) {uri->
        if(uri!=null) {
            val context=requireContext()
            try {
                val roots=JSONObject(SharingPolicy.preferences(context).getString("folder_roots","{}").orEmpty())
                val existing=roots.keys().asSequence().firstOrNull {roots.optString(it)==uri.toString()}
                if(existing==null && roots.length()>=32) {
                    android.widget.Toast.makeText(context,"Revoke a shared folder before adding another (32 maximum).",android.widget.Toast.LENGTH_LONG).show()
                    return@registerForActivityResult
                }
                context.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val rootId=existing ?: java.util.UUID.randomUUID().toString()
                roots.put(rootId,uri.toString())
                val name=androidx.documentfile.provider.DocumentFile.fromTreeUri(context,uri)?.name ?: "Shared folder"
                SharingPolicy.preferences(context).edit {putString("folder_roots",roots.toString());putString("folder_name.$rootId",name)}
            }catch(_:Exception){message("Folder access was not granted. Choose the folder again.")}
            render()
        }
    }
    private val screenshotPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val context = requireContext()
            try {
                val folder = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, uri)
                if (folder?.name?.equals("Screenshots", ignoreCase = true) != true) {
                    message("Choose the Screenshots folder inside Pictures or DCIM.")
                    return@registerForActivityResult
                }
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                org.kde.kdeconnect.pingora.ScreenshotClipboard.save(context, uri)
                render()
                message("New screenshots are included when you tap Send clipboard.")
            } catch (_: Exception) {
                message("Screenshot access was not granted. Choose the folder again.")
            }
        }
    }

    private fun Int.dp() = (this*resources.displayMetrics.density).toInt()
    private var content: LinearLayout? = null
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        val context=requireContext()
        content=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL; setPadding(20.dp(), 16.dp(), 20.dp(), 24.dp()) }
        return ScrollView(context).apply { addView(content) }
    }
    override fun onViewCreated(view: View, state: Bundle?) {
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, back)
    }
    override fun onResume() {
        super.onResume()
        if (content?.childCount == 0 || lastLiveState != liveState() || page == 3) render()
        back.isEnabled = page == 2 || showActivity
        if (page == 3) {
            val context = requireContext().applicationContext
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) { WidgetPreviews.register(context) }
            return
        }
        org.kde.kdeconnect.pingora.PingoraNotificationListener.ensureConnected(requireContext())
        selectedPeer?.let { KdeConnect.getInstance().devices[it]?.getPlugin<BridgePlugin>() }?.apply {
            if (laptopStatusAt == 0L || android.os.SystemClock.elapsedRealtime() - laptopStatusAt >= 30_000L) {
                if (canSend("battery")) send("battery_request", JSONObject())
                requestLaptopStatus()
            }
        }
        handler.removeCallbacks(refreshStatus)
        handler.post(refreshStatus)
    }
    override fun onPause() {
        back.isEnabled = false
        handler.removeCallbacks(refreshStatus)
        super.onPause()
    }
    private fun render() {
        val context=requireContext(); val layout=content ?: return; back.isEnabled=isResumed && (page==2 || showActivity); layout.removeAllViews(); connectionLabel=null; batteryLabel=null;telemetryLabel=null;syncLabel=null;profileButtons.clear()
        fun text(value:String, heading:Boolean=false): TextView {
            return TextView(context).apply {
                text=value; textSize=if(heading) 20f else 15f
                if(heading) setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, (12*resources.displayMetrics.density).toInt(), 0, (8*resources.displayMetrics.density).toInt())
                layout.addView(this)
            }
        }
        fun button(label: String, enabled: Boolean = true, action: () -> Unit) {
            addAction(layout, label, enabled = enabled, run = action)
        }
        val devices = KdeConnect.getInstance().devices.values.filter { it.isPaired }
        val current = devices.firstOrNull { it.deviceId == selectedPeer }
            ?: devices.firstOrNull { it.isReachable } ?: devices.firstOrNull()
        selectedPeer = current?.deviceId
        if ((page == 0 && !showActivity) || page == 2) {
            renderDashboard(layout, current, page == 2, devices)
            lastLiveState = liveState()
            return
        }
        if (showActivity) {
            addHomeBackAction(layout)
        } else {
            text("Settings", true)
        }
        lastLiveState=liveState()
        if(page==3) {
        if (devices.size > 1) button("Switch laptop") { chooseLaptop(devices) }
        val savedDevices=devices.filter {!it.isReachable}
        if(savedDevices.isNotEmpty()) button("Saved laptops (${savedDevices.size})") {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(context).setTitle("Saved offline laptops")
                .setItems(savedDevices.map {"${it.name} · ${it.deviceId.takeLast(6)}"}.toTypedArray()) {_,index ->
                    val saved=savedDevices[index]
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(context).setTitle("Forget ${saved.name}?")
                        .setMessage("Remove only the offline identity ending ${saved.deviceId.takeLast(6)}. Your connected laptop is kept.")
                        .setPositiveButton("Forget") {_,_->saved.unpair();selectedPeer=null;render()}.setNegativeButton("Cancel",null).show()
                }.show()
        }
        text("Home screen widgets",true)
        button("Widget opacity") { org.kde.kdeconnect.pingora.WidgetAppearance.show(context) }
        button("Clipboard laptop") {
            startActivity(Intent(context, org.kde.kdeconnect.pingora.ClipboardSendActivity::class.java)
                .setAction(org.kde.kdeconnect.pingora.ClipboardSendActivity.CHOOSE_LAPTOP))
        }
        text("Screenshots", true)
        text("Choose your Screenshots folder to include a recent capture when you tap Send clipboard. The capture must be newer than your clipboard and taken within the last 10 minutes. Images require an updated Pingly app running in a desktop session.")
        button("Choose Screenshots folder") {
            screenshotPicker.launch(android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3APictures%2FScreenshots"))
        }
        if (org.kde.kdeconnect.pingora.ScreenshotClipboard.folder(context) != null) {
            button("Stop including screenshots") {
                org.kde.kdeconnect.pingora.ScreenshotClipboard.save(context, null)
                render()
            }
        }
        if(android.os.Build.VERSION.SDK_INT>=26) {
            button("Add devices widget") { WidgetPreviews.pin(context, WidgetPreviews.Kind.DEVICES) }
            button("Add clipboard widget") { WidgetPreviews.pin(context, WidgetPreviews.Kind.CLIPBOARD) }
            button(getString(R.string.pingora_file_send_add_widget)) { WidgetPreviews.pin(context, WidgetPreviews.Kind.SEND_FILE) }
        }
        button("Advanced network addresses") { startActivity(Intent(context, CustomDevicesActivity::class.java)) }
        button(getString(R.string.pingly_tailnet_title)) { openTailscaleSetup() }
        button("Connection & Android permissions") {(activity as? MainActivity)?.openPingoraPage("health")}
        text("Permissions & folders", true)
        text("Sharing features start enabled. Android still needs your approval for notification access and folders.")
        button("Notification access settings") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        val apps=linkedMapOf("com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp Business", "com.instagram.android" to "Instagram", "com.google.android.gm" to "Gmail")
        Telephony.Sms.getDefaultSmsPackage(context)?.let { apps[it]="Default SMS app notifications" }
        text("Phone apps to share")
        apps.forEach { (pkg,label)-> layout.addView(CheckBox(context).apply {
            text=label; isChecked=pkg in SharingPolicy.apps(context)
            setOnCheckedChangeListener { _,enabled-> val chosen=SharingPolicy.apps(context).toMutableSet(); if(enabled) chosen.add(pkg) else chosen.remove(pkg); SharingPolicy.preferences(context).edit {putStringSet("phone_apps",chosen)}; KdeConnect.getInstance().devices.values.forEach {it.getPlugin<BridgePlugin>()?.policyChanged()} }
        }) }
        if(android.os.Build.VERSION.SDK_INT>=30) {
            text(if(android.os.Environment.isExternalStorageManager()) "Phone storage browsing is available (read-only)." else "Allow storage access to browse phone folders from your laptop.")
            button("Phone storage access") {startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,android.net.Uri.parse("package:${context.packageName}")))}
        }
        button("Choose a read-only shared folder") {folderPicker.launch(null)}
        val selectedRoots=try {JSONObject(SharingPolicy.preferences(context).getString("folder_roots","{}").orEmpty())}catch(_:Exception){JSONObject()}
        selectedRoots.keys().asSequence().toList().forEach {root->
            val name=try {androidx.documentfile.provider.DocumentFile.fromTreeUri(context,android.net.Uri.parse(selectedRoots.getString(root)))?.name}catch(_:Exception){null}
            button("Revoke folder: ${name ?: "Shared folder"}") {
                SharingPolicy.revokeFolder(context,root)
                KdeConnect.getInstance().devices.values.forEach {it.getPlugin<BridgePlugin>()?.files?.prune()}
                render()
            }
        }
        }
        if(current==null) {
            button("Find devices") { (activity as? MainActivity)?.openPingoraPage("devices") }
            return
        }
        for(device in listOf(current)) {
            val bridge=device.getPlugin<BridgePlugin>()
            if(page==3) {
            val preferences=SharingPolicy.preferences(context)
            for(feature in listOf("paused","notifications","clipboard","files","folders","battery","ring","slumber","power")) {
                layout.addView(CheckBox(context).apply {
                    text=if(feature=="paused") "Pause sharing" else "Allow $feature"
                    isChecked=preferences.getBoolean("${device.deviceId}.$feature",feature != "paused")
                    setOnCheckedChangeListener {_,enabled-> SharingPolicy.set(context,device.deviceId,feature,enabled); device.getPlugin<BridgePlugin>()?.policyChanged() }
                })
            }
            }
            if (showActivity) {
            text("Transfers & links", true)
            if(bridge?.files?.snapshot().isNullOrEmpty() && bridge?.receivedLinks().isNullOrEmpty())
                text("No transfers or received links yet.")
            bridge?.files?.snapshot()?.forEach {offer->
                text(offer.name)
                val stateLabel=when(offer.state) {
                    "approval_required" -> "Waiting for your approval"
                    "waiting_for_approval" -> "Waiting for your laptop to accept"
                    "sending" -> "Sending"
                    "receiving" -> "Receiving"
                    "saved" -> "Saved on this phone"
                    "sent" -> "Sent to your laptop"
                    else -> "Transfer stopped"
                }
                text("$stateLabel · ${android.text.format.Formatter.formatShortFileSize(context,offer.received)} / ${android.text.format.Formatter.formatShortFileSize(context,offer.size)}")
                if(offer.state=="approval_required") button("Accept ${offer.name}") {Thread {bridge.files.accept(offer.id)}.start();message("Transfer accepted. Refresh to check progress.")}
                if(offer.state=="saved") button("Open saved ${offer.name}") {
                    try {bridge.files.savedUri(offer.id)?.let {uri->startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,java.net.URLConnection.guessContentTypeFromName(offer.name) ?: "application/octet-stream").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))}}catch(_:Exception){message("No app can open this file. It remains saved in Pingly.")}
                }
                if(offer.state in setOf("approval_required","waiting_for_approval","sending","receiving")) button("Reject or cancel ${offer.name}") {bridge.files.reject(offer.id);render()}
            }
            bridge?.receivedLinks()?.forEach {value->
                text(value)
                button("Open received link") {try {if(BridgePlugin.validUrl(value)) startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse(value)))}catch(_:Exception){message("No app could open this link.")}}
            }
            }
        }
        if (!current.isReachable) button("Connection help") {
            (activity as? MainActivity)?.openPingoraPage("health")
        }
    }
    override fun onDestroyView() { handler.removeCallbacks(refreshStatus); snackbar?.dismiss(); snackbar=null; connectionLabel=null; batteryLabel=null;telemetryLabel=null;syncLabel=null;profileButtons.clear(); content=null; super.onDestroyView() }
    private fun openTailscaleSetup() = showTailnetSetup {
        (activity as? MainActivity)?.openPingoraPage("devices")
    }

    private fun addAction(
        parent: LinearLayout,
        title: String,
        enabled: Boolean = true,
        primary: Boolean = false,
        icon: Int = 0,
        run: () -> Unit,
    ): Button {
        val style = if (primary) MaterialR.attr.materialButtonStyle else MaterialR.attr.materialButtonOutlinedStyle
        return Button(parent.context, null, style).apply {
            text = title
            isAllCaps = false
            isEnabled = enabled
            minimumHeight = 52.dp()
            cornerRadius = 12.dp()
            if (icon != 0) {
                setIconResource(icon)
                iconSize = 18.dp()
                iconPadding = 8.dp()
                iconGravity = Button.ICON_GRAVITY_TEXT_START
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6.dp() }
            parent.addView(this)
            setOnClickListener { run() }
        }
    }

    private fun openHomePage(destination: Int, transfers: Boolean = false) {
        page = destination
        showActivity = transfers
        render()
        (view as? ScrollView)?.scrollTo(0, 0)
    }

    private fun addHomeBackAction(parent: LinearLayout) {
        addAction(parent, "Back to Home", icon = R.drawable.ic_pingly_back_24) { openHomePage(0) }
            .layoutParams = LinearLayout.LayoutParams(-2, -2)
    }

    private fun chooseLaptop(devices: List<Device>) {
        val sorted = devices.sortedWith(compareBy({ !it.isReachable }, { it.name.lowercase() }, { it.deviceId }))
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle("Choose a laptop")
            .setItems(sorted.map {
                val status = if (it.isReachable) "Connected" else "Saved offline"
                "${it.name} · $status · ${it.deviceId.takeLast(6)}"
            }.toTypedArray()) { _, index ->
                val laptop = sorted[index]
                selectedPeer = laptop.deviceId
                laptop.getPlugin<BridgePlugin>()?.requestLaptopStatus()
                render()
            }.show()
    }

    private fun connectionStatus(peer: Device?, bridge: BridgePlugin?) = when {
        peer == null -> "No laptop paired"
        !peer.isReachable -> "Offline · Showing saved readings"
        SharingPolicy.preferences(requireContext()).getBoolean("${peer.deviceId}.paused", false) ->
            "Sharing paused · Resume in Settings."
        bridge?.isReady != true -> "Connecting to laptop…"
        else -> peer.connectionLabel
    }

    private fun renderDashboard(
        root: LinearLayout,
        peer: Device?,
        details: Boolean,
        devices: List<Device>,
    ) {
        val context = root.context
        val bridge = peer?.getPlugin<BridgePlugin>()
        val border = MaterialColors.getColor(root, MaterialR.attr.colorOutlineVariant)
        val muted = MaterialColors.getColor(root, MaterialR.attr.colorOnSurfaceVariant)
        val slate = MaterialColors.getColor(root, MaterialR.attr.colorOnSurface)
        val raised = MaterialColors.getColor(root, MaterialR.attr.colorSurfaceContainerHighest)
        val wideActions = resources.configuration.screenWidthDp >= 360 &&
            resources.configuration.fontScale <= 1.2f
        fun label(
            parent: LinearLayout,
            value: String,
            size: Float = 15f,
            bold: Boolean = false,
            secondary: Boolean = false,
        ) = TextView(context).apply {
            text = value
            textSize = size
            setTextColor(if (secondary) muted else slate)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            parent.addView(this, LinearLayout.LayoutParams(-1, -2))
        }

        fun group(): LinearLayout {
            val card = MaterialCardView(context).apply {
                radius = 18.dp().toFloat()
                strokeWidth = 1.dp()
                strokeColor = border
                cardElevation = 0f
                setCardBackgroundColor(MaterialColors.getColor(root, MaterialR.attr.colorSurface))
            }
            root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 12.dp() })
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16.dp(), 16.dp(), 16.dp(), 16.dp())
                card.addView(this)
            }
        }

        fun row(parent: LinearLayout) = LinearLayout(context).apply {
            orientation = if (wideActions) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6.dp() })
        }

        fun finishRow(row: LinearLayout) {
            if (!wideActions) return
            row.gravity = Gravity.CENTER_VERTICAL
            for (index in 0 until row.childCount) {
                val child = row.getChildAt(index)
                child.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) marginStart = 8.dp()
                }
                if (child is Button) {
                    child.setPaddingRelative(10.dp(), child.paddingTop, 10.dp(), child.paddingBottom)
                }
            }
        }

        if (details) {
            addHomeBackAction(root)
            label(root, "Laptop details", 23f, bold = true).setPadding(0, 12.dp(), 0, 0)
        }
        val summary = group()
        if (peer == null) {
            label(summary, getString(R.string.pairing_setup_title), 20f, bold = true)
            label(summary, getString(R.string.home_pairing_hint), secondary = true)
            addAction(summary, getString(R.string.home_pair_laptop), primary = true) {
                (activity as? MainActivity)?.openPingoraPage("devices")
            }
            addAction(summary, getString(R.string.pingly_tailnet_title)) { openTailscaleSetup() }
            return
        }

        val saved = org.kde.kdeconnect.pingora.LaptopTelemetry.read(context, peer.deviceId)
        label(summary, peer.name, 21f, bold = true)
        connectionLabel = label(summary, connectionStatus(peer, bridge), 13f, secondary = true)
        val level = saved.data.optJSONObject("battery")?.optInt("level", -1) ?: -1
        val metrics = row(summary)
        val battery = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val usage = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        metrics.addView(battery)
        metrics.addView(usage)
        label(battery, "Laptop battery", 12f, secondary = true)
        batteryLabel = label(battery, if (level in 0..100) "$level%" else "—", 32f, bold = true)
        telemetryLabel = label(
            usage,
            org.kde.kdeconnect.pingora.LaptopWidget.metrics(saved.data).replace(" · ", "\n"),
            15f,
            bold = true,
        )
        finishRow(metrics)
        syncLabel = label(summary, saved.age(), 12f, secondary = true)
        if (details) {
            val profile = saved.data.optString("power_profile")
            addAction(summary, "Refresh status", enabled = peer.isReachable, icon = R.drawable.ic_pingly_refresh_24) {
                bridge?.requestLaptopStatus()
                message("Requesting a fresh laptop reading…")
            }
            val profiles = group()
            label(profiles, "Power profile", 17f, bold = true)
            val fresh = bridge?.isReady == true && bridge.laptopStatusAt > 0 &&
                android.os.SystemClock.elapsedRealtime() - bridge.laptopStatusAt in 0..90_000
            val available = saved.data.optJSONArray("power_profiles")
            val profileList = (0 until (available?.length() ?: 0)).map { available!!.optString(it) }
            val selectedFill = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
                intArrayOf(raised, android.graphics.Color.TRANSPARENT),
            )
            val selectedStroke = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
                intArrayOf(MaterialColors.getColor(root, MaterialR.attr.colorOutline), border),
            )
            for ((value, icon) in listOf(
                "power-saver" to R.drawable.ic_pingly_saver_24,
                "balanced" to R.drawable.ic_pingly_balanced_24,
                "performance" to R.drawable.ic_pingly_performance_24,
            )) {
                profileButtons[value] = addAction(profiles,
                    org.kde.kdeconnect.pingora.LaptopWidget.profileLabel(value),
                    enabled = fresh && bridge?.canSend("power") == true && value in profileList,
                    icon = icon) {
                    if (bridge?.send("power_profile", JSONObject().put("value", value)) == true) {
                        message("Requested profile. Waiting for the laptop to confirm.")
                    }
                }.apply {
                    backgroundTintList = selectedFill
                    strokeColor = selectedStroke
                    isSelected = value == profile
                }
            }
            val actions = group()
            label(actions, "Device actions", 17f, bold = true)
            val ringing = row(actions)
            addAction(ringing, "Ring laptop", enabled = bridge?.canSend("ring") == true && peer.isReachable) {
                bridge?.send("ring", JSONObject())
            }
            addAction(ringing, "Stop ringing") { bridge?.send("ring_stop", JSONObject()) }
            finishRow(ringing)
            addAction(actions, "Activate Slumber", enabled = fresh && bridge?.canSend("slumber") == true) {
                com.google.android.material.dialog.MaterialAlertDialogBuilder(context).setTitle("Activate Slumber?")
                    .setMessage("This locks your laptop and switches its displays off.")
                    .setPositiveButton("Activate") { _, _ -> bridge?.send("slumber_activate", JSONObject()) }
                    .setNegativeButton("Cancel", null).show()
            }
            val lid = group()
            label(lid, "When the lid closes", 17f, bold = true)
            label(lid, "Changes what happens the next time you close the lid.", 13f, secondary = true)
            val lidActions = row(lid)
            for (value in listOf("sleep", "slumber")) {
                addAction(lidActions, value.replaceFirstChar { it.uppercase() },
                    enabled = fresh && bridge?.canSend("slumber") == true &&
                        saved.data.optJSONObject("slumber")?.optBoolean("lid_control") == true) {
                    bridge?.send("slumber_lid", JSONObject().put("value", value))
                    message("Requested lid mode: $value")
                }
            }
            finishRow(lidActions)
        } else {
            val laptopActions = row(summary)
            addAction(laptopActions, "Laptop details", icon = R.drawable.ic_pingly_forward_24) {
                openHomePage(2)
            }
            if (devices.size > 1) addAction(laptopActions, "Switch laptop", icon = R.drawable.ic_pingly_swap_24) { chooseLaptop(devices) }
            finishRow(laptopActions)
            val sharing = group()
            label(sharing, "Send to laptop", 17f, bold = true)
            addAction(sharing, "Send clipboard", primary = true, icon = R.drawable.ic_pingly_clipboard_24) {
                sendClipboardFrom(requireActivity())
            }
            addAction(sharing, "Send file", enabled = bridge?.canSend("files") == true && peer.isReachable,
                icon = R.drawable.ic_pingly_file_24) {
                filePicker.launch(arrayOf("*/*"))
            }
            addAction(root, "Transfers & links") { openHomePage(0, transfers = true) }
            if (!peer.isReachable || bridge?.isReady != true) addAction(root, "Connection help") {
                (activity as? MainActivity)?.openPingoraPage("health")
            }
        }
    }
}

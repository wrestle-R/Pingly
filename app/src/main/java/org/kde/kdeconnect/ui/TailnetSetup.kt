/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.ui

import android.os.Build
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.setPadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.kde.kdeconnect.pingora.EmbeddedTailnet
import org.kde.kdeconnect.pingora.EmbeddedTailnet.Status
import org.kde.kdeconnect_tp.R

internal fun Fragment.showTailnetSetup(onPairingReady: () -> Unit) {
    val context = requireContext()
    val field = TextInputEditText(context).apply {
        isSingleLine = true
        isSaveEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        transformationMethod = PasswordTransformationMethod.getInstance()
    }
    val input = TextInputLayout(context).apply {
        hint = getString(R.string.pingly_tailnet_setup_code)
        addView(field)
    }
    val description = TextView(context).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding((24 * resources.displayMetrics.density).roundToInt())
        addView(description)
        addView(input)
    }
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(R.string.pingly_tailnet_title)
        .setView(body)
        .setNegativeButton(android.R.string.cancel, null)
        .setNeutralButton(R.string.pingly_tailnet_disconnect, null)
        .setPositiveButton(R.string.pingly_tailnet_connect, null)
        .show()
    val action = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
    val disconnect = dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)
    disconnect.setOnClickListener { EmbeddedTailnet.stop(context, userRequested = true) }
    action.setOnClickListener {
        val code = field.text?.toString().orEmpty()
        if (code.length > 8192) {
            input.error = getString(R.string.pingly_tailnet_invalid_code)
        } else {
            input.error = null
            EmbeddedTailnet.connect(context, code)
            field.text?.clear()
        }
    }
    val updates = viewLifecycleOwner.lifecycleScope.launch {
        EmbeddedTailnet.status.collect { status ->
            if (status == Status.PAIR_READY) {
                EmbeddedTailnet.acknowledgePairing()
                dialog.dismiss()
                onPairingReady()
                return@collect
            }
            val connected = status == Status.CONNECTED || status == Status.PAIR_UNAVAILABLE
            description.setText(when (status) {
                Status.DISCONNECTED -> R.string.pingly_tailnet_setup_help
                Status.CONNECTING -> R.string.pingly_tailnet_connecting
                Status.CONNECTED, Status.PAIR_READY -> R.string.pingly_tailnet_connected
                Status.PAIR_UNAVAILABLE -> R.string.pingly_tailnet_pair_unavailable
                Status.UNAVAILABLE -> R.string.pingly_tailnet_unavailable
            })
            disconnect.visibility = if (connected) View.VISIBLE else View.GONE
            field.isEnabled = status != Status.CONNECTING
            action.isEnabled = status != Status.CONNECTING
            action.setText(if (connected) R.string.pingly_tailnet_pair else R.string.pingly_tailnet_connect)
        }
    }
    dialog.setOnDismissListener { updates.cancel() }
}

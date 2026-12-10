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

internal fun Fragment.showTailnetSetup() {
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
        .setPositiveButton(R.string.pingly_tailnet_connect, null)
        .show()
    val action = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
    action.setOnClickListener {
        if (EmbeddedTailnet.status.value == Status.CONNECTED) {
            EmbeddedTailnet.stop(context, userRequested = true)
        } else {
            val code = field.text?.toString().orEmpty()
            if (code.length > 4096) {
                input.error = getString(R.string.pingly_tailnet_invalid_code)
            } else {
                input.error = null
                EmbeddedTailnet.connect(context, code)
                field.text?.clear()
            }
        }
    }
    val updates = viewLifecycleOwner.lifecycleScope.launch {
        EmbeddedTailnet.status.collect { status ->
            val connected = status == Status.CONNECTED
            description.setText(when (status) {
                Status.DISCONNECTED -> R.string.pingly_tailnet_setup_help
                Status.CONNECTING -> R.string.pingly_tailnet_connecting
                Status.CONNECTED -> R.string.pingly_tailnet_connected
                Status.UNAVAILABLE -> R.string.pingly_tailnet_unavailable
            })
            input.visibility = if (connected) View.GONE else View.VISIBLE
            field.isEnabled = status != Status.CONNECTING
            action.isEnabled = status != Status.CONNECTING
            action.setText(if (connected) R.string.pingly_tailnet_disconnect else R.string.pingly_tailnet_connect)
        }
    }
    dialog.setOnDismissListener { updates.cancel() }
}

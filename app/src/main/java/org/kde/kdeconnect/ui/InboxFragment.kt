/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.ui

import com.google.android.material.button.MaterialButton as Button
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.kde.kdeconnect_tp.R

import android.app.KeyguardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.pingora.BridgePlugin
import org.kde.kdeconnect.pingora.LocalInbox

class InboxFragment:Fragment(){
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null
    private var loadGeneration = 0L
    private var rowsView: LinearLayout? = null
    private var searchView: TextInputEditText? = null
    private var surfaceContainerColor = 0
    private var primaryColor = 0

    override fun onCreateView(inflater:LayoutInflater,container:ViewGroup?,state:Bundle?):View{
        val context=requireContext();val layout=LinearLayout(context).apply {orientation=LinearLayout.VERTICAL;val p=(24*resources.displayMetrics.density).toInt();setPadding(p,p,p,p)}
        val search = TextInputEditText(context).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(1024))
            isSingleLine = true
            background = null
            val density = resources.displayMetrics.density
            val horizontalPadding = (16 * density).toInt()
            val verticalPadding = (12 * density).toInt()
            setPaddingRelative(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
        }
        searchView = search
        layout.addView(TextInputLayout(context, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
            hint = getString(R.string.inbox_search_hint)
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            addView(search, LinearLayout.LayoutParams(-1, -2))
        })
        val rows=LinearLayout(context).apply {orientation=LinearLayout.VERTICAL}
        rowsView = rows
        surfaceContainerColor = com.google.android.material.color.MaterialColors.getColor(layout, com.google.android.material.R.attr.colorSurfaceContainer)
        primaryColor = com.google.android.material.color.MaterialColors.getColor(layout, androidx.appcompat.R.attr.colorPrimary)

        layout.addView(Button(context).apply {isAllCaps=false; text="Refresh inbox";setOnClickListener {render()}})
        layout.addView(com.google.android.material.button.MaterialButton(context, null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            setText(R.string.inbox_clear_history)
            setOnClickListener {
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.inbox_clear_history_title)
                    .setMessage(R.string.inbox_clear_history_message)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.inbox_clear_history) { _, _ ->
                        LocalInbox.clear(context)
                        render()
                    }
                    .show()
            }
        })
        layout.addView(rows)
        search.addTextChangedListener {
            if (!isResumed) return@addTextChangedListener
            cancelPendingSearch()
            val next = Runnable { render() }
            pendingSearch = next
            mainHandler.postDelayed(next, 150)
        }
        return ScrollView(context).apply {addView(layout)}
    }

    private fun cancelPendingSearch() {
        pendingSearch?.let { mainHandler.removeCallbacks(it) }
        pendingSearch = null
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onPause() {
        cancelPendingSearch()
        loadGeneration++
        super.onPause()
    }

    override fun onStop() {
        rowsView?.removeAllViews()
        super.onStop()
    }

    private fun render(){
        val context = context ?: return
        val rows = rowsView ?: return
        cancelPendingSearch()
        val generation = ++loadGeneration
        val query = searchView?.text?.toString().orEmpty()
        val appContext = context.applicationContext
        val keyguard = appContext.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isDeviceLocked != false) {
            rows.removeAllViews()
        }
        val cardRadius = 20 * resources.displayMetrics.density
        val cardMargin = (12 * resources.displayMetrics.density).toInt()
        val cardPadding = (18 * resources.displayMetrics.density).toInt()
        val emptyPadding = (12 * resources.displayMetrics.density).toInt()
        if (rows.childCount == 0) {
            rows.addView(TextView(context).apply {
                text = "Loading saved notifications…"
                setPadding(0, emptyPadding, 0, 0)
            })
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val (healthy, items, locked) = withContext(Dispatchers.IO) {
                LocalInbox.search(appContext, query)
            }
            if (generation != loadGeneration || view == null || !isAdded) return@launch
            if ((keyguard?.isDeviceLocked != false) != locked) {
                render()
                return@launch
            }
            rows.removeAllViews()
            if (!healthy || items.isEmpty()) {
                val message = when {
                    !healthy -> R.string.inbox_storage_error
                    locked -> R.string.inbox_unlock_to_view
                    query.isNotEmpty() -> R.string.inbox_no_matches
                    else -> R.string.inbox_empty
                }
                rows.addView(TextView(context).apply {
                    setText(message)
                    setPadding(0, emptyPadding, 0, 0)
                })
                return@launch
            }
            for(item in items){
                val card=com.google.android.material.card.MaterialCardView(context).apply {
                    radius=cardRadius;strokeWidth=0
                    setCardBackgroundColor(surfaceContainerColor)
                    layoutParams=LinearLayout.LayoutParams(-1,-2).apply {topMargin=cardMargin}
                }
                val itemRows=LinearLayout(context).apply {orientation=LinearLayout.VERTICAL;setPadding(cardPadding,cardPadding,cardPadding,cardPadding)}
                card.addView(itemRows);rows.addView(card)
                itemRows.addView(TextView(context).apply {text="${item.optString("title").ifEmpty {item.optString("sender")}}\n${item.optString("sender").takeIf {it!=item.optString("title")}.orEmpty()}\n${item.optString("app")}";textSize=18f;setPadding(0,24,0,8)})
                val body=TextView(context).apply {text=item.optString("body");maxLines=3;setTextIsSelectable(true)};itemRows.addView(body)
                itemRows.addView(Button(context).apply {isAllCaps=false;strokeWidth=0;backgroundTintList=android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT);setTextColor(primaryColor); text="Expand or collapse";setOnClickListener {body.maxLines=if(body.maxLines==3)Int.MAX_VALUE else 3}})
                val code=Regex("(?:otp|verification|passcode|code)\\D{0,30}(\\d{4,8})\\b",RegexOption.IGNORE_CASE).find(item.optString("body"))?.groupValues?.get(1)
                if(code!=null)itemRows.addView(Button(context).apply {isAllCaps=false;strokeWidth=0;backgroundTintList=android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT);setTextColor(primaryColor); text="Copy code";setOnClickListener {context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Code",code))}})
                if(item.optBoolean("active"))itemRows.addView(Button(context).apply {isAllCaps=false;strokeWidth=0;backgroundTintList=android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT);setTextColor(primaryColor); text="Dismiss source notification";setOnClickListener {
                    val peer=item.optString("peer");LocalInbox.dismiss(context,peer,item.optString("source"),item.optString("version"));KdeConnect.getInstance().devices[peer]?.getPlugin<BridgePlugin>()?.let {LocalInbox.flush(context,peer,it)};render()
                }})
            }
        }
    }

    override fun onDestroyView() {
        cancelPendingSearch()
        loadGeneration++
        rowsView = null
        searchView = null
        super.onDestroyView()
    }
}

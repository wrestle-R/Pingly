/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.google.android.material.appbar.AppBarLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.pingora.AndroidReleaseFeed
import org.kde.kdeconnect.pingora.BridgePlugin
import org.kde.kdeconnect.pingora.SignedUpdate
import org.kde.kdeconnect_tp.R
import org.kde.kdeconnect_tp.databinding.AppUpdateNoticeBinding

internal class AppUpdateNotice(private val activity: MainActivity, appBar: AppBarLayout) : DefaultLifecycleObserver {
    private val context = activity.applicationContext
    private val view = AppUpdateNoticeBinding.inflate(activity.layoutInflater, appBar, false)
    private val feed = AndroidReleaseFeed()
    private val hasPhone = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    private var release: SignedUpdate.Release? = null
    private var staged: SignedUpdate.Staged? = null
    private var check: Job? = null
    private var installing = false

    private val phonePermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) continueInstall() else retry(R.string.app_update_phone_permission)
    }
    private val installPermission = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (SignedUpdate.canInstall(context)) continueInstall() else retry(R.string.app_update_install_permission)
    }
    private val installer = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        retry()
    }

    init {
        appBar.addView(view.root)
        view.updateButton.setOnClickListener { download() }
        activity.lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        if (check?.isActive == true || installing) return
        check = activity.lifecycleScope.launch {
            try {
                // Let the first screen settle before competing for network and disk.
                delay(1500)
                val found = withContext(Dispatchers.IO) { checkRelease(context) }
                if (installing || found == release) return@launch
                release = found
                staged?.file?.delete()
                staged = null
                view.updateStatus.isVisible = false
                view.root.isVisible = found != null
                if (found != null) view.updateTitle.text = activity.getString(R.string.app_update_available, found.version)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep any verified offer usable if the check fails.
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        check?.cancel()
        check = null
    }

    override fun onDestroy(owner: LifecycleOwner) {
        staged?.file?.delete()
        staged = null
    }

    private fun download() {
        val offer = release ?: return
        if (installing) return
        installing = true
        view.updateButton.isEnabled = false
        showStatus(R.string.app_update_downloading)
        activity.lifecycleScope.launch {
            var downloaded: SignedUpdate.Staged? = null
            try {
                if (staged == null) {
                    staged = withContext(Dispatchers.IO) {
                        feed.download(context, offer).also { downloaded = it }
                    }
                }
                activity.lifecycle.withResumed {
                    if (!hasPhonePermission()) phonePermission.launch(Manifest.permission.READ_PHONE_STATE)
                    else continueInstall()
                }
            } catch (cancelled: CancellationException) {
                downloaded?.file?.delete()
                throw cancelled
            } catch (_: Exception) {
                retry(R.string.app_update_download_failed)
            }
        }
    }

    private fun hasPhonePermission(): Boolean = !hasPhone || ContextCompat.checkSelfPermission(
        context, Manifest.permission.READ_PHONE_STATE,
    ) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun canInstallNow(): Boolean {
        val phone = context.getSystemService(TelephonyManager::class.java)
        val calling = hasPhone && phone.callState != TelephonyManager.CALL_STATE_IDLE
        return !calling && KdeConnect.getInstance().devices.values.none { it.getPlugin<BridgePlugin>()?.files?.busy() == true }
    }

    private fun continueInstall() {
        val candidate = staged ?: return
        activity.lifecycleScope.launch {
            try {
                if (!canInstallNow()) {
                    retry(R.string.app_update_busy)
                    return@launch
                }
                if (!SignedUpdate.canInstall(context)) {
                    activity.lifecycle.withResumed {
                        showStatus(R.string.app_update_install_permission)
                        installPermission.launch(SignedUpdate.installPermissionIntent(context))
                    }
                    return@launch
                }
                val intent = withContext(Dispatchers.IO) { SignedUpdate.verifiedInstallIntent(context, candidate) }
                activity.lifecycle.withResumed {
                    if (!canInstallNow()) retry(R.string.app_update_busy)
                    else {
                        view.updateStatus.isVisible = false
                        installer.launch(intent)
                        staged = null // The installer may still need the file after Pingly is destroyed.
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                candidate.file.delete()
                staged = null
                retry(R.string.app_update_install_failed)
            }
        }
    }

    private fun retry(message: Int? = null) {
        installing = false
        view.updateButton.isEnabled = true
        if (message == null) view.updateStatus.isVisible = false else showStatus(message)
    }

    private fun showStatus(message: Int) {
        view.updateStatus.setText(message)
        view.updateStatus.isVisible = true
    }

    private companion object {
        private data class CachedCheck(val release: SignedUpdate.Release?, val refreshAt: Long)

        private var cachedCheck: CachedCheck? = null

        @Synchronized
        private fun checkRelease(context: Context): SignedUpdate.Release? {
            val cached = cachedCheck
            if (cached != null && SystemClock.elapsedRealtime() < cached.refreshAt) return cached.release
            return try {
                val found = AndroidReleaseFeed().check(
                    context.packageName, SignedUpdate.installedVersion(context), SignedUpdate.publicKey(context),
                )
                cachedCheck = CachedCheck(found, SystemClock.elapsedRealtime() + 60 * 60 * 1000L)
                found
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                cachedCheck = CachedCheck(cached?.release, SystemClock.elapsedRealtime() + 5 * 60 * 1000L)
                cached?.release
            }
        }
    }
}

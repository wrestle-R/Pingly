/*
 * SPDX-FileCopyrightText: 2024 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.helpers

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.provider.Settings
import android.text.SpannableStringBuilder
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.kde.kdeconnect.DeviceInfo
import org.kde.kdeconnect.DeviceType
import org.kde.kdeconnect.helpers.security.SslHelper
import org.kde.kdeconnect.plugins.PluginFactory
import java.util.UUID

object DeviceHelper {
    const val PROTOCOL_VERSION = 8

    const val KEY_DEVICE_NAME_PREFERENCE = "device_name_preference"
    private const val KEY_DEVICE_ID_PREFERENCE = "device_id_preference"

    private val NAME_INVALID_CHARACTERS_REGEX = "[\"',;:.!?()\\[\\]<>]".toRegex()
    const val MAX_DEVICE_NAME_LENGTH = 32

    val isTablet: Boolean by lazy {
        val config = Resources.getSystem().configuration
        //This assumes that the values for the screen sizes are consecutive, so XXLARGE > XLARGE > LARGE
        ((config.screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK) >= Configuration.SCREENLAYOUT_SIZE_LARGE)
    }

    val isTv: Boolean by lazy {
        val uiMode = Resources.getSystem().configuration.uiMode
        (uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    }

    val deviceType: DeviceType by lazy {
        if (isTv) {
            DeviceType.TV
        } else if (isTablet) {
            DeviceType.TABLET
        } else {
            DeviceType.PHONE
        }
    }

    fun getDeviceName(context: Context): String {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        preferences.getString(KEY_DEVICE_NAME_PREFERENCE, null)?.let { return it }
        val systemName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            try {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (_: SecurityException) {
                null
            }
        } else {
            null
        }
        return sequenceOf(systemName, Build.MODEL)
            .filterNotNull()
            .map(::filterInvalidCharactersFromDeviceNameAndLimitLength)
            .firstOrNull { it.isNotBlank() }
            ?: "Android"
    }

    fun setDeviceName(context: Context, name: String) {
        val filteredName = filterInvalidCharactersFromDeviceNameAndLimitLength(name)
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        preferences.edit { putString(KEY_DEVICE_NAME_PREFERENCE, filteredName) }
    }

    fun initializeDeviceId(context: Context) {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        val deviceId = preferences.getString(KEY_DEVICE_ID_PREFERENCE, "")!!
        if (DeviceInfo.isValidDeviceId(deviceId)) {
            return // We already have an ID
        }
        val deviceName = UUID.randomUUID().toString().replace("-", "")
        preferences.edit { putString(KEY_DEVICE_ID_PREFERENCE, deviceName) }
    }

    fun getDeviceId(context: Context): String {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        return preferences.getString(KEY_DEVICE_ID_PREFERENCE, null)!!
    }

    fun getDeviceInfo(context: Context): DeviceInfo {
        return DeviceInfo(
            getDeviceId(context),
            SslHelper.certificate,
            if (org.kde.kdeconnect_tp.BuildConfig.DEBUG) getDeviceName(context).take(18) + " · development" else getDeviceName(context),
            deviceType,
            PROTOCOL_VERSION,
            PluginFactory.incomingCapabilities,
            PluginFactory.outgoingCapabilities
        )
    }

    fun filterInvalidCharactersFromDeviceNameAndLimitLength(input: String): String = filterInvalidCharactersFromDeviceName(input).trim().take(MAX_DEVICE_NAME_LENGTH)

    fun filterInvalidCharactersFromDeviceName(input: String): String = input.replace(NAME_INVALID_CHARACTERS_REGEX, "")

    /** Display hints for same-name devices. Pairing and routing continue to use the full ID. */
    internal fun duplicateDeviceLabels(namesById: Map<String, String>): Map<String, String> =
        buildMap {
            for (group in namesById.entries.groupBy { it.value.trim().lowercase() }.values) {
                if (group.size < 2) continue
                val suffixCounts = group.groupingBy { it.key.takeLast(6) }.eachCount()
                for ((id) in group) {
                    val suffix = id.takeLast(6)
                    put(id, if (suffixCounts[suffix] == 1) suffix else id)
                }
            }
        }

    /**
     * Filter implementation suitable for [android.text.InputFilter].
     * Returns null if no characters are stripped to accept the replacement as-is
     * and avoid breaking IME composing state/spans (which causes text duplication in Gboard/Samsung Keyboard).
     */
    fun filterDeviceNameInput(source: CharSequence, start: Int, end: Int): CharSequence? {
        val input = source.subSequence(start, end)
        val matches = NAME_INVALID_CHARACTERS_REGEX.findAll(input).toList()
        if (matches.isEmpty()) return null
        return SpannableStringBuilder(input).apply {
            matches.asReversed().forEach { delete(it.range.first, it.range.last + 1) }
        }
    }

}

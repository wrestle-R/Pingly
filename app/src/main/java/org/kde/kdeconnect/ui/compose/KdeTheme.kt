/*
 * SPDX-FileCopyrightText: 2024 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.ui.compose

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.res.colorResource
import org.kde.kdeconnect_tp.R

@Composable
fun KdeTheme(context : Context, content: @Composable () -> Unit) {
    val base = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    val primary = colorResource(R.color.pingora_primary)
    val onPrimary = colorResource(R.color.pingora_on_primary)
    val background = colorResource(R.color.pingora_background)
    val surface = colorResource(R.color.pingora_surface)
    val control = colorResource(R.color.pingora_widget_control)
    val raised = colorResource(R.color.pingora_raised)
    val text = colorResource(R.color.pingora_widget_text)
    val muted = colorResource(R.color.pingora_muted)
    val colorScheme = base.copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = raised,
        onPrimaryContainer = text,
        secondary = primary,
        onSecondary = onPrimary,
        secondaryContainer = control,
        onSecondaryContainer = text,
        tertiary = primary,
        onTertiary = onPrimary,
        tertiaryContainer = control,
        onTertiaryContainer = text,
        background = background,
        onBackground = text,
        surface = surface,
        onSurface = text,
        surfaceVariant = control,
        onSurfaceVariant = muted,
        surfaceTint = primary,
        surfaceDim = background,
        surfaceBright = surface,
        surfaceContainerLowest = background,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = control,
        surfaceContainerHighest = raised,
        outline = colorResource(R.color.pingora_outline),
        outlineVariant = colorResource(R.color.pingora_border),
    )
    MaterialTheme(
        colorScheme = colorScheme,
    ) {
        CompositionLocalProvider(LocalContentColor provides colorScheme.onBackground, content = content)
    }
}

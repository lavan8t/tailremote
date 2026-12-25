package com.tailremote.android.ui.theme

import android.content.res.AssetManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Nothing-inspired editorial pairing:
 * - Instrument Serif (22 KB subset) for titles & hero headlines
 * - Geist Sans variable (35 KB subset) for all body, labels & controls
 */
@OptIn(ExperimentalTextApi::class)
private fun geistVariable(
    assets: AssetManager,
    weight: FontWeight,
    wght: Int,
): Font = Font(
    path = "fonts/geist.ttf",
    assetManager = assets,
    weight = weight,
    variationSettings = FontVariation.Settings(FontVariation.weight(wght)),
)

@OptIn(ExperimentalTextApi::class)
private fun buildNothingTypography(assets: AssetManager): Typography {
    val geistFamily = FontFamily(
        geistVariable(assets, FontWeight.Normal, 400),
        geistVariable(assets, FontWeight.Medium, 500),
        geistVariable(assets, FontWeight.SemiBold, 600),
        geistVariable(assets, FontWeight.Bold, 700),
    )
    val serifFamily = FontFamily(
        Font(path = "fonts/instrument_serif.ttf", assetManager = assets, weight = FontWeight.Normal),
    )

    return Typography(
        displayLarge = TextStyle(fontFamily = serifFamily, fontWeight = FontWeight.Normal, fontSize = 38.sp, lineHeight = 42.sp, letterSpacing = (-0.2).sp),
        displayMedium = TextStyle(fontFamily = serifFamily, fontWeight = FontWeight.Normal, fontSize = 34.sp, lineHeight = 38.sp, letterSpacing = (-0.2).sp),
        displaySmall = TextStyle(fontFamily = serifFamily, fontWeight = FontWeight.Normal, fontSize = 30.sp, lineHeight = 34.sp),
        headlineLarge = TextStyle(fontFamily = serifFamily, fontWeight = FontWeight.Normal, fontSize = 30.sp, lineHeight = 34.sp),
        headlineMedium = TextStyle(fontFamily = serifFamily, fontWeight = FontWeight.Normal, fontSize = 26.sp, lineHeight = 30.sp),
        headlineSmall = TextStyle(fontFamily = serifFamily, fontWeight = FontWeight.Normal, fontSize = 26.sp, lineHeight = 30.sp),
        titleLarge = TextStyle(fontFamily = serifFamily, fontWeight = FontWeight.Normal, fontSize = 30.sp, lineHeight = 34.sp, letterSpacing = 0.sp),
        titleMedium = TextStyle(fontFamily = geistFamily, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp),
        titleSmall = TextStyle(fontFamily = geistFamily, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.8.sp),
        bodyLarge = TextStyle(fontFamily = geistFamily, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 21.sp),
        bodyMedium = TextStyle(fontFamily = geistFamily, fontWeight = FontWeight.Normal, fontSize = 13.5.sp, lineHeight = 19.sp),
        bodySmall = TextStyle(fontFamily = geistFamily, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
        labelLarge = TextStyle(fontFamily = geistFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp),
        labelMedium = TextStyle(fontFamily = geistFamily, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
        labelSmall = TextStyle(fontFamily = geistFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp),
    )
}

private val NothingColorScheme = darkColorScheme(
    // Muted matte Nothing crimson (calmer on OLED black)
    primary = Color(0xFFC2464B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF2B1416),
    onPrimaryContainer = Color(0xFFF0C7C9),
    secondary = Color(0xFFE5E5E5),
    onSecondary = Color(0xFF000000),
    secondaryContainer = Color(0xFF282828),
    onSecondaryContainer = Color(0xFFFFFFFF),
    tertiary = Color(0xFFC2464B),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFF241113),
    onTertiaryContainer = Color(0xFFF0C7C9),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF2F2F2),
    surface = Color(0xFF000000),
    onSurface = Color(0xFFF2F2F2),
    surfaceVariant = Color(0xFF1F1F1F),
    onSurfaceVariant = Color(0xFF9C9C9C),
    surfaceContainerLowest = Color(0xFF0A0A0A),
    surfaceContainerLow = Color(0xFF141414),
    surfaceContainer = Color(0xFF1A1A1A),
    surfaceContainerHigh = Color(0xFF222222),
    surfaceContainerHighest = Color(0xFF2C2C2C),
    outline = Color(0xFF3E3E3E),
    outlineVariant = Color(0xFF242424),
    error = Color(0xFFD96459),
    onError = Color(0xFF000000),
    errorContainer = Color(0xFF2B1416),
    onErrorContainer = Color(0xFFF0C7C9),
)

/**
 * Compact Nothing OS-style toggle switch (36x20dp pill, 16dp thumb filling the track).
 * Used where stock M3 Expressive Switch is wider than the requested Nothing geometry.
 */
@Composable
fun NothingSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val trackColor by animateColorAsState(
        targetValue = if (checked) Color(0xFFF2F2F2) else Color.Transparent,
        animationSpec = tween(160),
        label = "nothingSwitchTrack",
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) Color(0xFFF2F2F2) else Color(0xFF666666),
        animationSpec = tween(160),
        label = "nothingSwitchBorder",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) Color(0xFF000000) else Color(0xFFBDBDBD),
        animationSpec = tween(160),
        label = "nothingSwitchThumb",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 16.dp else 0.dp,
        animationSpec = tween(160),
        label = "nothingSwitchOffset",
    )

    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.4f)
            .size(width = 36.dp, height = 20.dp)
            .clip(CircleShape)
            .background(trackColor)
            .border(width = 1.25.dp, color = borderColor, shape = CircleShape)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(2.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(16.dp)
                .clip(CircleShape)
                .background(thumbColor),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TailRemoteTheme(
    hapticsEnabled: Boolean = true,
    hapticsStrength: HapticStrength = HapticStrength.STRONG,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val typography = remember(context.assets) { buildNothingTypography(context.assets) }
    val haptics = remember(view, context) { TailRemoteHaptics(view, context) }.also {
        it.enabled = hapticsEnabled
        it.strength = hapticsStrength
    }

    CompositionLocalProvider(LocalTailRemoteHaptics provides haptics) {
        MaterialExpressiveTheme(
            colorScheme = NothingColorScheme,
            typography = typography,
            motionScheme = MotionScheme.expressive(),
            content = content,
        )
    }
}

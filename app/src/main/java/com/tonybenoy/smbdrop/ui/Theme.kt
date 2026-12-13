package com.tonybenoy.smbdrop.ui

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tonybenoy.smbdrop.transfer.Conditions
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import androidx.compose.foundation.border

val SuccessLight = Color(0xFF1F9D66); val SuccessDark = Color(0xFF4CC38A)
val WarnLight = Color(0xFFC98A00); val WarnDark = Color(0xFFF2B33D)
val ErrLight = Color(0xFFD83A3A); val ErrDark = Color(0xFFFF6B6B)

data class Glass(val realBlur: Boolean, val reduced: Boolean, val off: Boolean, val hazeState: HazeState, val dark: Boolean)
val LocalGlass = compositionLocalOf<Glass> { error("no glass") }

/** Standard corner radius for cards and tiles (name kept from the old, rounder design). */
val Shapes28 = RoundedCornerShape(16.dp)
val Pill = RoundedCornerShape(50)

@Composable
fun SmbTheme(theme: String, glassMode: String, language: String = "system", content: @Composable () -> Unit) {
    SideEffect { I18n.lang = language }
    val ctx = LocalContext.current
    val dark = when (theme) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
    val accentLight = Color(0xFF3D7BFF); val accentDark = Color(0xFF7AA5FF)
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme(primary = accentDark, background = Color(0xFF0E1015), surface = Color(0xFF0E1015),
            onBackground = Color(0xFFF2F4F8), onSurface = Color(0xFFF2F4F8))
        else -> lightColorScheme(primary = accentLight, background = Color(0xFFF6F7FB), surface = Color(0xFFF6F7FB),
            onBackground = Color(0xFF0E1015), onSurface = Color(0xFF0E1015))
    }
    val am = ctx.getSystemService(ActivityManager::class.java)
    val canBlur = Build.VERSION.SDK_INT >= 31 && !am.isLowRamDevice && !Conditions.powerSave(ctx)
    val hz = remember { HazeState() }
    val g = Glass(realBlur = canBlur && glassMode == "full", reduced = glassMode == "reduced" || (!canBlur && glassMode == "full"),
        off = glassMode == "off", hazeState = hz, dark = dark)
    MaterialTheme(colorScheme = scheme, typography = appTypography()) {
        CompositionLocalProvider(LocalGlass provides g) {
            Surface(color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground) { content() }
        }
    }
}

@Composable fun success() = if (LocalGlass.current.dark) SuccessDark else SuccessLight
@Composable fun warning() = if (LocalGlass.current.dark) WarnDark else WarnLight
@Composable fun danger() = if (LocalGlass.current.dark) ErrDark else ErrLight

/** Flat tonal surface (the old glass material is gone). Kept as a modifier so existing call sites stay simple. */
@Composable
fun Modifier.glass(shape: Shape = Shapes28, blur: Dp = 24.dp, strong: Boolean = false): Modifier =
    this.clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)

/** Plain themed background behind every screen. */
@Composable
fun Aurora(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), content = content)
}

val springSpec = spring<Float>(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)

/** Roboto Flex (variable). Display 32/40 semibold, title 20/28 medium, body 16/24, label 13/18 medium. */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
val RobotoFlex = androidx.compose.ui.text.font.FontFamily(
    listOf(400, 500, 600, 700).map { w ->
        androidx.compose.ui.text.font.Font(
            com.tonybenoy.smbdrop.R.font.roboto_flex, androidx.compose.ui.text.font.FontWeight(w),
            variationSettings = androidx.compose.ui.text.font.FontVariation.Settings(
                androidx.compose.ui.text.font.FontVariation.weight(w)),
        )
    }
)

fun appTypography(): Typography {
    val d = Typography()
    fun s(base: androidx.compose.ui.text.TextStyle, size: Int, line: Int, w: Int) =
        base.copy(fontFamily = RobotoFlex, fontSize = size.sp, lineHeight = line.sp, fontWeight = androidx.compose.ui.text.font.FontWeight(w),
            fontFeatureSettings = "tnum")
    return d.copy(
        displayLarge = s(d.displayLarge, 32, 40, 600), displayMedium = s(d.displayMedium, 32, 40, 600), displaySmall = s(d.displaySmall, 28, 36, 600),
        headlineLarge = s(d.headlineLarge, 28, 36, 600), headlineMedium = s(d.headlineMedium, 24, 32, 600), headlineSmall = s(d.headlineSmall, 22, 28, 600),
        titleLarge = s(d.titleLarge, 20, 28, 500), titleMedium = s(d.titleMedium, 18, 24, 500), titleSmall = s(d.titleSmall, 16, 22, 500),
        bodyLarge = s(d.bodyLarge, 16, 24, 400), bodyMedium = s(d.bodyMedium, 14, 20, 400), bodySmall = s(d.bodySmall, 12, 16, 400),
        labelLarge = s(d.labelLarge, 14, 20, 500), labelMedium = s(d.labelMedium, 13, 18, 500), labelSmall = s(d.labelSmall, 11, 16, 500),
    )
}

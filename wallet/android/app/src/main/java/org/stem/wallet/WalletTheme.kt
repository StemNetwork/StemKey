package org.stem.wallet

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Geist = FontFamily(Font(R.font.geist_regular), Font(R.font.geist_semibold, FontWeight.SemiBold))

internal val WalletTypography = Typography().run {
    fun TextStyle.geist() = copy(fontFamily = Geist)
    fun TextStyle.sized(size: Int, leading: Int, weight: FontWeight = FontWeight.Normal) =
        copy(fontFamily = Geist, fontSize = size.sp, lineHeight = leading.sp, fontWeight = weight, letterSpacing = 0.sp)

    copy(
        displayLarge = displayLarge.geist(), displayMedium = displayMedium.geist(), displaySmall = displaySmall.geist(),
        headlineLarge = headlineLarge.sized(34, 42, FontWeight.SemiBold).copy(fontFeatureSettings = "tnum"),
        headlineMedium = headlineMedium.sized(28, 34, FontWeight.SemiBold),
        headlineSmall = headlineSmall.sized(24, 30, FontWeight.SemiBold),
        titleLarge = titleLarge.sized(20, 26, FontWeight.SemiBold),
        titleMedium = titleMedium.sized(16, 22, FontWeight.SemiBold),
        titleSmall = titleSmall.sized(14, 20, FontWeight.SemiBold),
        bodyLarge = bodyLarge.sized(16, 24), bodyMedium = bodyMedium.sized(14, 20), bodySmall = bodySmall.sized(13, 18),
        labelLarge = labelLarge.sized(14, 20, FontWeight.SemiBold),
        labelMedium = labelMedium.sized(12, 16, FontWeight.SemiBold),
        labelSmall = labelSmall.sized(11, 16, FontWeight.SemiBold),
    )
}

private val Dark = darkColorScheme(
    primary = Color(0xFFACC8F7), onPrimary = Color(0xFF12263E),
    primaryContainer = Color(0xFF243B55), onPrimaryContainer = Color(0xFFEDF3FC),
    secondary = Color(0xFFAEC9F6), onSecondary = Color(0xFF12263E),
    secondaryContainer = Color(0xFF243B55), onSecondaryContainer = Color(0xFFEDF3FC),
    tertiary = Color(0xFF91D5B6), onTertiary = Color(0xFF17372D),
    tertiaryContainer = Color(0xFF17372D), onTertiaryContainer = Color(0xFF91D5B6),
    background = Color(0xFF101923), onBackground = Color(0xFFEDF3FC),
    surface = Color(0xFF172331), onSurface = Color(0xFFEDF3FC),
    surfaceVariant = Color(0xFF1E2D3D), onSurfaceVariant = Color(0xFFBBC9DC),
    surfaceTint = Color(0xFFACC8F7),
    inverseSurface = Color(0xFFFFFFFF), inverseOnSurface = Color(0xFF172538),
    inversePrimary = Color(0xFF264E94),
    surfaceDim = Color(0xFF101923), surfaceBright = Color(0xFF172331),
    surfaceContainerLowest = Color(0xFF101923), surfaceContainerLow = Color(0xFF101923),
    surfaceContainer = Color(0xFF172331), surfaceContainerHigh = Color(0xFF1E2D3D),
    surfaceContainerHighest = Color(0xFF243B55),
    outline = Color(0xFF8198B2), outlineVariant = Color(0xFF354759),
    error = Color(0xFFFFB0BA), onError = Color(0xFF432B38),
    errorContainer = Color(0xFF432B38), onErrorContainer = Color(0xFFFFB0BA),
)

private val Light = lightColorScheme(
    primary = Color(0xFF264E94), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDFEAF8), onPrimaryContainer = Color(0xFF172538),
    secondary = Color(0xFF244988), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDFEAF8), onSecondaryContainer = Color(0xFF172538),
    tertiary = Color(0xFF17634A), onTertiary = Color(0xFFE4F2EA),
    tertiaryContainer = Color(0xFFE4F2EA), onTertiaryContainer = Color(0xFF17634A),
    background = Color(0xFFF4F6F9), onBackground = Color(0xFF172538),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF172538),
    surfaceVariant = Color(0xFFECF1F7), onSurfaceVariant = Color(0xFF41556D),
    surfaceTint = Color(0xFF264E94),
    inverseSurface = Color(0xFF172331), inverseOnSurface = Color(0xFFEDF3FC),
    inversePrimary = Color(0xFFACC8F7),
    surfaceDim = Color(0xFFF4F6F9), surfaceBright = Color(0xFFFFFFFF),
    surfaceContainerLowest = Color(0xFFF4F6F9), surfaceContainerLow = Color(0xFFF4F6F9),
    surfaceContainer = Color(0xFFFFFFFF), surfaceContainerHigh = Color(0xFFECF1F7),
    surfaceContainerHighest = Color(0xFFDFEAF8),
    outline = Color(0xFF637790), outlineVariant = Color(0xFFD5DFEB),
    error = Color(0xFFA13646), onError = Color(0xFFFBECEE),
    errorContainer = Color(0xFFFBECEE), onErrorContainer = Color(0xFFA13646),
)

private val WalletShapes = Shapes(
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(12.dp),
)

internal val LocalDarkWallet = staticCompositionLocalOf { true }

@Composable
internal fun StemTheme(dark: Boolean = true, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalDarkWallet provides dark, LocalWalletMotionEnabled provides walletMotionEnabled()) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, typography = WalletTypography,
            shapes = WalletShapes, content = content)
    }
}

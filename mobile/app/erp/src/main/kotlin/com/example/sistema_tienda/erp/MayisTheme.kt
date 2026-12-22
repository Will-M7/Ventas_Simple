package com.example.sistema_tienda.erp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object Mayis {
    val Wine = Color(0xFF6D1A2B)
    val Hover = Color(0xFF541220)
    val Selected = Color(0xFFF5ECEE)
    val Ink = Color(0xFF18181B)
    val Muted = Color(0xFF64646D)
    val Border = Color(0xFFE4E4E7)
    val Background = Color(0xFFF5F5F7)
    val Success = Color(0xFF1E6B50)
    val SuccessBg = Color(0xFFEBF5F1)
    val Warning = Color(0xFF946200)
    val WarningBg = Color(0xFFFBF5E8)
    val Error = Color(0xFF991B1B)
    val ErrorBg = Color(0xFFFBECEC)

    // Material uses primary for every text button and input. Keep those neutral.
    val Light = lightColorScheme(
        primary = Ink, onPrimary = Color.White, primaryContainer = Selected, onPrimaryContainer = Wine,
        secondary = Muted, onSecondary = Color.White, secondaryContainer = Selected, onSecondaryContainer = Wine,
        tertiary = Muted, tertiaryContainer = Background, onTertiaryContainer = Ink,
        background = Background, onBackground = Ink, surface = Color.White, onSurface = Ink,
        surfaceVariant = Background, onSurfaceVariant = Muted, surfaceTint = Color.Transparent,
        surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
        surfaceContainer = Background, surfaceContainerHigh = Background, surfaceContainerHighest = Border,
        outline = Color(0xFF98989F), outlineVariant = Border,
        error = Error, onError = Color.White, errorContainer = ErrorBg, onErrorContainer = Error,
    )
    private val darkPanel = Color(0xFF18181C)
    private val darkText = Color(0xFFF4F4F5)
    private val darkEdge = Color(0xFF27272E)
    private val darkMuted = Color(0xFFB5B5BE)
    val Dark = darkColorScheme(
        primary = darkText, onPrimary = darkPanel, primaryContainer = Color(0xFF45212B), onPrimaryContainer = Color(0xFFF3C2CC),
        secondary = darkMuted, onSecondary = darkPanel, secondaryContainer = Color(0xFF45212B), onSecondaryContainer = Color(0xFFF3C2CC),
        tertiary = darkMuted, tertiaryContainer = darkEdge, onTertiaryContainer = darkText,
        background = Color(0xFF111114), onBackground = darkText, surface = darkPanel, onSurface = darkText,
        surfaceVariant = darkEdge, onSurfaceVariant = darkMuted, surfaceTint = Color.Transparent,
        surfaceContainerLowest = darkPanel, surfaceContainerLow = darkPanel, surfaceContainer = darkPanel,
        surfaceContainerHigh = Color(0xFF202025), surfaceContainerHighest = darkEdge,
        outline = Color(0xFF808089), outlineVariant = darkEdge,
        error = Color(0xFFF8ABAB), onError = Color(0xFF480C0C),
        errorContainer = Color(0xFF411C20), onErrorContainer = Color(0xFFF8B5B5),
    )
}

private fun TextStyle.tabular() = copy(fontFeatureSettings = "tnum")
internal val StoreType = Typography().run {
    copy(
        headlineLarge = headlineLarge.tabular().copy(fontWeight = FontWeight.SemiBold),
        headlineMedium = headlineMedium.tabular(), headlineSmall = headlineSmall.tabular().copy(fontWeight = FontWeight.SemiBold),
        titleLarge = titleLarge.tabular().copy(fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.tabular(), titleSmall = titleSmall.tabular(),
        bodyLarge = bodyLarge.tabular(), bodyMedium = bodyMedium.tabular(), bodySmall = bodySmall.tabular(),
        labelLarge = labelLarge.tabular(), labelMedium = labelMedium.tabular(), labelSmall = labelSmall.tabular(),
    )
}

private val LocalLogo = staticCompositionLocalOf<ImageBitmap?> { null }

@Composable
internal fun MayisTheme(platform: PlatformUi, content: @Composable () -> Unit) {
    val logo by produceState<ImageBitmap?>(null) {
        value = withContext(Dispatchers.IO) {
            Mayis::class.java.getResourceAsStream("/Mayis_Logo.jpeg")?.use { platform.decodeLogo(it.readBytes()) }
        }
    }
    CompositionLocalProvider(LocalLogo provides logo, LocalReducedMotion provides platform.reduceMotion) {
        MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Mayis.Dark else Mayis.Light, typography = StoreType) {
            StoreBackdrop(content)
        }
    }
}

@Composable
internal fun BrandHeading(title: String, compact: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.size(if (compact) 36.dp else 62.dp).clip(CircleShape)
                .background(Mayis.Wine).border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            LocalLogo.current?.let { logo ->
                Image(logo, "Mayis", Modifier.requiredSize(if (compact) 52.dp else 88.dp))
            }
        }
        Text(title, style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium)
    }
}

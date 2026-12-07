package host.vorv.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// The app draws with its own typeface: without this it inherits the phone's decorative
// system font, and every screen is drawn in whatever the owner picked there.
private val AppFont = FontFamily.SansSerif

// #207: no color here. Compose Text resolves a style's color before
// LocalContentColor, so a color baked into every style made Material buttons
// and chips ignore their contentColor (dark onPrimary was replaced by light
// OnBackground). Screens that need muted text set the color where they use it.
private fun style(weight: FontWeight, size: Int, line: Int) =
    TextStyle(fontFamily = AppFont, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp)

val Typography = Typography(
    headlineLarge = style(FontWeight.Bold, 32, 40),
    headlineMedium = style(FontWeight.Bold, 24, 32),
    titleLarge = style(FontWeight.SemiBold, 18, 24),
    titleMedium = style(FontWeight.SemiBold, 16, 22),
    bodyLarge = style(FontWeight.Normal, 16, 24),
    bodyMedium = style(FontWeight.Normal, 14, 20),
    bodySmall = style(FontWeight.Normal, 12, 16),
    labelLarge = style(FontWeight.SemiBold, 14, 20),
    labelMedium = style(FontWeight.Medium, 12, 16),
    labelSmall = style(FontWeight.Medium, 10, 14),
)

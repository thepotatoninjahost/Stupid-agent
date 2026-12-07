package host.vorv.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #207: a color in a Typography style wins over the contentColor a Material
 * component sets, so every default button drew light OnBackground text on the
 * cyan Primary container. The styles must leave color unspecified.
 */
class TypographyPolicyTest {

    private val styles: List<Pair<String, TextStyle>> = listOf(
        "headlineLarge" to Typography.headlineLarge,
        "headlineMedium" to Typography.headlineMedium,
        "titleLarge" to Typography.titleLarge,
        "titleMedium" to Typography.titleMedium,
        "bodyLarge" to Typography.bodyLarge,
        "bodyMedium" to Typography.bodyMedium,
        "bodySmall" to Typography.bodySmall,
        "labelLarge" to Typography.labelLarge,
        "labelMedium" to Typography.labelMedium,
        "labelSmall" to Typography.labelSmall,
    )

    @Test
    fun `no text style carries its own color`() {
        for ((name, style) in styles) {
            assertEquals(
                "$name must let the component choose its content color",
                Color.Unspecified,
                style.color,
            )
        }
    }
}

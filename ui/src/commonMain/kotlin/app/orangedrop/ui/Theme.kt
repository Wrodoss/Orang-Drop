package app.orangedrop.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object OrangeColors {
    val Orange = Color(0xFFF2A66F)
    val OrangeSoft = Color(0xFFF8D4B5)
    val OrangeDeep = Color(0xFFE9975B)
    val OnOrange = Color(0xFF2A1A0C)
    val Background = Color(0xFF212121)
    val Card = Color(0xFF2B2B2B)
    val Raised = Color(0xFF343434)
    val Text = Color(0xFFF1F1F1)
    val Muted = Color(0xFFA5A5A5)
    val Danger = Color(0xFFE88A7A)
    val Track = Color(0xFF444444)
}

@Composable
fun OrangeTheme(content: @Composable () -> Unit) {
    val scheme = darkColorScheme(
        primary = OrangeColors.Orange,
        onPrimary = OrangeColors.OnOrange,
        secondary = OrangeColors.OrangeSoft,
        onSecondary = OrangeColors.OnOrange,
        background = OrangeColors.Background,
        onBackground = OrangeColors.Text,
        surface = OrangeColors.Card,
        onSurface = OrangeColors.Text,
        surfaceVariant = OrangeColors.Raised,
        onSurfaceVariant = OrangeColors.Muted,
        error = OrangeColors.Danger,
        outline = OrangeColors.Track,
    )
    val shapes = Shapes(
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(14.dp),
        large = RoundedCornerShape(20.dp),
    )
    MaterialTheme(colorScheme = scheme, shapes = shapes, content = content)
}

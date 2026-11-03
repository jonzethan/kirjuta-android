package ee.kirjuta.offline.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object K {
    val Bg = Color(0xFF07090C)
    val Surface = Color(0xFF0E1217)
    val Line = Color(0xFF1B222B)
    val Grid = Color(0xFF10151B)
    val Text = Color(0xFFE6EBF0)
    val TextDim = Color(0xFF8893A0)
    val TextFaint = Color(0xFF4A5562)
    val Accent = Color(0xFF5EE6FF)
    val Rec = Color(0xFFFF3347)

    val mono = FontFamily.Monospace

    val label = TextStyle(fontFamily = mono, fontSize = 11.sp, letterSpacing = 2.sp, color = TextDim)
    val stamp = TextStyle(fontFamily = mono, fontSize = 11.sp, color = TextFaint)
    val body = TextStyle(fontSize = 18.sp, lineHeight = 27.sp, color = Text, fontWeight = FontWeight.Normal)
    val clock = TextStyle(fontFamily = mono, fontSize = 40.sp, letterSpacing = 1.sp, color = Text, fontWeight = FontWeight.Light)
}

@Composable
fun KirjutaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = K.Accent,
            background = K.Bg,
            surface = K.Surface,
            onBackground = K.Text,
            onSurface = K.Text,
            error = K.Rec,
        ),
        content = content,
    )
}

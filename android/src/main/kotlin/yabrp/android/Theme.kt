package yabrp.android

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The colours of docs/ui.md, by the same names. Change them there too. */
class Colours(
    val dark: Boolean, val panel: Color, val card: Color, val control: Color, val line: Color, val text: Color, val muted: Color,
    val accent: Color, val onAccent: Color, val accentSoft: Color, val onAccentSoft: Color, val charge: Color, val bad: Color, val badSoft: Color, /** On [bad]. */ val badInk: Color,
    /** The sketch that stands in for the map: its ground and its grid. */
    val ground: Color, val grid: Color,
    /** The road of the plan on a map, with an edge that stands out from every road. */
    val route: Color, val routeEdge: Color, /** Every second part of a trip, so that a stop splits the road. */ val routeNext: Color,
)

val DARK = Colours(
    true, panel = Color(0xFF14161B), card = Color(0xFF24272F), control = Color(0xFF3B404C), line = Color(0xFF3B404C), text = Color(0xFFF1F3F7), muted = Color(0xFFAEB5C2),
    accent = Color(0xFFB7A3FF), onAccent = Color(0xFF1A1430), accentSoft = Color(0xFF352C5C), onAccentSoft = Color(0xFFD9CEFF),
    charge = Color(0xFF5FD0C5), bad = Color(0xFFFF8F87), badSoft = Color(0xFF4A1F20), badInk = Color(0xFF14161B), ground = Color(0xFF1C2A30), grid = Color(0xFF2B3C43), route = Color(0xFF9478FF), routeEdge = Color(0xFFF1ECFF), routeNext = Color(0xFF4A2FB5),
)
val LIGHT = Colours(
    false, panel = Color(0xFFEFF1F5), card = Color(0xFFFFFFFF), control = Color(0xFFDFE2EA), line = Color(0xFFD5D9E2), text = Color(0xFF171A21), muted = Color(0xFF555D6C),
    accent = Color(0xFF5A3FC0), onAccent = Color(0xFFFFFFFF), accentSoft = Color(0xFFE4DDFF), onAccentSoft = Color(0xFF412C94),
    charge = Color(0xFF0C746B), bad = Color(0xFFA8231C), badSoft = Color(0xFFFDE4E2), badInk = Color(0xFFFFFFFF), ground = Color(0xFFD3E2E6), grid = Color(0xFFBDD0D6), route = Color(0xFF5A3FC0), routeEdge = Color(0xFFFFFFFF), routeNext = Color(0xFFA78CFF),
)

fun colours(dark: Boolean) = if (dark) DARK else LIGHT

val LocalColours = staticCompositionLocalOf { DARK }

/** Around the sign of a speed camera and its place on the map. Neither the battery nor a speed limit has this colour. */
val CAMERA_EDGE = Color(0xFFFFA000)

object Type {
    val title = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
    val large = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
    val text = TextStyle(fontSize = 16.sp, lineHeight = 22.sp)
    val strong = text.copy(fontWeight = FontWeight.SemiBold)
    val small = TextStyle(fontSize = 14.sp, lineHeight = 19.sp)
    val tiny = TextStyle(fontSize = 12.sp, lineHeight = 16.sp)
}

/** Material's own parts, such as text fields, take our colours from here. */
@Composable
fun YabrpTheme(dark: Boolean, content: @Composable () -> Unit) {
    val c = colours(dark)
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = c.accent, onPrimary = c.onAccent, primaryContainer = c.accentSoft, onPrimaryContainer = c.onAccentSoft, background = c.panel, onBackground = c.text,
        surface = c.panel, onSurface = c.text, surfaceVariant = c.control, onSurfaceVariant = c.muted, error = c.bad, errorContainer = c.badSoft, onErrorContainer = c.text, outline = c.muted,
    )
    CompositionLocalProvider(LocalColours provides c) {
        MaterialTheme(scheme, typography = Typography(bodyLarge = Type.text)) { CompositionLocalProvider(LocalContentColor provides c.text, content = content) }
    }
}

package app.orcadroid

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Orca's accent (#009688) on neutral greys; Material's defaults tint every surface purple.
private val light = lightColorScheme(
    primary = Color(0xFF009688), onPrimary = Color.White,
    primaryContainer = Color(0xFFB2DFDB), onPrimaryContainer = Color(0xFF00201D),
    secondary = Color(0xFF4A635F), secondaryContainer = Color(0xFFD5ECE8), onSecondaryContainer = Color(0xFF06201C),
    background = Color(0xFFFAFAFA), surface = Color(0xFFFAFAFA), surfaceVariant = Color(0xFFE3E6E5),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF4F5F5), surfaceContainer = Color(0xFFEEF0EF),
    surfaceContainerHigh = Color(0xFFE8EAEA), surfaceContainerHighest = Color(0xFFE2E4E4),
)
private val dark = darkColorScheme(
    primary = Color(0xFF4DB6AC), onPrimary = Color(0xFF003733),
    primaryContainer = Color(0xFF00504A), onPrimaryContainer = Color(0xFFB2DFDB),
    secondary = Color(0xFFB1CCC7), secondaryContainer = Color(0xFF334B47), onSecondaryContainer = Color(0xFFCDE8E3),
    background = Color(0xFF1B1C1C), surface = Color(0xFF1B1C1C), surfaceVariant = Color(0xFF3F4948),
    surfaceContainerLowest = Color(0xFF141515), surfaceContainerLow = Color(0xFF1F2020), surfaceContainer = Color(0xFF242525),
    surfaceContainerHigh = Color(0xFF2E2F2F), surfaceContainerHighest = Color(0xFF393A3A),
)

/** Orca's look: teal accent, light or dark following the system. shortcut: the 3D view keeps its own light colours. */
@Composable
fun OrcaTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) dark else light, content = content)

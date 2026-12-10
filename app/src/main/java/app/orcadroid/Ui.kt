package app.orcadroid

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A row of pill tabs in one rounded track; the selected one fills with the accent. */
@Composable
fun PillTabs(labels: List<String>, selected: Int, modifier: Modifier = Modifier, small: Boolean = false,
             fill: Boolean = false, enabled: Boolean = true, icons: List<String>? = null, onSelect: (Int) -> Unit) {
    val context = LocalContext.current
    Row(modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        labels.forEachIndexed { i, label ->
            val on = i == selected
            val bg by animateColorAsState(if (on) MaterialTheme.colorScheme.primary else Color.Transparent, label = "tab")
            val fg = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
            // An empty label is an icon-only tab: its own width, not a share.
            Box((if (fill && label.isNotEmpty()) Modifier.weight(1f) else Modifier).heightIn(min = if (small) 32.dp else 38.dp).clip(CircleShape).background(bg)
                .clickable(enabled = enabled) { onSelect(i) }.padding(horizontal = if (fill) 8.dp else if (small) 14.dp else 16.dp),
                contentAlignment = Alignment.Center) {
                val style = if (small) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall
                // Orca's tab icon before the label (MainFrame's tab_*_active), in the label's colour.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    icons?.getOrNull(i)?.let { name ->
                        val vector = remember(name, fg) { SvgIcons.get(context, name, fg) }
                        Icon(vector, null, Modifier.size(18.dp), tint = Color.Unspecified)
                    }
                    // Tabs sharing the width shrink their label to fit (large system font, narrow phones) instead of clipping it.
                    if (label.isEmpty()) Unit
                    else if (fill) androidx.compose.foundation.text.BasicText(label, style = style.copy(color = fg), maxLines = 1, softWrap = false,
                        autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = style.fontSize))
                    else Text(label, color = fg, maxLines = 1, softWrap = false, style = style)
                }
            }
        }
    }
}

/** An Orca icon over a small label: the bottom bar's buttons. */
@Composable
fun RowScope.BarItem(icon: String, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface
    val context = LocalContext.current
    val vector = remember(icon, ink) { SvgIcons.get(context, icon, ink) }
    Column(Modifier.widthIn(min = 60.dp).clip(MaterialTheme.shapes.medium).clickable(enabled = enabled, onClick = onClick)
        .padding(horizontal = 6.dp, vertical = 4.dp).alpha(if (enabled) 1f else 0.4f),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(vector, null, Modifier.size(26.dp), tint = Color.Unspecified)
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, textAlign = TextAlign.Center)
    }
}

/** An Orca icon in a round tonal button (File). */
@Composable
fun RoundIconButton(icon: String, label: String, enabled: Boolean = true, size: Dp = 44.dp, selected: Boolean = false, onClick: () -> Unit) {
    val ink = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    val context = LocalContext.current
    val vector = remember(icon, ink) { SvgIcons.get(context, icon, ink) }
    Box(Modifier.size(size).clip(CircleShape).background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest)
        .clickable(enabled = enabled, onClick = onClick).semantics { contentDescription = label }.alpha(if (enabled) 1f else 0.4f),
        contentAlignment = Alignment.Center) {
        Icon(vector, null, Modifier.size(size * 0.48f), tint = Color.Unspecified)
    }
}

/** The tool card's flat tonal button, rounded like the card. */
@Composable
fun TonalButton(modifier: Modifier, enabled: Boolean, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) =
    androidx.compose.material3.FilledTonalButton(onClick, modifier.heightIn(min = 44.dp), enabled, shape = MaterialTheme.shapes.medium,
        colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp), content = content)

/** Stroked line icons Orca has no fitting svg for: chevron and close. */
object LineIcons {
    private fun line(name: String, block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = block).build()
    val ChevronDown = line("down") { moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f) }
    val ChevronUp = line("up") { moveTo(6f, 15f); lineTo(12f, 9f); lineTo(18f, 15f) }
    val ChevronLeft = line("left") { moveTo(15f, 6f); lineTo(9f, 12f); lineTo(15f, 18f) }
    val ChevronRight = line("right") { moveTo(9f, 6f); lineTo(15f, 12f); lineTo(9f, 18f) }
    val Close = line("close") { moveTo(6f, 6f); lineTo(18f, 18f); moveTo(18f, 6f); lineTo(6f, 18f) }
    val More = line("more") { for (x in listOf(6f, 12f, 18f)) { moveTo(x, 12f); lineTo(x + 0.01f, 12f) } }
}

/** A small round icon button for a [LineIcons] glyph. */
@Composable
fun LineIconButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).clip(CircleShape).clickable(enabled = enabled, onClick = onClick).alpha(if (enabled) 1f else 0.4f)
        .semantics { contentDescription = label },
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

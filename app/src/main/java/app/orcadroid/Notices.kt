package app.orcadroid

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * One of Orca's notifications (NotificationManager): its level, the text and the model object it is about (for
 * "Jump to", -1 for none). [plate] is the 0-based plate it came from when several were sliced, else -1.
 */
data class Notice(val level: Level, val text: String, val obj: Int = -1, val plate: Int = -1) {
    /** Orca's levels, most severe first: errors stop printing, serious warnings likely spoil the print. */
    enum class Level(val label: String, val icon: String) { ERROR("Error", "error"), SERIOUS("Serious warning", "warning"), WARNING("Warning", "warning") }

    companion object {
        /** A slice() notice line, "<E|S|W>\t<object>\t<text>". */
        fun parse(line: String, plate: Int): Notice? {
            val parts = line.split('\t', limit = 3)
            if (parts.size < 3) return null
            val level = when (parts[0]) { "E" -> Level.ERROR; "S" -> Level.SERIOUS; else -> Level.WARNING }
            return Notice(level, parts[2], parts[1].toIntOrNull() ?: -1, plate)
        }
    }
}

@Composable
private fun levelColour(level: Notice.Level) = when (level) {
    Notice.Level.ERROR -> MaterialTheme.colorScheme.error
    Notice.Level.SERIOUS -> Color(0xFFE8710A) // Orca's orange for serious warnings
    Notice.Level.WARNING -> Color(0xFFC98A00)
}

/**
 * Orca's notification stack over the 3D view: one card per notice, the most severe first, each closed on its own.
 * Past [shown] cards the rest fold under "N more". [onJump] selects a notice's object (Orca's "Jump to").
 */
@Composable
fun NoticeStack(notices: List<Notice>, onClose: (Notice) -> Unit, onCloseAll: () -> Unit, onJump: (Notice) -> Unit, shown: Int = 2) {
    if (notices.isEmpty()) return
    var all by rememberSaveable { mutableStateOf(false) }
    val sorted = notices.sortedBy { it.level.ordinal }
    Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        (if (all) sorted else sorted.take(shown)).forEach { NoticeCard(it, { onClose(it) }, { onJump(it) }) }
        if (sorted.size > 1) Row(verticalAlignment = Alignment.CenterVertically) {
            if (sorted.size > shown) TextButton(onClick = { all = !all }) {
                Text(if (all) "Show fewer" else "${sorted.size - shown} more " + summary(sorted.drop(shown)))
            }
            TextButton(onClick = onCloseAll) { Text("Close all") }
        }
    }
}

/** "(1 error, 2 warnings)" for the folded notices. */
private fun summary(rest: List<Notice>): String {
    val errors = rest.count { it.level == Notice.Level.ERROR }
    val warnings = rest.size - errors
    return listOfNotNull(errors.takeIf { it > 0 }?.let { if (it == 1) "1 error" else "$it errors" },
        warnings.takeIf { it > 0 }?.let { if (it == 1) "1 warning" else "$it warnings" }).joinToString(prefix = "(", postfix = ")")
}

@Composable
private fun NoticeCard(notice: Notice, onClose: () -> Unit, onJump: () -> Unit) {
    val colour = levelColour(notice.level)
    var expanded by remember(notice) { mutableStateOf(false) }
    var overflows by remember(notice) { mutableStateOf(false) }
    val context = LocalContext.current
    val icon = remember(notice.level, colour) { SvgIcons.get(context, notice.level.icon, colour) }
    Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 2.dp, shadowElevation = 4.dp, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(colour)) // the level at a glance, as Orca's coloured icon
            Image(rememberVectorPainter(icon), notice.level.label, Modifier.padding(start = 8.dp, top = 6.dp).size(20.dp))
            Column(Modifier.weight(1f).padding(start = 8.dp, top = 6.dp, bottom = 6.dp)) {
                Text((if (notice.plate >= 0) "Plate ${notice.plate + 1}: " else "") + notice.level.label,
                    style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = colour)
                Text(notice.text, style = MaterialTheme.typography.bodyMedium, maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis, onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow })
                if (overflows || expanded || notice.obj >= 0) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (overflows || expanded) Link(if (expanded) "Less" else "More") { expanded = !expanded }
                    if (notice.obj >= 0) Link("Jump to object", onJump) // Orca's hyperlink in the notification
                }
            }
            Text("✕", Modifier.clickable(onClick = onClose).padding(horizontal = 12.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Link(text: String, onClick: () -> Unit) =
    Text(text, Modifier.clickable(onClick = onClick).padding(vertical = 4.dp), color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge)

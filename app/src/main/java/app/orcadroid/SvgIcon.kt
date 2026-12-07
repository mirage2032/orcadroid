package app.orcadroid

import android.content.Context
import android.util.Xml
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import org.xmlpull.v1.XmlPullParser

/**
 * Orca's toolbar icons (SVGs from resources/images, packed into assets/icons by the build), drawn as Compose vectors.
 * Grey parts take [ink] so they read in light and dark themes; the teal accent keeps its colour.
 * shortcut: the subset Orca's toolbar SVGs use (path, rect, line, polyline, polygon, circle; fill/stroke styles; group
 * translate/scale/matrix without rotation or skew); no CSS classes.
 */
object SvgIcons {
    private val cache = HashMap<Pair<String, Color>, ImageVector>()

    fun get(context: Context, name: String, ink: Color): ImageVector = cache.getOrPut(name to ink) {
        context.assets.open("icons/$name.svg").use { parse(it, ink) }
    }

    private var names: Set<String>? = null

    /** The icon if the app bundles it and it parses (Orca's optional param_<value> icons), else null. */
    fun find(context: Context, name: String, ink: Color): ImageVector? {
        val known = names ?: (context.assets.list("icons")?.toSet() ?: emptySet()).also { names = it }
        if ("$name.svg" !in known) return null
        return runCatching { get(context, name, ink) }.getOrNull()
    }

    private fun parse(input: java.io.InputStream, ink: Color): ImageVector {
        val x = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false); setInput(input, null) }
        var b: ImageVector.Builder? = null
        while (x.next() != XmlPullParser.END_DOCUMENT) {
            if (x.eventType == XmlPullParser.END_TAG && x.name == "g") { b?.clearGroup(); continue }
            if (x.eventType != XmlPullParser.START_TAG) continue
            fun a(n: String) = x.getAttributeValue(null, n)
            if (x.name == "g") { // Inkscape icons (instance_add…) place their parts with group transforms
                var sx = 1f; var sy = 1f; var tx = 0f; var ty = 0f
                Regex("(translate|scale|matrix)\\(([^)]*)\\)").findAll(a("transform") ?: "").forEach { m ->
                    val v = m.groupValues[2].trim().split(Regex("[ ,]+")).mapNotNull { it.toFloatOrNull() }
                    when (m.groupValues[1]) {
                        "translate" -> { tx += sx * v.getOrElse(0) { 0f }; ty += sy * v.getOrElse(1) { 0f } }
                        "scale" -> { sx *= v.getOrElse(0) { 1f }; sy *= v.getOrElse(1) { v.getOrElse(0) { 1f } } }
                        else -> if (v.size == 6) { tx += sx * v[4]; ty += sy * v[5]; sx *= v[0]; sy *= v[3] }
                    }
                }
                b?.addGroup(scaleX = sx, scaleY = sy, translationX = tx, translationY = ty)
                continue
            }
            fun f(n: String) = a(n)?.toFloatOrNull() ?: 0f
            if (x.name == "svg") {
                val vb = a("viewBox")?.trim()?.split(Regex("[ ,]+"))?.map { it.toFloat() } ?: listOf(0f, 0f, f("width"), f("height"))
                b = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = vb[2], viewportHeight = vb[3])
                continue
            }
            val d = when (x.name) {
                "path" -> a("d")
                "rect" -> "M${f("x")},${f("y")}h${f("width")}v${f("height")}h${-f("width")}z"
                "line" -> "M${f("x1")},${f("y1")}L${f("x2")},${f("y2")}"
                "polyline", "polygon" -> a("points")?.trim()?.split(Regex("[ ,]+"))?.chunked(2)
                    ?.joinToString("L", "M") { "${it[0]},${it.getOrElse(1) { "0" }}" }?.plus(if (x.name == "polygon") "z" else "")
                "circle" -> { val r = f("r"); val cx = f("cx"); val cy = f("cy"); "M${cx - r},${cy}a$r,$r 0 1,0 ${2 * r},0a$r,$r 0 1,0 ${-2 * r},0z" }
                else -> null
            } ?: continue
            val style = (a("style") ?: "").split(';').mapNotNull { it.split(':').takeIf { p -> p.size == 2 }?.let { p -> p[0].trim() to p[1].trim() } }.toMap()
            fun prop(n: String) = style[n] ?: a(n)
            val fill = color(prop("fill") ?: "#000", ink)
            val stroke = prop("stroke")?.let { color(it, ink) }
            val alpha = prop("opacity")?.toFloatOrNull() ?: 1f
            b?.addPath(PathParser().parsePathString(d).toNodes(), fill = fill?.let(::SolidColor), fillAlpha = alpha,
                stroke = stroke?.let(::SolidColor), strokeAlpha = alpha, strokeLineWidth = prop("stroke-width")?.toFloatOrNull() ?: 1f,
                strokeLineCap = if (prop("stroke-linecap") == "round") StrokeCap.Round else StrokeCap.Square, strokeLineJoin = StrokeJoin.Round)
        }
        return b!!.build()
    }

    /** SVG colour, with greys (Orca's #2b3436 body, white or black strokes) replaced by [ink]. */
    private fun color(v: String, ink: Color): Color? {
        if (v == "none") return null
        val hex = v.removePrefix("#").let { if (it.length == 3) it.map { c -> "$c$c" }.joinToString("") else it }
        val c = hex.toLongOrNull(16)?.let { Color(0xFF000000 or it) } ?: when (v) { "white" -> Color.White; else -> Color.Black }
        val grey = maxOf(c.red, c.green, c.blue) - minOf(c.red, c.green, c.blue) < 0.12f
        return if (grey) ink else c
    }
}

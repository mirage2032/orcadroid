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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Orca's toolbar icons (SVGs from resources/images, packed into assets/icons by the build), drawn as Compose vectors.
 * Grey parts take [ink] so they read in light and dark themes; the teal accent keeps its colour.
 * shortcut: the subset Orca's toolbar SVGs use (path, rect, line, polyline, polygon, circle; fill/stroke styles;
 * transforms); no CSS classes (one Orca icon, reduce_triangles, uses them).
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

    /**
     * An SVG transform list as a group; false (no group) when there is none. Multiplies the list into one affine
     * matrix and splits it into translate · rotate · scale, the order Compose's VectorGroup applies.
     * shortcut: skew is dropped (no Orca icon uses it).
     */
    private fun ImageVector.Builder.addTransform(list: String?): Boolean {
        if (list.isNullOrBlank()) return false
        var m = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f) // a b c d e f
        fun mul(n: FloatArray) {
            m = floatArrayOf(m[0] * n[0] + m[2] * n[1], m[1] * n[0] + m[3] * n[1], m[0] * n[2] + m[2] * n[3],
                m[1] * n[2] + m[3] * n[3], m[0] * n[4] + m[2] * n[5] + m[4], m[1] * n[4] + m[3] * n[5] + m[5])
        }
        Regex("(translate|scale|rotate|matrix)\\(([^)]*)\\)").findAll(list).forEach { t ->
            val v = t.groupValues[2].trim().split(Regex("[ ,]+")).mapNotNull { it.toFloatOrNull() }
            fun at(i: Int, d: Float) = v.getOrElse(i) { d }
            when (t.groupValues[1]) {
                "translate" -> mul(floatArrayOf(1f, 0f, 0f, 1f, at(0, 0f), at(1, 0f)))
                "scale" -> mul(floatArrayOf(at(0, 1f), 0f, 0f, at(1, at(0, 1f)), 0f, 0f))
                "rotate" -> {
                    val r = Math.toRadians(at(0, 0f).toDouble()); val c = cos(r).toFloat(); val s = sin(r).toFloat()
                    val cx = at(1, 0f); val cy = at(2, 0f)
                    mul(floatArrayOf(1f, 0f, 0f, 1f, cx, cy)); mul(floatArrayOf(c, s, -s, c, 0f, 0f)); mul(floatArrayOf(1f, 0f, 0f, 1f, -cx, -cy))
                }
                else -> if (v.size == 6) mul(v.toFloatArray())
            }
        }
        val sx = hypot(m[0], m[1])
        addGroup(rotate = Math.toDegrees(atan2(m[1], m[0]).toDouble()).toFloat(), scaleX = sx,
            scaleY = if (sx == 0f) 0f else (m[0] * m[3] - m[1] * m[2]) / sx, translationX = m[4], translationY = m[5])
        return true
    }

    private fun parse(input: java.io.InputStream, ink: Color): ImageVector {
        val x = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false); setInput(input, null) }
        var b: ImageVector.Builder? = null
        while (x.next() != XmlPullParser.END_DOCUMENT) {
            if (x.eventType == XmlPullParser.END_TAG && x.name == "g") { b?.clearGroup(); continue }
            if (x.eventType != XmlPullParser.START_TAG) continue
            fun a(n: String) = x.getAttributeValue(null, n)
            if (x.name == "g") { // Inkscape icons (instance_add…) place their parts with group transforms
                if (b?.addTransform(a("transform")) == false) b?.addGroup() // </g> always pops one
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
            val own = b?.addTransform(a("transform")) == true // e.g. menu_mirror_y's rects: translate(…) rotate(90)
            b?.addPath(PathParser().parsePathString(d).toNodes(), fill = fill?.let(::SolidColor), fillAlpha = alpha,
                stroke = stroke?.let(::SolidColor), strokeAlpha = alpha, strokeLineWidth = prop("stroke-width")?.toFloatOrNull() ?: 1f,
                strokeLineCap = if (prop("stroke-linecap") == "round") StrokeCap.Round else StrokeCap.Square, strokeLineJoin = StrokeJoin.Round)
            if (own) b?.clearGroup()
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

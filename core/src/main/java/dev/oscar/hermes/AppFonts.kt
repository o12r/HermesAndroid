package dev.oscar.hermes

import androidx.compose.material3.Typography
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.Typeface
import java.io.File

/**
 * Settings > Appearance > Font. [name] is "" (default), a system family preset ("serif", "monospace", ...) or
 * "f:<Family>" for a font scanned from /system/fonts and /product/fonts. Applied live through the Material
 * typography; glyphs a font lacks (CJK) fall back to the system fonts as usual.
 */
object AppFonts {
    var name by mutableStateOf("")

    private val presets = listOf("sans-serif", "serif", "monospace", "cursive", "sans-serif-condensed", "sans-serif-medium")

    /** family -> files, from the fixed system font dirs (ttf/otf only). */
    private val scanned: Map<String, List<File>> by lazy {
        val out = sortedMapOf<String, MutableList<File>>(String.CASE_INSENSITIVE_ORDER)
        listOf("/system/fonts", "/product/fonts").forEach { d ->
            File(d).listFiles { f -> f.isFile && (f.extension.equals("ttf", true) || f.extension.equals("otf", true)) }?.forEach { f ->
                val fam = f.nameWithoutExtension.substringBefore('-').trim()
                if (fam.isNotEmpty()) out.getOrPut(fam) { mutableListOf() }.add(f)
            }
        }
        out
    }

    /** (key, label) options; label null = localized "Default" / the key itself. */
    fun options(): List<Pair<String, String?>> =
        listOf("" to null) + presets.map { it to it } + scanned.keys.map { "f:$it" to it }

    private fun weightOf(n: String): FontWeight = when {
        n.contains("Thin", true) -> FontWeight.Thin
        n.contains("ExtraLight", true) || n.contains("UltraLight", true) -> FontWeight.ExtraLight
        n.contains("Light", true) -> FontWeight.Light
        n.contains("Medium", true) -> FontWeight.Medium
        n.contains("SemiBold", true) || n.contains("DemiBold", true) -> FontWeight.SemiBold
        n.contains("ExtraBold", true) -> FontWeight.ExtraBold
        n.contains("Bold", true) -> FontWeight.Bold
        n.contains("Black", true) -> FontWeight.Black
        else -> FontWeight.Normal
    }

    fun family(key: String): FontFamily? = runCatching {
        when {
            key.isEmpty() -> null
            key == "sans-serif" -> FontFamily.SansSerif
            key == "serif" -> FontFamily.Serif
            key == "monospace" -> FontFamily.Monospace
            key == "cursive" -> FontFamily.Cursive
            key in presets -> FontFamily(Typeface(android.graphics.Typeface.create(key, android.graphics.Typeface.NORMAL)))
            key.startsWith("f:") -> scanned[key.removePrefix("f:")]?.let { fs ->
                FontFamily(fs.map { f -> Font(f, weightOf(f.nameWithoutExtension), if (f.nameWithoutExtension.contains("Italic", true)) FontStyle.Italic else FontStyle.Normal) })
            }
            else -> null
        }
    }.getOrNull()

    fun typography(key: String): Typography {
        val ff = family(key) ?: return Typography()
        val t = Typography()
        fun TextStyle.f() = copy(fontFamily = ff)
        return t.copy(displayLarge = t.displayLarge.f(), displayMedium = t.displayMedium.f(), displaySmall = t.displaySmall.f(),
            headlineLarge = t.headlineLarge.f(), headlineMedium = t.headlineMedium.f(), headlineSmall = t.headlineSmall.f(),
            titleLarge = t.titleLarge.f(), titleMedium = t.titleMedium.f(), titleSmall = t.titleSmall.f(),
            bodyLarge = t.bodyLarge.f(), bodyMedium = t.bodyMedium.f(), bodySmall = t.bodySmall.f(),
            labelLarge = t.labelLarge.f(), labelMedium = t.labelMedium.f(), labelSmall = t.labelSmall.f())
    }
}

package com.rustshell.client

import android.content.Context
import android.graphics.Typeface
import java.io.File

/** A color scheme: 16 ANSI colors, foreground, background, cursor, selection. */
class Theme(val name: String, vararg val colors: Int)

val THEMES = listOf(
    Theme(
        "Tokyo Night",
        0x15161e, 0xf7768e, 0x9ece6a, 0xe0af68, 0x7aa2f7, 0xbb9af7, 0x7dcfff, 0xa9b1d6,
        0x565f89, 0xff899d, 0x9fe044, 0xfaba4a, 0x8db0ff, 0xc7a9ff, 0xa4daff, 0xc0caf5,
        0xc0caf5, 0x1a1b26, 0xc0caf5, 0x33467c,
    ),
    Theme(
        "Dracula",
        0x21222c, 0xff5555, 0x50fa7b, 0xf1fa8c, 0xbd93f9, 0xff79c6, 0x8be9fd, 0xf8f8f2,
        0x6272a4, 0xff6e6e, 0x69ff94, 0xffffa5, 0xd6acff, 0xff92df, 0xa4ffff, 0xffffff,
        0xf8f8f2, 0x282a36, 0xf8f8f2, 0x44475a,
    ),
    Theme(
        "Catppuccin Mocha",
        0x45475a, 0xf38ba8, 0xa6e3a1, 0xf9e2af, 0x89b4fa, 0xf5c2e7, 0x94e2d5, 0xbac2de,
        0x585b70, 0xf38ba8, 0xa6e3a1, 0xf9e2af, 0x89b4fa, 0xf5c2e7, 0x94e2d5, 0xa6adc8,
        0xcdd6f4, 0x1e1e2e, 0xf5e0dc, 0x45475a,
    ),
    Theme(
        "Gruvbox",
        0x282828, 0xcc241d, 0x98971a, 0xd79921, 0x458588, 0xb16286, 0x689d6a, 0xa89984,
        0x928374, 0xfb4934, 0xb8bb26, 0xfabd2f, 0x83a598, 0xd3869b, 0x8ec07c, 0xebdbb2,
        0xebdbb2, 0x282828, 0xebdbb2, 0x504945,
    ),
    Theme(
        "Nord",
        0x3b4252, 0xbf616a, 0xa3be8c, 0xebcb8b, 0x81a1c1, 0xb48ead, 0x88c0d0, 0xe5e9f0,
        0x4c566a, 0xbf616a, 0xa3be8c, 0xebcb8b, 0x81a1c1, 0xb48ead, 0x8fbcbb, 0xeceff4,
        0xd8dee9, 0x2e3440, 0xd8dee9, 0x434c5e,
    ),
    Theme(
        "Čierna (OLED)",
        0x000000, 0xcd3131, 0x0dbc79, 0xe5e510, 0x3b8eea, 0xbc3fbc, 0x11a8cd, 0xe5e5e5,
        0x666666, 0xf14c4c, 0x23d18b, 0xf5f543, 0x5ca7ff, 0xd670d6, 0x29b8db, 0xffffff,
        0xe5e5e5, 0x000000, 0xffffff, 0x264f78,
    ),
    Theme(
        "Solarized Light",
        0x073642, 0xdc322f, 0x859900, 0xb58900, 0x268bd2, 0xd33682, 0x2aa198, 0xeee8d5,
        0x002b36, 0xcb4b16, 0x586e75, 0x657b83, 0x839496, 0x6c71c4, 0x93a1a1, 0xfdf6e3,
        0x586e75, 0xfdf6e3, 0x586e75, 0xd9d2bf,
    ),
)

/** The four styles of a font; missing ones are synthesized from regular. */
class FontSet(val regular: Typeface, bold: Typeface?, italic: Typeface?, boldItalic: Typeface?) {
    private val styles = arrayOf(regular, bold, italic, boldItalic)

    /** [style]: Typeface.BOLD and Typeface.ITALIC bits. */
    fun get(style: Int): Typeface = styles[style] ?: Typeface.create(regular, style)
}

/** How terminals look. Shared by all sessions. */
class Look(private val context: Context) {
    private val prefs = context.getSharedPreferences("look", Context.MODE_PRIVATE)

    var themeName: String
        get() = prefs.getString("theme", THEMES[0].name)!!
        set(v) = prefs.edit().putString("theme", v).apply()

    /** The chosen scheme, with [textColor] in it. */
    val theme: Theme
        get() {
            val theme = THEMES.find { it.name == themeName } ?: THEMES[0]
            val color = textColor ?: return theme
            return Theme(theme.name, *theme.colors.copyOf().also { it[16] = color })
        }

    /** Color (0xRRGGBB) of text the application gives none; null leaves it to the scheme. */
    var textColor: Int?
        get() = prefs.getInt("textColor", -1).takeIf { it >= 0 }
        set(v) = prefs.edit().putInt("textColor", v ?: -1).apply()

    /** In sp. */
    var fontSize: Float
        get() = prefs.getFloat("size", 13f)
        set(v) = prefs.edit().putFloat("size", v.coerceIn(MIN_SIZE, MAX_SIZE)).apply()

    var fontName: String
        get() = prefs.getString("font", BUNDLED[0])!!
        set(v) = prefs.edit().putString("font", v).apply()

    var ligatures: Boolean
        get() = prefs.getBoolean("ligatures", true)
        set(v) = prefs.edit().putBoolean("ligatures", v).apply()

    /** 0 block, 1 underline, 2 beam. */
    var cursor: Int
        get() = prefs.getInt("cursor", 0)
        set(v) = prefs.edit().putInt("cursor", v).apply()

    var blink: Boolean
        get() = prefs.getBoolean("blink", true)
        set(v) = prefs.edit().putBoolean("blink", v).apply()

    var vibrate: Boolean
        get() = prefs.getBoolean("vibrate", true)
        set(v) = prefs.edit().putBoolean("vibrate", v).apply()

    private val ownFonts = File(context.filesDir, "fonts")

    fun fontNames(): List<String> = BUNDLED + SYSTEM_FONT + ownFontFiles().map { it.name }

    private fun ownFontFiles() = ownFonts.listFiles()?.sortedBy { it.name } ?: emptyList()

    /** Adds a font file; throws if it is not a font. */
    fun importFont(name: String, bytes: ByteArray): String {
        require(bytes.size > 4 && bytes.copyOf(4).let { m -> FONT_MAGICS.any { it.contentEquals(m) } }) { "not a font" }
        ownFonts.mkdirs()
        val file = File(ownFonts, name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_"))
        file.writeBytes(bytes)
        return file.name
    }

    fun fonts(): FontSet {
        val name = fontName
        if (name in BUNDLED) {
            val files = context.assets.list("fonts")!!.toSet()
            fun load(style: String) = "$name-$style.ttf".takeIf { it in files }
                ?.let { Typeface.createFromAsset(context.assets, "fonts/$it") }
            return FontSet(load("Regular")!!, load("Bold"), load("Italic"), load("BoldItalic"))
        }
        ownFontFiles().find { it.name == name }?.let { file ->
            runCatching { Typeface.createFromFile(file) }.getOrNull()?.let { return FontSet(it, null, null, null) }
        }
        return FontSet(Typeface.MONOSPACE, null, null, null)
    }

    companion object {
        const val MIN_SIZE = 5f
        const val MAX_SIZE = 40f
        const val SYSTEM_FONT = "Systémový monospace"
        val BUNDLED = listOf("JetBrainsMono", "Hack", "FiraCode")
        private val FONT_MAGICS = listOf(
            byteArrayOf(0, 1, 0, 0), "OTTO".toByteArray(), "true".toByteArray(), "ttcf".toByteArray(),
        )
    }
}

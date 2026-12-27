package com.rustshell.client

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

// Small helpers shared by the list-like screens.

fun Activity.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Activity.toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

/** Colors of the screens around the terminal, which has its own. */
object Palette {
    const val CARD = 0xff1c1e2a.toInt()
    const val RAISED = 0xff2a2d3e.toInt()
    const val ACCENT = 0xff7aa2f7.toInt()
    const val ON_ACCENT = 0xff10131c.toInt()
    const val TEXT = 0xffe4e7f5.toInt()
    const val DIM = 0xff8e94b0.toInt()
    /** For telling servers apart. */
    val TINTS = intArrayOf(
        0xff7aa2f7.toInt(), 0xff9ece6a.toInt(), 0xffe0af68.toInt(), 0xfff7768e.toInt(),
        0xffbb9af7.toInt(), 0xff7dcfff.toInt(), 0xff73daca.toInt(), 0xffff9e64.toInt(),
    )
}

/** A filled shape with rounded corners that ripples when touched. */
fun rounded(color: Int, radius: Float): Drawable {
    fun shape(c: Int) = GradientDrawable().apply {
        setColor(c)
        cornerRadius = radius
    }
    return RippleDrawable(ColorStateList.valueOf(0x30ffffff), shape(color), shape(Color.WHITE))
}

private fun Activity.below(gap: Int) = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(gap) }

/** A scrolling column with a title, clear of the system bars. [action] sits right of the title. */
fun Activity.page(title: String, vararg views: View, action: View? = null, back: Boolean = true): View {
    // Otherwise a gray strip under three-button navigation.
    if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
    return ScrollView(this).apply {
        fitsSystemWindows = true
        addView(LinearLayout(this@page).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(if (low) 2 else 6), dp(16), dp(24))
            addView(LinearLayout(this@page).apply {
                gravity = Gravity.CENTER_VERTICAL
                if (back) addView(iconButton(R.drawable.ic_back, "Späť") { finish() })
                addView(TextView(this@page).apply {
                    text = title
                    textSize = if (low) 19f else 23f
                    setTextColor(Palette.TEXT)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setPadding(dp(if (back) 8 else 4), 0, 0, 0)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                action?.let { addView(it) }
            }, LinearLayout.LayoutParams(-1, dp(44)).apply { bottomMargin = dp(if (low) 4 else 8) })
            for (v in views) addView(v)
        })
    }
}

/** Too little height for anything generous, as on a phone on its side. */
val Activity.low get() = resources.configuration.screenHeightDp < 480

fun Activity.iconButton(icon: Int, description: String, action: () -> Unit) = ImageView(this).apply {
    setImageResource(icon)
    imageTintList = ColorStateList.valueOf(Palette.DIM)
    scaleType = ImageView.ScaleType.CENTER
    contentDescription = description
    background = rounded(Color.TRANSPARENT, dp(22).toFloat())
    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
    setOnClickListener { action() }
}

/** Equal tiles side by side: an icon over a short label. The first is the main one. */
fun Activity.tiles(vararg items: Triple<Int, String, () -> Unit>) = LinearLayout(this).apply {
    layoutParams = below(if (low) 8 else 12)
    items.forEachIndexed { i, (icon, label, action) ->
        val color = if (i == 0) Palette.ON_ACCENT else Palette.TEXT
        addView(LinearLayout(this@tiles).apply {
            orientation = if (low) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(if (i == 0) Palette.ACCENT else Palette.CARD, dp(18).toFloat())
            isFocusable = true
            setOnClickListener { action() }
            addView(ImageView(this@tiles).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(if (i == 0) color else Palette.ACCENT)
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(TextView(this@tiles).apply {
                text = label
                textSize = 13f
                maxLines = 1
                setTextColor(color)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                if (low) setPadding(dp(8), 0, 0, 0) else setPadding(0, dp(4), 0, 0)
            }, LinearLayout.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(0, dp(if (low) 42 else 68), 1f).apply { if (i > 0) leftMargin = dp(8) })
    }
}

fun Activity.button(label: String, action: () -> Unit) = Button(this, null, 0).apply {
    text = label
    isAllCaps = false
    textSize = 15f
    gravity = Gravity.CENTER
    setTextColor(Palette.ACCENT)
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    background = rounded(Palette.RAISED, dp(14).toFloat())
    minimumHeight = dp(46)
    setPadding(dp(16), 0, dp(16), 0)
    layoutParams = below(8).apply { topMargin = dp(8) }
    setOnClickListener { action() }
}

/** The small title of a group. */
fun Activity.heading(label: String) = TextView(this).apply {
    text = label
    textSize = 13f
    setTextColor(Palette.DIM)
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    setPadding(dp(4), dp(8), dp(4), dp(8))
}

/** Views that belong together, on a card. */
fun Activity.card(vararg views: View) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = GradientDrawable().apply {
        setColor(Palette.CARD)
        cornerRadius = dp(18).toFloat()
    }
    setPadding(dp(14), dp(8), dp(14), dp(8))
    layoutParams = below(12)
    for (v in views) addView(v)
}

/** A tappable card: a badge ([icon], or the title's initial), two lines and, with [onMore], a menu button. */
fun Activity.row(title: String, subtitle: String, icon: Int? = null, onMore: (() -> Unit)? = null, onClick: () -> Unit): View {
    val tint = if (icon != null) Palette.ACCENT else Palette.TINTS[Math.floorMod(title.hashCode(), Palette.TINTS.size)]
    val badge: View = if (icon != null) ImageView(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(tint)
        scaleType = ImageView.ScaleType.CENTER
    } else TextView(this).apply {
        text = title.take(1).uppercase()
        textSize = 17f
        gravity = Gravity.CENTER
        setTextColor(tint)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    badge.background = GradientDrawable().apply {
        setColor(tint and 0xffffff or 0x28000000)
        cornerRadius = dp(12).toFloat()
    }
    return LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(Palette.CARD, dp(18).toFloat())
        setPadding(dp(12), dp(10), dp(if (onMore != null) 4 else 12), dp(10))
        layoutParams = below(8)
        isFocusable = true
        addView(badge, LinearLayout.LayoutParams(dp(40), dp(40)))
        addView(LinearLayout(this@row).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            addView(TextView(this@row).apply {
                text = title
                textSize = 16f
                setTextColor(Palette.TEXT)
            })
            addView(TextView(this@row).apply {
                text = subtitle
                textSize = 13f
                setTextColor(Palette.DIM)
            })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        setOnClickListener { onClick() }
        if (onMore != null) {
            addView(iconButton(R.drawable.ic_more, "Možnosti: $title", onMore))
            setOnLongClickListener {
                onMore()
                true
            }
        }
    }
}

/** A list to choose from. The rows are ours: vendors' own can be unreadable here, or of no height (Samsung). */
fun Activity.dropdown(options: List<String>, selected: Int) = Spinner(this).apply {
    val spinner = this
    adapter = object : ArrayAdapter<String>(this@dropdown, 0, options) {
        private fun item(position: Int, padding: Int, color: Int) = TextView(this@dropdown).apply {
            text = options[position]
            textSize = 16f
            setTextColor(color)
            setPadding(dp(padding), dp(12), dp(padding), dp(12))
            layoutParams = ViewGroup.LayoutParams(-1, -2)
        }

        override fun getView(position: Int, view: View?, parent: ViewGroup) = item(position, 8, Palette.TEXT)
        override fun getDropDownView(position: Int, view: View?, parent: ViewGroup) =
            item(position, 20, if (position == spinner.selectedItemPosition) Palette.ACCENT else Palette.TEXT)
    }
    setPopupBackgroundDrawable(GradientDrawable().apply {
        setColor(Palette.RAISED)
        cornerRadius = dp(14).toFloat()
    })
    backgroundTintList = ColorStateList.valueOf(Palette.DIM)
    setSelection(selected.coerceAtLeast(0))
}

fun Activity.checkBox(label: String, checked: Boolean) = CheckBox(this).apply {
    text = label
    setTextColor(Palette.TEXT)
    buttonTintList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Palette.ACCENT, Palette.DIM),
    )
    isChecked = checked
}

fun Activity.field(hint: String, value: String = "", type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
    this.hint = hint
    inputType = if (type == InputType.TYPE_CLASS_TEXT) type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else type
    setSingleLine()
    setText(value)
}

fun Activity.form(vararg views: View): View = ScrollView(this).apply {
    addView(LinearLayout(this@form).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
        for (v in views) addView(v)
    })
}

const val PASSWORD_TYPE = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD

/** Asks for files with the system's picker; the answer goes to onActivityResult. */
fun Activity.pickFiles(request: Int, multiple: Boolean) = startActivityForResult(
    Intent(Intent.ACTION_OPEN_DOCUMENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType("*/*")
        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple),
    request,
)

fun pickedFiles(data: Intent?): List<Uri> {
    val clip = data?.clipData ?: return listOfNotNull(data?.data)
    return (0 until clip.itemCount).map { clip.getItemAt(it).uri }
}

/** Name and content of a picked file; throws if unreadable or over [limit] bytes. */
fun Activity.readPicked(uri: Uri, limit: Int): Pair<String, ByteArray> {
    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "súbor"
    val bytes = contentResolver.openInputStream(uri)!!.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            require(out.size() <= limit) { "súbor je príliš veľký" }
        }
        out.toByteArray()
    }
    return name to bytes
}

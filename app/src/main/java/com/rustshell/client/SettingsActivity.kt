package com.rustshell.client

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** Font, size, colors and cursor, with a sample of the result. */
class SettingsActivity : Activity() {

    private lateinit var look: Look
    private lateinit var sample: TextView
    private lateinit var sizeLabel: TextView
    private lateinit var fontBox: LinearLayout
    private lateinit var textColor: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        look = Look(this)
        sample = TextView(this).apply { setPadding(dp(12), dp(12), dp(12), dp(12)) }
        sizeLabel = TextView(this).apply { setPadding(dp(8), dp(8), 0, dp(4)) }
        fontBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textColor = button("") { pickTextColor() }
        val size = SeekBar(this).apply {
            // Half points.
            max = ((Look.MAX_SIZE - Look.MIN_SIZE) * 2).toInt()
            progress = ((look.fontSize - Look.MIN_SIZE) * 2).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser) look.fontSize = Look.MIN_SIZE + value / 2f
                    showSample()
                }

                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        fun check(label: String, value: Boolean, set: (Boolean) -> Unit) = checkBox(label, value).apply {
            setOnCheckedChangeListener { _, on ->
                set(on)
                showSample()
            }
        }
        setContentView(
            page(
                "Nastavenia",
                sample,
                heading("Písmo"),
                card(
                    fontBox,
                    check("Ligatúry (-> != ===)", look.ligatures) { look.ligatures = it },
                    sizeLabel, size,
                    button("Pridať vlastné písmo (.ttf, .otf)") { pickFiles(PICK_FONT, multiple = false) },
                ),
                heading("Farby"),
                card(choice(THEMES.map { it.name }, look.theme.name) { look.themeName = it }, textColor),
                heading("Kurzor"),
                card(
                    choice(CURSORS, CURSORS[look.cursor]) { look.cursor = CURSORS.indexOf(it) },
                    check("Blikajúci kurzor", look.blink) { look.blink = it },
                ),
                heading("Ostatné"),
                card(check("Zvonček vibruje", look.vibrate) { look.vibrate = it }),
            )
        )
        showFonts()
        showSample()
    }

    private fun choice(options: List<String>, current: String, set: (String) -> Unit) = dropdown(options, options.indexOf(current)).apply {
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                set(options[position])
                showSample()
            }

            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
    }

    private fun showFonts() {
        fontBox.removeAllViews()
        fontBox.addView(choice(look.fontNames(), look.fontName) { look.fontName = it })
    }

    private fun showSample() {
        fun color(i: Int) = look.theme.colors[i] or 0xff000000.toInt()
        sizeLabel.text = "Veľkosť: %.1f".format(look.fontSize)
        textColor.text = "Farba písma: " + (look.textColor?.let { "#%06X".format(it) } ?: "podľa témy")
        sample.background = GradientDrawable().apply {
            setColor(color(17))
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), Palette.RAISED)
        }
        sample.setTextColor(color(16))
        sample.typeface = look.fonts().regular
        sample.textSize = look.fontSize
        sample.fontFeatureSettings = if (look.ligatures) null else "'calt' 0, 'liga' 0, 'clig' 0"
        sample.text = SpannableStringBuilder().apply {
            fun part(text: String, i: Int) = append(text, ForegroundColorSpan(color(i)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            part("miro@server", 10)
            append(":")
            part("~/git", 12)
            append(" \uE0A0 main $ ls\n")
            append("ľščťžýáíé 0Oo 1Il -> != ===\n")
            for (i in 0..15) part("██", i)
        }
    }

    /** Ready-made colors, sliders and a hex code, all showing the same color. */
    private fun pickTextColor() {
        var color = look.theme.colors[16]
        val preview = TextView(this).apply {
            text = "miro@server:~$ ls -la"
            typeface = look.fonts().regular
            textSize = 16f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(look.theme.colors[17] or OPAQUE)
        }
        val hex = field("#RRGGBB")
        val bars = CHANNELS.map { (shift, tint) ->
            SeekBar(this).apply {
                max = 255
                progressTintList = ColorStateList.valueOf(tint)
                thumbTintList = progressTintList
                setPadding(dp(16), dp(10), dp(16), dp(10))
                tag = shift
            }
        }
        fun show(new: Int, typed: Boolean = false) {
            color = new
            preview.setTextColor(new or OPAQUE)
            for (b in bars) b.progress = new shr (b.tag as Int) and 255
            // Not while typing: it would move the cursor.
            if (!typed) hex.setText("#%06X".format(new))
            hex.error = null
        }
        for (b in bars) b.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                val shift = bar.tag as Int
                if (fromUser) show(color and (255 shl shift).inv() or (value shl shift))
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        fun typed() = hex.text.toString().trim().removePrefix("#").takeIf { it.matches(Regex("[0-9a-fA-F]{6}")) }?.toInt(16)
        hex.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) {
                typed()?.let { if (it != color) show(it, typed = true) }
            }

            override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) = Unit
        })
        val swatches = TEXT_COLORS.chunked(6).map { line ->
            LinearLayout(this).apply {
                for (c in line) addView(View(this@SettingsActivity).apply {
                    setBackgroundColor(c or OPAQUE)
                    contentDescription = "#%06X".format(c)
                    setOnClickListener { show(c) }
                }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
        }
        show(color)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Farba písma")
            .setView(form(preview, *swatches.toTypedArray(), *bars.toTypedArray(), hex))
            .setPositiveButton("Použiť", null)
            .setNeutralButton("Podľa témy") { _, _ ->
                look.textColor = null
                showSample()
            }
            .setNegativeButton("Zrušiť", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (typed() == null) {
                hex.error = "Napr. #00FF66"
            } else {
                look.textColor = color
                showSample()
                dialog.dismiss()
            }
        }
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request != PICK_FONT || result != RESULT_OK) return
        val uri = pickedFiles(data).firstOrNull() ?: return
        try {
            val (name, bytes) = readPicked(uri, 40 * 1024 * 1024)
            look.fontName = look.importFont(name, bytes)
            showFonts()
            showSample()
        } catch (e: Exception) {
            toast("Toto nie je použiteľné písmo")
        }
    }

    private companion object {
        const val PICK_FONT = 1
        const val OPAQUE = 0xff000000.toInt()

        /** Bit position and color of each slider. */
        val CHANNELS = listOf(16 to Color.RED, 8 to 0xff00a000.toInt(), 0 to 0xff3070ff.toInt())
        val TEXT_COLORS = listOf(
            0xffffff, 0xd0d0d0, 0x909090, 0x000000, 0x33ff66, 0x9ece6a,
            0xffb000, 0xffe066, 0xff6b6b, 0xff8ad8, 0x7dcfff, 0xbb9af7,
        )
        val CURSORS = listOf("Blok", "Podčiarknutie", "Čiara")
    }
}

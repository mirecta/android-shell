package com.rustshell.client

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.view.ActionMode
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * The open sessions, one tab each. Below the terminal is the row of keys a
 * phone keyboard lacks, as in rust-rdp; with a hardware keyboard attached
 * both it and the on-screen keyboard are gone, and come back when it is
 * detached.
 */
class TerminalActivity : Activity(), SessionListener, TerminalHost, InputManager.InputDeviceListener {

    private lateinit var look: Look
    private lateinit var root: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var terminal: TerminalView
    private lateinit var keysBar: View
    private lateinit var keysRow: View
    private lateinit var keyboardButton: Button
    private lateinit var clipboard: ClipboardManager
    private lateinit var inputManager: InputManager

    private var hardwareKeyboard = false
    /** The user wants the on-screen keyboard (when there is no hardware one). */
    private var softKeyboard = true
    private var imeWasVisible = false

    /** Modifiers tapped on the keys bar, held for the next key. */
    private var latched = 0
    private val modifierButtons = mutableMapOf<Int, Button>()

    private var dialog: AlertDialog? = null
    private var shownQuestion: Question? = null
    private var selectionMenu: ActionMode? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        look = Look(this)
        clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        inputManager = getSystemService(Context.INPUT_SERVICE) as InputManager

        terminal = TerminalView(this, look, this)
        keysBar = keysBar()
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(), LinearLayout.LayoutParams(-1, dp(32)))
            addView(terminal, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(keysBar, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(root)

        // Clear of the system bars and the on-screen keyboard; see rust-rdp's
        // SessionActivity for why it is done by hand.
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout()
                )
                v.setPadding(i.left, i.top, i.right, i.bottom)
                val ime = insets.isVisible(WindowInsets.Type.ime())
                // Put away by the user (back gesture): the keys bar goes with it.
                if (imeWasVisible && !ime && !hardwareKeyboard && hasWindowFocus()) {
                    softKeyboard = false
                    showKeyboards()
                }
                imeWasVisible = ime
                WindowInsets.CONSUMED
            }
        } else {
            root.fitsSystemWindows = true
        }
        fitBars()
        hardwareKeyboard = hasHardwareKeyboard()
        inputManager.registerInputDeviceListener(this, null)
        applyTheme()
    }

    override fun onStart() {
        super.onStart()
        if (Sessions.all.isEmpty()) return finish()
        Sessions.listener = this
        // Settings may have been changed meanwhile.
        terminal.lookChanged()
        applyTheme()
        onSessionsChanged()
    }

    override fun onStop() {
        if (Sessions.listener === this) Sessions.listener = null
        dismissQuestion()
        hideSelectionMenu()
        super.onStop()
    }

    override fun onDestroy() {
        inputManager.unregisterInputDeviceListener(this)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) checkKeyboard(force = true)
    }

    private fun applyTheme() {
        val background = look.theme.colors[17] or 0xff000000.toInt()
        root.setBackgroundColor(background)
        val light = Color.luminance(background) > 0.5f
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (light) bars else 0, bars)
        }
        for (b in barButtons) b.setTextColor(look.theme.colors[16] or 0xff000000.toInt())
        for (b in keyCaps) b.background = keyCap(look.theme.colors[16] and 0xffffff or 0x1c000000)
        showLatches()
    }

    // --- Bars ---

    private val barButtons = mutableListOf<Button>()
    private val keyCaps = mutableListOf<Button>()

    private fun keyCap(color: Int) = rounded(color, dp(9).toFloat())

    private fun flatButton(label: String, minWidth: Int, action: () -> Unit) = Button(this, null, 0).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        gravity = Gravity.CENTER
        includeFontPadding = false
        minimumWidth = dp(minWidth)
        minimumHeight = 0
        setPadding(dp(8), 0, dp(8), 0)
        // The terminal keeps the focus, and so the keyboard.
        isFocusable = false
        val ripple = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        setBackgroundResource(ripple.resourceId)
        setOnClickListener { action() }
        barButtons.add(this)
    }

    private fun topBar(): View {
        tabs = LinearLayout(this)
        fun font(step: Int) = terminal.setFontSize(look.fontSize + step)
        keyboardButton = flatButton("⌨", 40) {
            softKeyboard = !softKeyboard
            showKeyboards()
        }.apply { contentDescription = "Klávesnica" }
        return LinearLayout(this).apply {
            addView(
                HorizontalScrollView(this@TerminalActivity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(tabs, -2, -1)
                },
                LinearLayout.LayoutParams(0, -1, 1f),
            )
            val full = LinearLayout.LayoutParams(-2, -1)
            addView(flatButton("+", 40) {
                // Back to the one start screen; the sessions stay open.
                startActivity(
                    Intent(this@TerminalActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }
                .apply { contentDescription = "Nová relácia" }, full)
            addView(flatButton("A−", 40) { font(-1) }.apply { contentDescription = "Menšie písmo" }, full)
            addView(flatButton("A+", 40) { font(1) }.apply { contentDescription = "Väčšie písmo" }, full)
            addView(keyboardButton, full)
        }
    }

    /** A phone on its side has no height to spare: thinner bars, no status bar. */
    private fun fitBars() {
        root.getChildAt(0).run {
            layoutParams.height = dp(if (low) 26 else 32)
            requestLayout()
        }
        for (b in keyCaps) {
            b.layoutParams.height = dp(if (low) 30 else 38)
            b.requestLayout()
        }
        val pad = dp(if (low) 2 else 5)
        keysRow.setPadding(dp(4), pad, dp(4), pad)
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.run {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (low) hide(WindowInsets.Type.statusBars()) else show(WindowInsets.Type.statusBars())
            }
        } else if (low) {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
    }

    private fun showTabs() {
        tabs.removeAllViews()
        val foreground = look.theme.colors[16] or 0xff000000.toInt()
        for (s in Sessions.all) {
            val current = s == Sessions.current
            tabs.addView(TextView(this).apply {
                val mark = when (s.state) {
                    Session.State.CONNECTING -> "… "
                    Session.State.CONNECTED -> ""
                    Session.State.ENDED -> "✕ "
                }
                text = mark + s.name
                setTextColor(foreground)
                alpha = if (current) 1f else 0.55f
                textSize = 13f
                maxLines = 1
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(if (current) 4 else 12), 0)
                if (current) setBackgroundColor((foreground and 0xffffff) or 0x20000000)
                contentDescription = "Relácia ${s.name}"
                setOnClickListener {
                    Sessions.current = s
                    onSessionsChanged()
                }
            }, LinearLayout.LayoutParams(-2, -1))
            if (current) tabs.addView(TextView(this).apply {
                text = "✕"
                setTextColor(foreground)
                gravity = Gravity.CENTER
                setPadding(dp(8), 0, dp(12), 0)
                setBackgroundColor((foreground and 0xffffff) or 0x20000000)
                contentDescription = "Zavrieť reláciu"
                setOnClickListener { confirmClose(s) }
            }, LinearLayout.LayoutParams(-2, -1))
        }
    }

    private fun confirmClose(s: Session) {
        if (s.state == Session.State.ENDED) return Sessions.close(s)
        AlertDialog.Builder(this)
            .setMessage("Zavrieť reláciu ${s.name}?")
            .setPositiveButton("Zavrieť") { _, _ -> Sessions.close(s) }
            .setNegativeButton("Zrušiť", null)
            .show()
    }

    /** rust-rdp's row of keys, with Shift for Win and the symbols shells need. */
    private fun keysBar(): View {
        val row = LinearLayout(this)
        keysRow = row
        fun add(button: Button) {
            button.textSize = 14f
            keyCaps.add(button)
            row.addView(button, LinearLayout.LayoutParams(-2, dp(38)).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
        fun key(label: String, code: Int) = add(flatButton(label, 44) { terminal.tapKey(code) }.apply { repeatWhileHeld() })
        fun modifier(label: String, bit: Int) = add(flatButton(label, 44) {
            latched = latched xor bit
            showLatches()
        }.also { modifierButtons[bit] = it })
        key("Esc", KeyEvent.KEYCODE_ESCAPE)
        key("Tab", KeyEvent.KEYCODE_TAB)
        key("Enter", KeyEvent.KEYCODE_ENTER)
        modifier("Ctrl", Native.CTRL)
        modifier("Alt", Native.ALT)
        modifier("Shift", Native.SHIFT)
        key("←", KeyEvent.KEYCODE_DPAD_LEFT)
        key("↑", KeyEvent.KEYCODE_DPAD_UP)
        key("↓", KeyEvent.KEYCODE_DPAD_DOWN)
        key("→", KeyEvent.KEYCODE_DPAD_RIGHT)
        for (c in listOf("|", "/", "-", "~")) add(flatButton(c, 36) { terminal.typeText(c) })
        key("Home", KeyEvent.KEYCODE_MOVE_HOME)
        key("End", KeyEvent.KEYCODE_MOVE_END)
        key("PgUp", KeyEvent.KEYCODE_PAGE_UP)
        key("PgDn", KeyEvent.KEYCODE_PAGE_DOWN)
        key("Del", KeyEvent.KEYCODE_FORWARD_DEL)
        add(flatButton("Vložiť", 44) { paste() })
        for (n in 1..12) key("F$n", KeyEvent.KEYCODE_F1 + n - 1)
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    private fun Button.repeatWhileHeld() {
        val again = object : Runnable {
            override fun run() {
                performClick()
                postDelayed(this, 50)
            }
        }
        setOnLongClickListener {
            again.run()
            true
        }
        setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) removeCallbacks(again)
            false
        }
    }

    private fun showLatches() {
        for ((bit, button) in modifierButtons) {
            val on = latched and bit != 0
            val colors = look.theme.colors
            button.setTextColor(colors[if (on) 17 else 16] or 0xff000000.toInt())
            button.background = keyCap(if (on) colors[12] or 0xff000000.toInt() else colors[16] and 0xffffff or 0x1c000000)
            button.isSelected = on
            button.paint.isFakeBoldText = on
        }
    }

    override fun takeLatchedMods(): Int {
        val mods = latched
        if (mods != 0) {
            latched = 0
            showLatches()
        }
        return mods
    }

    // --- Keyboards ---

    /** A real keyboard with letters: Bluetooth, USB, a cover or a dock. */
    private fun hasHardwareKeyboard(): Boolean {
        val c = resources.configuration
        if (c.keyboard == Configuration.KEYBOARD_QWERTY && c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO) return true
        return Build.VERSION.SDK_INT >= 29 && InputDevice.getDeviceIds().any { id ->
            val d = InputDevice.getDevice(id)
            d != null && !d.isVirtual && d.isExternal && d.isEnabled && d.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
        }
    }

    private fun checkKeyboard(force: Boolean = false) {
        val now = hasHardwareKeyboard()
        if (now == hardwareKeyboard && !force) return
        // Taken away: typing must go on somehow.
        if (hardwareKeyboard && !now) softKeyboard = true
        hardwareKeyboard = now
        showKeyboards()
    }

    private fun showKeyboards() {
        val show = softKeyboard && !hardwareKeyboard
        keyboardButton.visibility = if (hardwareKeyboard) View.GONE else View.VISIBLE
        keysBar.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) takeLatchedMods()
        terminal.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (terminal.softKeyboard != show) {
            terminal.softKeyboard = show
            imm.restartInput(terminal)
        }
        if (show) imm.showSoftInput(terminal, 0) else imm.hideSoftInputFromWindow(terminal.windowToken, 0)
    }

    override fun onInputDeviceAdded(deviceId: Int) = checkKeyboard()
    override fun onInputDeviceRemoved(deviceId: Int) = checkKeyboard()
    override fun onInputDeviceChanged(deviceId: Int) = checkKeyboard()

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        fitBars()
        checkKeyboard()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Some tablets turn a keyboard's Esc into Back; its scan code tells.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.scanCode == LINUX_KEY_ESC) {
            if (event.action == KeyEvent.ACTION_DOWN) terminal.tapKey(KeyEvent.KEYCODE_ESCAPE)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onTap() {
        if (hardwareKeyboard) return
        softKeyboard = true
        showKeyboards()
    }

    // --- Sessions ---

    override fun onSessionsChanged() {
        if (Sessions.all.isEmpty()) return finish()
        if (terminal.session != Sessions.current) {
            dismissQuestion()
            terminal.session = Sessions.current
        }
        showTabs()
        Sessions.current?.let { onQuestion(it) }
    }

    override fun onRedraw(session: Session) {
        if (session == terminal.session) terminal.postInvalidateOnAnimation()
    }

    override fun onBell(session: Session) {
        if (!look.vibrate) return
        @Suppress("DEPRECATION")
        val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        vibrator.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    override fun onCopy(session: Session, text: String) =
        clipboard.setPrimaryClip(ClipData.newPlainText("rust-shell", text))

    override fun switchSession(direction: Int) {
        val all = Sessions.all
        val current = Sessions.current ?: return
        if (direction == 0) return confirmClose(current)
        Sessions.current = all[(all.indexOf(current) + direction + all.size) % all.size]
        onSessionsChanged()
    }

    override fun onFontSize(size: Float) {
        toast?.cancel()
        toast = Toast.makeText(this, "Písmo %.1f".format(size), Toast.LENGTH_SHORT).also { it.show() }
    }

    private var toast: Toast? = null

    // --- Questions of the connection ---

    private fun dismissQuestion() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        dialog = null
        shownQuestion = null
    }

    override fun onQuestion(session: Session) {
        if (session != Sessions.current || session.question === shownQuestion) return
        dismissQuestion()
        val question = session.question ?: return
        shownQuestion = question
        var answer: Array<String>? = null
        val builder = AlertDialog.Builder(this)
        when (question) {
            is Question.HostKey -> {
                val fingerprint = "${question.host}\n${question.algorithm}\n${question.fingerprint}"
                if (question.changed) {
                    builder.setTitle("⚠ Kľúč servera sa ZMENIL")
                    builder.setMessage(
                        "Server sa hlási iným kľúčom než minule. Buď bol preinštalovaný, alebo sa niekto " +
                            "vydáva zaň. Ak o zmene nevieš, nepokračuj.\n\n$fingerprint"
                    )
                } else {
                    builder.setTitle("Neznámy server")
                    builder.setMessage("Prvé pripojenie. Skontroluj odtlačok kľúča servera:\n\n$fingerprint")
                }
                builder.setPositiveButton(if (question.changed) "Nahradiť kľúč" else "Dôverovať") { _, _ -> answer = emptyArray() }
            }
            is Question.Prompt -> {
                val fields = question.prompts.mapIndexed { i, prompt ->
                    EditText(this).apply {
                        hint = prompt.trim().trimEnd(':')
                        inputType = InputType.TYPE_CLASS_TEXT or
                            if (question.echo[i]) InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                            else InputType.TYPE_TEXT_VARIATION_PASSWORD
                        setSingleLine()
                    }
                }
                val form = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(8), dp(20), 0)
                    fields.forEach { addView(it) }
                }
                builder.setTitle(question.title).setView(form)
                val done = { answer = fields.map { it.text.toString() }.toTypedArray() }
                builder.setPositiveButton("OK") { _, _ -> done() }
                fields.last().setOnEditorActionListener { _, _, _ ->
                    done()
                    dialog?.dismiss()
                    true
                }
                fields.first().requestFocus()
            }
        }
        builder.setNegativeButton("Zrušiť", null)
        dialog = builder.create().apply {
            setCanceledOnTouchOutside(false)
            setOnDismissListener {
                dialog = null
                shownQuestion = null
                if (session in Sessions.all && session.question === question) session.answer(answer)
            }
            if (question is Question.Prompt) window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            show()
        }
    }

    // --- Clipboard and links ---

    override fun copySelection() {
        val session = terminal.session ?: return
        val text = Native.selectedText(session.handle) ?: return
        onCopy(session, text)
        Native.selectClear(session.handle)
        hideSelectionMenu()
    }

    override fun paste() {
        val session = terminal.session ?: return
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (!text.isNullOrEmpty()) Native.paste(session.handle, text)
        hideSelectionMenu()
    }

    override fun openLink(url: String) {
        val uri = Uri.parse(url)
        // Links come from whatever the terminal shows: only the web.
        if (uri.scheme?.lowercase() !in setOf("http", "https")) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setMessage(url)
            .setPositiveButton("Otvoriť") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this, "Nie je čím otvoriť odkaz", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Zrušiť", null)
            .show()
    }

    override fun hideSelectionMenu() {
        selectionMenu?.finish()
        selectionMenu = null
    }

    override fun showSelectionMenu(x: Float, y: Float) {
        hideSelectionMenu()
        val session = terminal.session ?: return
        val selected = Native.selectedText(session.handle) != null
        val link = terminal.linkAt(x, y)
        selectionMenu = terminal.startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                if (selected) menu.add(0, COPY, 0, "Kopírovať")
                menu.add(0, PASTE, 1, "Vložiť")
                if (link != null) menu.add(0, LINK, 2, "Otvoriť odkaz")
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    COPY -> copySelection()
                    PASTE -> paste()
                    LINK -> {
                        openLink(link!!)
                        mode.finish()
                    }
                }
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (selectionMenu === mode) selectionMenu = null
            }

            override fun onGetContentRect(mode: ActionMode, view: View, out: Rect) =
                out.set(x.toInt() - dp(20), y.toInt() - dp(24), x.toInt() + dp(20), y.toInt() + dp(24))
        }, ActionMode.TYPE_FLOATING)
    }

    private companion object {
        const val LINUX_KEY_ESC = 1
        const val COPY = 1
        const val PASTE = 2
        const val LINK = 3
    }
}

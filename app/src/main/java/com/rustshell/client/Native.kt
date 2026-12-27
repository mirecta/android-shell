package com.rustshell.client

/** Called from session threads (and some from the UI thread): implementations must hop threads themselves. */
interface NativeCallback {
    fun onRedraw()
    fun onTitle(title: String)
    fun onBell()
    fun onCopy(text: String)
    fun onConnected()

    /** The server's key is not known ([changed]: differs from the known one). Reply with [Native.answer]. */
    fun onHostKey(changed: Boolean, host: String, algorithm: String, fingerprint: String)

    /** The server asks for a password or code. Reply with [Native.answer]. */
    fun onPrompt(title: String, prompts: Array<String>, echo: BooleanArray)
    fun onEnded(message: String, error: Boolean)
}

/** JNI bindings to the Rust core (`rust/src/android.rs`). */
object Native {
    init {
        System.loadLibrary("rustshell")
    }

    const val SHIFT = 1
    const val ALT = 2
    const val CTRL = 4

    external fun create(cols: Int, rows: Int, cellW: Int, cellH: Int, scrollback: Int, callback: NativeCallback): Long
    external fun release(handle: Long)
    external fun startShell(handle: Long, program: String, home: String)

    /** [jumps]: servers to go through, each as host, port, user, password (or empty) and its keys. */
    external fun startSsh(
        handle: Long, host: String, port: Int, user: String, password: String?,
        keys: Array<String>, jumps: Array<Array<String>>, command: String?, knownHosts: String,
    )
    external fun disconnect(handle: Long)

    /** Null refuses; for a host key an empty array accepts. */
    external fun answer(handle: Long, answers: Array<String>?)
    external fun resize(handle: Long, cols: Int, rows: Int, cellW: Int, cellH: Int)

    /** Fills [out] with the screen if it is large enough; returns the size needed. See `Terminal::snapshot`. */
    external fun snapshot(handle: Long, out: IntArray): Int

    /** [colors]: 16 ANSI, foreground, background, cursor, selection. [cursor]: 0 block, 1 underline, 2 beam. */
    external fun setLook(handle: Long, colors: IntArray, cursor: Int, blink: Boolean)
    external fun key(handle: Long, keycode: Int, mods: Int): Boolean
    external fun text(handle: Long, text: String, mods: Int)
    external fun paste(handle: Long, text: String)

    /** [button]: 0 left, 1 middle, 2 right, 3 none, 64/65 wheel. False if the application wants no such report. */
    external fun mouse(handle: Long, button: Int, pressed: Boolean, motion: Boolean, col: Int, row: Int, mods: Int): Boolean
    external fun scroll(handle: Long, lines: Int)

    /** [kind]: 0 characters, 1 word, 2 line. */
    external fun selectStart(handle: Long, kind: Int, col: Int, row: Int, right: Boolean)
    external fun selectUpdate(handle: Long, col: Int, row: Int, right: Boolean)
    external fun selectClear(handle: Long)
    external fun selectedText(handle: Long): String?
    external fun linkAt(handle: Long, col: Int, row: Int): String?

    /** Private, public, algorithm, fingerprint; empty if a passphrase is needed. Throws if not a key. */
    external fun parseKey(text: String, passphrase: String?): Array<String>
    external fun generateKey(comment: String): Array<String>

    /**
     * The unsupported directives found, then name, host, user, port, key files (one per line),
     * jump and command of each entry, one after another.
     */
    external fun parseSshConfig(text: String): Array<String>
}

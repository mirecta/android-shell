package com.rustshell.client

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.LinearLayout
import android.widget.TextView

/** SSH keys: import from files or text, generate, show the public part. */
class KeysActivity : Activity() {

    private lateinit var store: Store
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(
            page(
                "SSH kľúče",
                tiles(
                    Triple(R.drawable.ic_import, "Zo súborov") { pickFiles(PICK_KEYS, multiple = true) },
                    Triple(R.drawable.ic_paste, "Vložiť text") { pasteKey() },
                    Triple(R.drawable.ic_add, "Vygenerovať") { generate() },
                ),
                TextView(this).apply {
                    text = "OpenSSH, PEM aj PuTTY (.ppk). Kľúče sú uložené zašifrované v Android Keystore."
                    textSize = 13f
                    setTextColor(Palette.DIM)
                    setPadding(dp(4), 0, dp(4), dp(12))
                },
                list,
            )
        )
        refresh()
    }

    private fun refresh() {
        list.removeAllViews()
        for (k in store.keys()) list.addView(row(k.name, "${k.algorithm}\n${k.fingerprint}", R.drawable.ic_key) { show(k) })
    }

    private fun show(k: SshKey) {
        AlertDialog.Builder(this)
            .setTitle(k.name)
            .setMessage(k.public)
            .setPositiveButton("Kopírovať verejný") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("ssh", k.public))
            }
            .setNeutralButton("Vymazať") { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage("Vymazať kľúč ${k.name} z telefónu?")
                    .setPositiveButton("Vymazať") { _, _ ->
                        store.deleteKey(k.id)
                        refresh()
                    }
                    .setNegativeButton("Zrušiť", null)
                    .show()
            }
            .setNegativeButton("Zavrieť", null)
            .show()
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request != PICK_KEYS || result != RESULT_OK) return
        val files = pickedFiles(data).mapNotNull { uri ->
            try {
                readPicked(uri, 256 * 1024).let { (name, bytes) -> name to String(bytes) }
            } catch (e: Exception) {
                toast("Súbor sa nedá prečítať: ${e.message}")
                null
            }
        }
        import(files)
    }

    /** One after another, asking for a passphrase where there is one. */
    private fun import(files: List<Pair<String, String>>, passphrase: String? = null) {
        val (name, text) = files.firstOrNull() ?: return refresh()
        val rest = files.drop(1)
        val key = try {
            Native.parseKey(text, passphrase)
        } catch (e: IllegalArgumentException) {
            val public = text.startsWith("ssh-") || text.startsWith("ecdsa-")
            toast(if (public) "$name je verejný kľúč; treba ten bez .pub" else "$name nie je súkromný kľúč")
            return import(rest)
        }
        if (key.isNotEmpty()) {
            save(name, key)
            return import(rest)
        }
        val field = field("Heslo ku kľúču", "", PASSWORD_TYPE)
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(if (passphrase == null) "Kľúč je chránený heslom." else "Nesprávne heslo, skús znova.")
            .setView(form(field))
            .setPositiveButton("OK") { _, _ -> import(files, field.text.toString()) }
            .setNegativeButton("Preskočiť") { _, _ -> import(rest) }
            .setCancelable(false)
            .show()
    }

    private fun save(name: String, key: Array<String>) {
        val (private, public, algorithm, fingerprint) = key
        val added = store.addKey(
            SshKey(name = name, private = private, public = public, algorithm = algorithm, fingerprint = fingerprint)
        )
        toast(if (added) "Pridaný kľúč $name" else "Kľúč $name tu už je")
        refresh()
    }

    private fun pasteKey() {
        val name = field("Názov", "kľúč")
        val text = field("-----BEGIN OPENSSH PRIVATE KEY-----…").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = false
            minLines = 5
            maxLines = 10
        }
        AlertDialog.Builder(this)
            .setTitle("Vložiť súkromný kľúč")
            .setView(form(name, text))
            .setPositiveButton("Pridať") { _, _ -> import(listOf(name.text.toString() to text.text.toString())) }
            .setNegativeButton("Zrušiť", null)
            .show()
    }

    private fun generate() {
        val name = field("Názov", "android")
        AlertDialog.Builder(this)
            .setTitle("Nový kľúč")
            .setView(form(name))
            .setPositiveButton("Vygenerovať") { _, _ ->
                val label = name.text.toString().trim().ifEmpty { "android" }
                save(label, Native.generateKey(label))
                store.keys().lastOrNull()?.let { show(it) }
            }
            .setNegativeButton("Zrušiť", null)
            .show()
    }

    private companion object {
        const val PICK_KEYS = 1
    }
}

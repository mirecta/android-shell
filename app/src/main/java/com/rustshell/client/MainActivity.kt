package com.rustshell.client

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Open sessions and saved servers: tap to connect, ⋮ or long-press to edit or delete. */
class MainActivity : Activity() {

    private lateinit var store: Store
    private lateinit var open: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var search: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        open = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        search = field("Hľadať server").apply {
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable) = showServers()
                override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) = Unit
            })
        }
        search.apply {
            background = rounded(Palette.CARD, dp(14).toFloat())
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        }
        val version = TextView(this).apply {
            text = "verzia " + packageManager.getPackageInfo(packageName, 0).versionName
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Palette.DIM)
            setPadding(0, dp(12), 0, 0)
        }
        setContentView(
            page(
                "rust-shell",
                tiles(
                    Triple(R.drawable.ic_add, "Server") { edit(null) },
                    Triple(R.drawable.ic_import, "Import") { pickFiles(PICK_CONFIG, multiple = false) },
                    Triple(R.drawable.ic_key, "Kľúče") { go(KeysActivity::class.java) },
                    Triple(R.drawable.ic_shell, "Shell") { connect(null) },
                ),
                open, search, list, version,
                action = iconButton(R.drawable.ic_settings, "Nastavenia") { go(SettingsActivity::class.java) },
                back = false,
            )
        )
        // The notification of open sessions; everything works without it.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
    }

    private fun go(screen: Class<*>) = startActivity(Intent(this, screen))

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        open.removeAllViews()
        if (Sessions.all.isNotEmpty()) open.addView(heading("Otvorené relácie"))
        for (s in Sessions.all) {
            open.addView(row(s.name, s.title.ifEmpty { s.server?.subtitle ?: "shell v telefóne" }, R.drawable.ic_shell) {
                Sessions.current = s
                go(TerminalActivity::class.java)
            })
        }
        showServers()
    }

    private fun showServers() {
        list.removeAllViews()
        val all = store.servers()
        search.visibility = if (all.size > 5) View.VISIBLE else View.GONE
        if (all.isEmpty()) list.addView(TextView(this).apply {
            text = "Zatiaľ žiadny server. Pridaj ho, alebo naimportuj svoj ~/.ssh/config."
            gravity = Gravity.CENTER
            setTextColor(Palette.DIM)
            setPadding(dp(24), dp(32), dp(24), dp(32))
        })
        val query = search.text.toString().trim()
        for (s in all.sortedBy { it.title.lowercase() }) {
            if (!s.title.contains(query, true) && !s.subtitle.contains(query, true)) continue
            list.addView(row(s.title, s.subtitle, onMore = { menu(s) }) { connect(s) })
        }
    }

    private fun menu(s: Server) {
        AlertDialog.Builder(this)
            .setTitle(s.title)
            .setItems(arrayOf("Upraviť", "Duplikovať", "Vymazať")) { _, which ->
                when (which) {
                    0 -> edit(s)
                    1 -> edit(s.copy(id = java.util.UUID.randomUUID().toString(), name = s.title + " 2"))
                    else -> AlertDialog.Builder(this)
                        .setMessage("Vymazať server ${s.title}?")
                        .setPositiveButton("Vymazať") { _, _ ->
                            store.deleteServer(s.id)
                            refresh()
                        }
                        .setNegativeButton("Zrušiť", null)
                        .show()
                }
            }
            .show()
    }

    private fun connect(server: Server?) {
        Sessions.open(this, server)
        go(TerminalActivity::class.java)
    }

    private fun edit(existing: Server?) {
        val name = field("Názov (voliteľný)", existing?.name ?: "")
        val host = field(
            "Server (napr. 10.0.0.5)", existing?.host ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        val port = field("Port", (existing?.port ?: 22).toString(), InputType.TYPE_CLASS_NUMBER)
        val user = field("Používateľ", existing?.user ?: "")
        val keys = store.keys()
        val automatic = existing?.keyFiles?.takeIf { it.isNotEmpty() }?.let { "Kľúč z configu: ${it.joinToString()}" }
            ?: "Kľúč: vyskúšať všetky"
        val key = dropdown(
            listOf(automatic) + keys.map { "Kľúč: ${it.name}" }, keys.indexOfFirst { it.id == existing?.keyId } + 1,
        )
        val password = field("Heslo (ak nestačí kľúč)", existing?.password ?: "", PASSWORD_TYPE)
        val savePassword = checkBox("Uložiť heslo", existing?.password != null)
        // A typed password that would silently not be kept is no use.
        password.setOnFocusChangeListener { _, focused ->
            if (!focused && password.text.isNotEmpty() && existing?.password == null) savePassword.isChecked = true
        }
        val command = field("Príkaz namiesto shellu (napr. tmux new -A -s main)", existing?.command ?: "")
        val jump = field("Cez server (ProxyJump, voliteľné)", existing?.jump ?: "")
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Nový server" else "Server")
            .setView(form(name, host, port, user, key, password, savePassword, command, jump))
            .setPositiveButton("Uložiť", null)
            .setNegativeButton("Zrušiť", null)
            .show()
        // Validate before closing: the default handler always dismisses.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val portNumber = port.text.toString().toIntOrNull()
            when {
                host.text.isBlank() -> host.error = "Zadaj server"
                user.text.isBlank() -> user.error = "Zadaj používateľa"
                portNumber !in 1..65535 -> port.error = "1 až 65535"
                else -> {
                    store.upsert(
                        Server(
                            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                            name = name.text.toString().trim(),
                            host = host.text.toString().trim(),
                            port = portNumber!!,
                            user = user.text.toString().trim(),
                            password = password.text.toString().takeIf { savePassword.isChecked && it.isNotEmpty() },
                            keyId = keys.getOrNull(key.selectedItemPosition - 1)?.id,
                            keyFiles = existing?.keyFiles ?: emptyList(),
                            jump = jump.text.toString().trim(),
                            command = command.text.toString().trim(),
                        )
                    )
                    dialog.dismiss()
                    refresh()
                }
            }
        }
    }

    // --- Import of ~/.ssh/config ---

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request != PICK_CONFIG || result != RESULT_OK) return
        val uri = pickedFiles(data).firstOrNull() ?: return
        val text = try {
            String(readPicked(uri, 1024 * 1024).second)
        } catch (e: Exception) {
            return toast("Súbor sa nedá prečítať: ${e.message}")
        }
        val parsed = Native.parseSshConfig(text).toList()
        val entries = parsed.drop(1).chunked(7).map { e ->
            Server(
                name = e[0], host = e[1], user = e[2], port = e[3].toInt(),
                keyFiles = e[4].lines().filter { it.isNotEmpty() }, jump = e[5], command = e[6],
            )
        }
        if (entries.isEmpty()) return toast("V súbore nie je žiadny server")
        merge(entries, ignored = parsed[0])
    }

    /** Adds new servers and updates those of the same name, after showing what will happen. */
    private fun merge(entries: List<Server>, ignored: String) {
        val saved = store.servers()
        val byName = entries.associateBy { it.name }
        // What the file does not say stays as set here.
        val updated = saved.map { s ->
            val e = byName[s.title] ?: return@map s
            s.copy(
                host = e.host, port = e.port, user = e.user.ifEmpty { s.user }, keyFiles = e.keyFiles,
                jump = e.jump.ifEmpty { s.jump }, command = e.command.ifEmpty { s.command },
            )
        }
        val changed = updated.filter { it !in saved }
        val names = saved.map { it.title }.toSet()
        val added = entries.filter { it.name !in names }
        val nameless = added.count { it.user.isEmpty() }
        val keys = store.keys().map { it.name }.toSet()
        val missing = entries.flatMap { it.keyFiles }.distinct().filter { it !in keys }

        val message = buildList {
            add("Nové servery: ${added.size}")
            if (changed.isNotEmpty()) add("Zmenené: ${changed.joinToString { it.title }}")
            if (missing.isNotEmpty()) add("Kľúče, ktoré tu ešte nie sú: ${missing.joinToString()}. Importuj ich v časti Kľúče pod rovnakým názvom.")
            if (ignored.isNotEmpty()) add("Nepodporované, preskočené: $ignored")
            if (nameless > 0) add("Bez používateľa v súbore: $nameless. Použije sa:")
        }.joinToString("\n\n")
        val user = field("Používateľ (inak root)")
        val dialog = AlertDialog.Builder(this).setTitle("~/.ssh/config").setMessage(message)
        if (nameless > 0) dialog.setView(form(user))
        if (added.isEmpty() && changed.isEmpty()) {
            dialog.setPositiveButton("Zavrieť", null).show()
            return
        }
        dialog.setPositiveButton("Importovať") { _, _ ->
            val name = user.text.toString().trim().ifEmpty { "root" }
            store.saveServers(updated + added.map { if (it.user.isEmpty()) it.copy(user = name) else it })
            refresh()
            toast("Hotovo: ${added.size} nových, ${changed.size} zmenených")
        }.setNegativeButton("Zrušiť", null).show()
    }

    private companion object {
        const val PICK_CONFIG = 1
    }
}

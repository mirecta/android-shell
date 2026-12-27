package com.rustshell.client

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A saved server. */
data class Server(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    /** Null when the user chose not to store it. */
    val password: String? = null,
    /** The key to use; null goes by [keyFiles]. */
    val keyId: String? = null,
    /** Names of the keys to try, from `IdentityFile`; if there are none such, all are tried. */
    val keyFiles: List<String> = emptyList(),
    /** Servers to go through, as in `ProxyJump`: `[user@]host[:port],…`, where a host may be a saved server's name. */
    val jump: String = "",
    /** Run instead of the login shell. */
    val command: String = "",
) {
    val title: String get() = name.ifBlank { host }
    val subtitle: String get() = "$user@$host" + if (port != 22) ":$port" else ""
}

/** An SSH key. The private part is stored encrypted. */
data class SshKey(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val private: String,
    val public: String,
    val algorithm: String,
    val fingerprint: String,
)

/**
 * Servers and keys, in the app's private preferences. Secrets are encrypted
 * with a key that lives in the Android Keystore and never leaves it.
 */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("store", Context.MODE_PRIVATE)

    private fun <T> read(key: String, item: (JSONObject) -> T?): List<T> {
        val array = JSONArray(prefs.getString(key, null) ?: return emptyList())
        return (0 until array.length()).mapNotNull { item(array.getJSONObject(it)) }
    }

    private fun write(key: String, items: List<JSONObject>) =
        prefs.edit().putString(key, JSONArray(items).toString()).apply()

    fun servers(): List<Server> = read("servers") { o ->
        Server(
            id = o.getString("id"),
            name = o.optString("name"),
            host = o.getString("host"),
            port = o.optInt("port", 22),
            user = o.optString("user"),
            password = o.optString("password").takeIf { it.isNotEmpty() }?.let { Secret.decrypt(it) },
            keyId = o.optString("key").takeIf { it.isNotEmpty() },
            keyFiles = o.optString("keyFiles").lines().filter { it.isNotEmpty() },
            jump = o.optString("jump"),
            command = o.optString("command"),
        )
    }

    fun saveServers(servers: List<Server>) = write("servers", servers.map { s ->
        JSONObject().apply {
            put("id", s.id)
            put("name", s.name)
            put("host", s.host)
            put("port", s.port)
            put("user", s.user)
            s.password?.let { put("password", Secret.encrypt(it)) }
            s.keyId?.let { put("key", it) }
            put("keyFiles", s.keyFiles.joinToString("\n"))
            put("jump", s.jump)
            put("command", s.command)
        }
    })

    fun upsert(server: Server) {
        val list = servers().toMutableList()
        val i = list.indexOfFirst { it.id == server.id }
        if (i >= 0) list[i] = server else list.add(server)
        saveServers(list)
    }

    fun deleteServer(id: String) = saveServers(servers().filterNot { it.id == id })

    fun keys(): List<SshKey> = read("keys") { o ->
        // Null if the Keystore key is gone: the entry is then useless.
        Secret.decrypt(o.getString("private"))?.let { private ->
            SshKey(
                o.getString("id"), o.getString("name"), private,
                o.getString("public"), o.getString("algorithm"), o.getString("fingerprint"),
            )
        }
    }

    private fun saveKeys(keys: List<SshKey>) = write("keys", keys.map { k ->
        JSONObject().apply {
            put("id", k.id)
            put("name", k.name)
            put("private", Secret.encrypt(k.private))
            put("public", k.public)
            put("algorithm", k.algorithm)
            put("fingerprint", k.fingerprint)
        }
    })

    /** False if the same key is already there. */
    fun addKey(key: SshKey): Boolean {
        val list = keys()
        if (list.any { it.fingerprint == key.fingerprint }) return false
        saveKeys(list + key)
        return true
    }

    fun deleteKey(id: String) = saveKeys(keys().filterNot { it.id == id })

    /** The private keys to offer [server]: its own, those its config names, or all with the modern ones first. */
    fun keysFor(server: Server): List<String> {
        val all = keys()
        all.find { it.id == server.keyId }?.let { return listOf(it.private) }
        val named = server.keyFiles.mapNotNull { file -> all.find { it.name == file } }
        if (named.isNotEmpty()) return named.map { it.private }
        return all.sortedBy { if (it.algorithm == "ssh-ed25519") 0 else 1 }.map { it.private }
    }

    /** The servers to go through to reach [server], the nearest first. */
    fun jumpsFor(server: Server): List<Server> = jumps(server, servers(), emptySet())

    private fun jumps(server: Server, all: List<Server>, seen: Set<String>): List<Server> {
        // Servers that jump through each other would never end.
        if (server.id in seen) return emptyList()
        val hops = server.jump.split(',').map { it.trim().removePrefix("ssh://") }.filter { it.isNotEmpty() }.map { hop ->
            all.find { it.title == hop } ?: run {
                val user = hop.substringBeforeLast('@', "")
                val address = hop.substringAfterLast('@')
                // host, host:port, [v6]:port or a bare v6 address
                val match = Regex("""\[(.+)](?::(\d+))?|([^:]+):(\d+)""").matchEntire(address)
                val host = match?.let { it.groupValues[1] + it.groupValues[3] } ?: address
                val port = match?.let { it.groupValues[2] + it.groupValues[4] }?.toIntOrNull()
                val saved = all.find { it.title == host } ?: Server(name = "", host = host, user = server.user)
                saved.copy(user = user.ifEmpty { saved.user }, port = port ?: saved.port)
            }
        }
        // As ssh does it: the first one may itself be behind another.
        return (hops.firstOrNull()?.let { jumps(it, all, seen + server.id) } ?: emptyList()) + hops
    }
}

/** AES-GCM with a non-exportable Android Keystore key. */
private object Secret {
    private const val ALIAS = "rust-shell-secrets"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    /** Null if it cannot be decrypted (e.g. the key was lost with an app reinstall). */
    fun decrypt(stored: String): String? = try {
        val sealed = Base64.decode(stored, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, 12))
        String(cipher.doFinal(sealed, 12, sealed.size - 12))
    } catch (e: Exception) {
        null
    }
}

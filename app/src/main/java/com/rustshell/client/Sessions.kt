package com.rustshell.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.File

/** What the terminal screen wants to know about sessions. Called on the UI thread. */
interface SessionListener {
    /** Title, state or the list of sessions changed. */
    fun onSessionsChanged()
    fun onRedraw(session: Session)
    fun onBell(session: Session)
    fun onCopy(session: Session, text: String)

    /** [Session.question] was set or cleared. */
    fun onQuestion(session: Session)
}

/** Something the server or the connection asks; kept until answered, whatever screen is showing. */
sealed class Question {
    class HostKey(val changed: Boolean, val host: String, val algorithm: String, val fingerprint: String) : Question()
    class Prompt(val title: String, val prompts: Array<String>, val echo: BooleanArray) : Question()
}

/** One terminal. [server] is null for the local shell. */
class Session(private val context: Context, val server: Server?) : NativeCallback {
    enum class State { CONNECTING, CONNECTED, ENDED }

    var state = State.CONNECTING
        private set
    var title = ""
        private set
    var question: Question? = null
        private set
    val name: String get() = server?.title ?: "Android"
    val handle: Long = Native.create(80, 24, 10, 20, SCROLLBACK, this)

    private var started = false

    /**
     * Starts a new session once its size is known: a shell that is resized
     * while it prints its first prompt may lose it.
     */
    fun startNew() {
        if (!started) start()
    }

    fun start() {
        started = true
        state = State.CONNECTING
        title = ""
        if (server == null) {
            // The path as the shell itself will see it, for its prompt.
            val home = context.filesDir.canonicalFile
            val rc = File(home, ".mkshrc")
            if (!rc.exists()) rc.writeText(SHELL_RC)
            Native.startShell(handle, "/system/bin/sh", home.path)
        } else {
            val store = Store(context)
            // As edited since, if it was.
            val s = store.servers().find { it.id == server.id } ?: server
            Native.startSsh(
                handle, s.host, s.port, s.user, s.password, store.keysFor(s).toTypedArray(),
                store.jumpsFor(s).map { j ->
                    arrayOf(j.host, j.port.toString(), j.user, j.password ?: "", *store.keysFor(j).toTypedArray())
                }.toTypedArray(),
                s.command,
                File(context.filesDir, "known_hosts").path,
            )
        }
        Sessions.changed()
    }

    fun answer(answers: Array<String>?) {
        question = null
        Native.answer(handle, answers)
    }

    private fun ui(action: (SessionListener?) -> Unit) = Sessions.ui.post {
        // Closed meanwhile.
        if (this in Sessions.all) action(Sessions.listener)
    }

    override fun onRedraw() {
        ui { it?.onRedraw(this) }
    }

    override fun onTitle(title: String) {
        ui {
            this.title = title
            Sessions.changed()
        }
    }

    override fun onBell() {
        ui { it?.onBell(this) }
    }

    override fun onCopy(text: String) {
        ui { it?.onCopy(this, text) }
    }

    override fun onConnected() {
        ui {
            state = State.CONNECTED
            Sessions.changed()
        }
    }

    override fun onHostKey(changed: Boolean, host: String, algorithm: String, fingerprint: String) {
        ui {
            question = Question.HostKey(changed, host, algorithm, fingerprint)
            it?.onQuestion(this)
        }
    }

    override fun onPrompt(title: String, prompts: Array<String>, echo: BooleanArray) {
        ui {
            question = Question.Prompt(title, prompts, echo)
            it?.onQuestion(this)
        }
    }

    override fun onEnded(message: String, error: Boolean) {
        ui {
            state = State.ENDED
            question = null
            it?.onQuestion(this)
            Sessions.changed()
        }
    }

    private companion object {
        const val SCROLLBACK = 10_000

        /** The system's settings with a prompt that fits a phone: `~/dir $`. The user may edit the file. */
        val SHELL_RC = """
            [ -r /system/etc/mkshrc ] && . /system/etc/mkshrc
            PS1='${'$'}(d=${'$'}PWD; [[ ${'$'}d = "${'$'}HOME"* ]] && d="~${'$'}{d#"${'$'}HOME"}"; print -rn -- "${'$'}d") ${'$'} '
        """.trimIndent() + "\n"
    }
}

/** The open sessions. They live as long as the process, which [SessionService] keeps alive. UI thread only. */
object Sessions {
    val ui = Handler(Looper.getMainLooper())
    val all = mutableListOf<Session>()
    var current: Session? = null
    var listener: SessionListener? = null
    private lateinit var app: Context

    fun open(context: Context, server: Server?): Session {
        app = context.applicationContext
        val session = Session(app, server)
        all.add(session)
        current = session
        changed()
        return session
    }

    fun close(session: Session) {
        val i = all.indexOf(session)
        if (i < 0) return
        all.removeAt(i)
        if (current == session) current = all.getOrNull(i.coerceAtMost(all.size - 1))
        Native.release(session.handle)
        changed()
    }

    fun changed() {
        SessionService.update(app)
        listener?.onSessionsChanged()
    }
}

/** Keeps the process, and so the connections, alive while sessions are open. */
class SessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE_ALL) for (s in Sessions.all.toList()) Sessions.close(s)
        // Also when about to stop: Android insists that a service started as
        // a foreground one becomes one.
        val notification = notification(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ID, notification)
        }
        if (Sessions.all.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // Sessions die with the process; there would be nothing to restart for.
        return START_NOT_STICKY
    }

    companion object {
        private const val ID = 1
        private const val CHANNEL = "sessions"
        private const val ACTION_CLOSE_ALL = "close-all"
        private var running = false

        fun update(context: Context) {
            val wanted = Sessions.all.isNotEmpty()
            if (wanted && !running) {
                running = true
                context.startForegroundService(Intent(context, SessionService::class.java))
            } else if (!wanted && running) {
                running = false
                // Not stopService: stopping a service that has not yet become
                // a foreground one crashes the app. It stops itself.
                context.startService(Intent(context, SessionService::class.java))
            } else if (wanted) {
                context.getSystemService(NotificationManager::class.java).notify(ID, notification(context))
            }
        }

        private fun notification(context: Context): Notification {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Otvorené relácie", NotificationManager.IMPORTANCE_LOW)
            )
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, TerminalActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
            )
            val close = PendingIntent.getService(
                context, 1, Intent(context, SessionService::class.java).setAction(ACTION_CLOSE_ALL),
                PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Otvorené relácie: ${Sessions.all.size}")
                .setContentText(Sessions.all.joinToString { it.name })
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Zavrieť všetky", close).build())
                .build()
        }
    }
}

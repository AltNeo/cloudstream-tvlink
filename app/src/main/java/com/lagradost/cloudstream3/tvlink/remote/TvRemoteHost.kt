package com.lagradost.cloudstream3.tvlink.remote

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import com.lagradost.cloudstream3.lanlink.remote.RemoteKeyEngine
import com.lagradost.cloudstream3.lanlink.remote.RemoteKeySink
import com.lagradost.cloudstream3.lanlink.remote.RemoteTimerHandle
import com.lagradost.cloudstream3.lanlink.remote.RemoteTimers
import com.lagradost.cloudstream3.lanlink.wire.RemoteEdit
import com.lagradost.cloudstream3.lanlink.wire.RemoteKey
import com.lagradost.cloudstream3.lanlink.wire.RemoteLimits
import com.lagradost.cloudstream3.lanlink.wire.RemoteStatus
import com.lagradost.cloudstream3.lanlink.wire.RemoteSubmit
import com.lagradost.cloudstream3.lanlink.wire.RemoteText
import com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/** The state the TV reports to phones; password text is never part of it. */
internal data class TvRemoteSnapshot(
    val front: Boolean,
    val volume: Boolean,
    val edit: RemoteEdit?,
)

/** Pure classification of a text field so it is unit-testable and the password rule is explicit. */
internal object TvEditClassifier {
    private val passwordVariations = setOf(
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        InputType.TYPE_NUMBER_VARIATION_PASSWORD,
    )

    fun isPassword(inputType: Int, hasPasswordTransformation: Boolean): Boolean {
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val byType = (cls == InputType.TYPE_CLASS_TEXT || cls == InputType.TYPE_CLASS_NUMBER) &&
            variation in passwordVariations
        return byType || hasPasswordTransformation
    }

    fun actionName(imeOptions: Int): String = when (imeOptions and EditorInfo.IME_MASK_ACTION) {
        EditorInfo.IME_ACTION_SEARCH -> "search"
        EditorInfo.IME_ACTION_GO -> "go"
        EditorInfo.IME_ACTION_SEND -> "send"
        EditorInfo.IME_ACTION_NEXT -> "next"
        EditorInfo.IME_ACTION_NONE -> "none"
        else -> "done"
    }

    fun actionId(imeOptions: Int): Int = when (actionName(imeOptions)) {
        "search" -> EditorInfo.IME_ACTION_SEARCH
        "go" -> EditorInfo.IME_ACTION_GO
        "send" -> EditorInfo.IME_ACTION_SEND
        "next" -> EditorInfo.IME_ACTION_NEXT
        else -> EditorInfo.IME_ACTION_DONE
    }
}

/** One focused text field as the remote sees it. */
internal interface TvEditField {
    /** Identity of the field: same object while focus stays. */
    val identity: Any
    val password: Boolean
    val multiline: Boolean
    val action: String
    val hint: String?
    val text: String
    fun replaceText(text: String)
    fun submit()
    fun hideKeyboard()
}

/** Everything the remote needs from the TV app; faked in simulations. */
internal interface TvRemoteEnv {
    /** CloudStream is in front on the TV. */
    fun front(): Boolean
    fun volumeSupported(): Boolean
    fun focusedEdit(): TvEditField?
    fun dispatch(spec: com.lagradost.cloudstream3.lanlink.remote.RemoteKeySpec): Boolean
    /** Runs on the TV UI thread, in order. */
    fun post(action: () -> Unit)
}

/**
 * TV side of the phone remote: per-session key engines, focused-text-field tracking and typing.
 * Callers apply the same authorization fence as player commands first. Nothing here logs text,
 * queues across sessions or persists anything.
 */
internal class TvRemoteCore<S : Any>(
    private val env: TvRemoteEnv,
    private val timers: RemoteTimers,
    private val statusSender: (S) -> (RemoteStatus) -> Boolean,
    private val pollMs: Long = 300L,
) {
    private class Entry(val engine: RemoteKeyEngine, val sender: (RemoteStatus) -> Boolean) {
        var lastTextTs = -1L
        var lastSubmitTs = -1L
    }

    private val lock = Any()
    private val sessions = LinkedHashMap<S, Entry>()
    private var polling = false
    private var statusSeq = 0L
    private var lastPublished: TvRemoteSnapshot? = null
    private var tracked: Any? = null
    private var editGen = 0L
    private var pollTimer: RemoteTimerHandle? = null

    fun onSessionOpened(session: S) {
        val engine = RemoteKeyEngine(timers, RemoteKeySink { spec -> env.post { env.dispatch(spec) } })
        val old = synchronized(lock) { sessions.put(session, Entry(engine, statusSender(session))) }
        old?.engine?.close()
        env.post { publish(onlyTo = session); startPolling() }
    }

    /** Link lost / session closed / fenced: a held key is released and nothing replays. */
    fun onSessionClosed(session: S) {
        synchronized(lock) { sessions.remove(session) }?.engine?.close()
    }

    fun onPayload(session: S, payload: Any) {
        val entry = synchronized(lock) { sessions[session] } ?: return
        when (payload) {
            is RemoteKey -> entry.engine.onFrame(payload)
            is RemoteText -> env.post { applyText(entry, payload) }
            is RemoteSubmit -> env.post { submit(entry, payload) }
        }
    }

    private fun applyText(entry: Entry, message: RemoteText) {
        val edit = env.focusedEdit() ?: return
        if (message.gen != editGen || tracked !== edit.identity) return // stale field
        if (message.ts <= entry.lastTextTs) return // latest wins; older frames dropped
        entry.lastTextTs = message.ts
        edit.replaceText(message.text.take(RemoteLimits.MAX_TEXT_CHARS))
        edit.hideKeyboard()
    }

    private fun submit(entry: Entry, message: RemoteSubmit) {
        val edit = env.focusedEdit() ?: return
        if (message.gen != editGen || tracked !== edit.identity) return
        if (message.ts <= entry.lastSubmitTs) return
        entry.lastSubmitTs = message.ts
        edit.submit()
        edit.hideKeyboard()
    }

    private fun snapshot(): TvRemoteSnapshot {
        val front = env.front()
        val edit = if (front) env.focusedEdit() else null
        if (edit == null) {
            tracked = null
            return TvRemoteSnapshot(front, env.volumeSupported(), null)
        }
        if (tracked !== edit.identity) {
            tracked = edit.identity
            editGen++
        }
        return TvRemoteSnapshot(
            front, env.volumeSupported(),
            RemoteEdit(
                gen = editGen,
                password = edit.password,
                multiline = edit.multiline,
                action = edit.action,
                hint = edit.hint?.take(RemoteLimits.MAX_HINT_CHARS),
                text = if (edit.password) null else edit.text.take(RemoteLimits.MAX_TEXT_CHARS),
            ),
        )
    }

    private fun publish(onlyTo: S? = null) {
        val now = snapshot()
        val status: RemoteStatus
        val targets: List<(RemoteStatus) -> Boolean>
        synchronized(lock) {
            if (onlyTo == null && now == lastPublished) return
            lastPublished = now
            status = RemoteStatus(++statusSeq, now.front, now.volume, now.edit)
            targets = (if (onlyTo != null) listOfNotNull(sessions[onlyTo]) else sessions.values.toList())
                .map { it.sender }
        }
        targets.forEach { send -> runCatching { send(status) } }
    }

    private fun startPolling() {
        synchronized(lock) {
            if (polling) return
            polling = true
        }
        schedulePoll()
    }

    private fun schedulePoll() {
        pollTimer = timers.schedule(pollMs) {
            env.post {
                val empty = synchronized(lock) { sessions.isEmpty().also { if (it) { polling = false; lastPublished = null } } }
                if (!empty) {
                    publish()
                    schedulePoll()
                }
            }
        }
    }
}

/** Production adapter: the TV's own windows, in process. */
internal class TvRemoteHost(
    private val context: Context,
    private val resumedActivity: () -> Activity?,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) {
    private val dispatcher = TvKeyDispatcher(context, resumedActivity)

    private class AndroidEdit(val view: EditText, private val context: Context) : TvEditField {
        override val identity: Any get() = view
        override val password: Boolean
            get() = TvEditClassifier.isPassword(view.inputType, view.transformationMethod is PasswordTransformationMethod)
        override val multiline: Boolean get() = view.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
        override val action: String get() = TvEditClassifier.actionName(view.imeOptions)
        override val hint: String? get() = view.hint?.toString()
        override val text: String get() = view.text?.toString().orEmpty()
        override fun replaceText(text: String) {
            view.setText(text)
            view.setSelection(view.length())
        }
        override fun submit() {
            view.onEditorAction(TvEditClassifier.actionId(view.imeOptions))
        }
        override fun hideKeyboard() {
            try {
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(view.windowToken, 0)
            } catch (_: Throwable) {
            }
        }
    }

    private val env = object : TvRemoteEnv {
        override fun front() = resumedActivity() != null
        override fun volumeSupported(): Boolean {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            return audio != null && !audio.isVolumeFixed
        }
        override fun focusedEdit(): TvEditField? {
            val activity = resumedActivity() ?: return null
            val root: View = TvKeyDispatcher.topWindowView(activity)
            val edit = root.findFocus() as? EditText ?: return null
            return if (edit.isShown) AndroidEdit(edit, context) else null
        }
        override fun dispatch(spec: com.lagradost.cloudstream3.lanlink.remote.RemoteKeySpec) = dispatcher.dispatch(spec)
        override fun post(action: () -> Unit) { handler.post(action) }
    }

    private val timers = object : RemoteTimers {
        override fun nowMs() = SystemClock.elapsedRealtime()
        override fun schedule(delayMs: Long, action: () -> Unit): RemoteTimerHandle {
            val r = Runnable { action() }
            handler.postDelayed(r, delayMs)
            return RemoteTimerHandle { handler.removeCallbacks(r) }
        }
    }

    private val core = TvRemoteCore<ReceiverSessionTransport>(env, timers, { session -> { status -> session.sendRemoteStatus(status) } })

    fun onSessionOpened(session: ReceiverSessionTransport) = core.onSessionOpened(session)
    fun onSessionClosed(session: ReceiverSessionTransport) = core.onSessionClosed(session)
    fun onPayload(session: ReceiverSessionTransport, payload: Any) = core.onPayload(session, payload)
}

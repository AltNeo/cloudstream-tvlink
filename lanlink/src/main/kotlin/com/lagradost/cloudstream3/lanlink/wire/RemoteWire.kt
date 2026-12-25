package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.Serializable

/** Keys the phone remote can press on the TV. Wire names are the enum names. */
@Serializable
enum class RemoteKeyCode { up, down, left, right, ok, back, home, playPause, volumeUp, volumeDown }

/**
 * down = key pressed, hold = heartbeat while still held (the TV releases the key when heartbeats
 * stop), up = released. Repeats and long press are generated on the TV from these.
 */
@Serializable
enum class RemoteKeyPhase { down, hold, up }

/** One key frame. [ks] is strictly increasing per session; stale/duplicate frames are dropped. */
@Serializable
data class RemoteKey(
    val ks: Long,
    val key: RemoteKeyCode,
    val phase: RemoteKeyPhase,
) {
    override fun toString(): String = "RemoteKey(key=$key, phase=$phase)"
}

/** Latest text for the focused TV field [gen]; [ts] is strictly increasing, latest wins. */
@Serializable
data class RemoteText(
    val gen: Long,
    val ts: Long,
    val text: String,
) {
    override fun toString(): String = "RemoteText(textLength=${text.length})"
}

/** Search/Done on the focused TV field [gen]. */
@Serializable
data class RemoteSubmit(
    val gen: Long,
    val ts: Long,
) {
    override fun toString(): String = "RemoteSubmit()"
}

/** The focused text field on the TV. [text] is null for password fields and never sent for them. */
@Serializable
data class RemoteEdit(
    val gen: Long,
    val password: Boolean = false,
    val multiline: Boolean = false,
    val action: String = "done",
    val hint: String? = null,
    val text: String? = null,
) {
    override fun toString(): String = "RemoteEdit(password=$password, hasText=${text != null})"
}

/** TV -> phone remote state; [front] is false when CloudStream is not in front on the TV. */
@Serializable
data class RemoteStatus(
    val sq: Long,
    val front: Boolean,
    val volume: Boolean = false,
    val edit: RemoteEdit? = null,
) {
    override fun toString(): String = "RemoteStatus(front=$front, volume=$volume, editing=${edit != null})"
}

object RemoteLimits {
    const val MAX_TEXT_CHARS = 500
    const val MAX_HINT_CHARS = 64
    const val MAX_KEY_BODY_UTF8_BYTES = 256
    const val MAX_TEXT_BODY_UTF8_BYTES = 4_096
    const val MAX_STATUS_BODY_UTF8_BYTES = 4_096
    const val CAPABILITY = "remote.v1"
    val EDIT_ACTIONS = setOf("search", "done", "go", "send", "next", "none")
}

/** Fail-closed validation; names only fields and bounds, never echoes text. */
object RemoteValidation {
    fun validateKey(value: RemoteKey) {
        if (value.ks < 0L) throw WireFormatException("RemoteKey.ks is out of bounds")
    }

    fun validateText(value: RemoteText) {
        if (value.gen < 0L || value.ts < 0L) throw WireFormatException("RemoteText counters are out of bounds")
        validateTextValue("RemoteText.text", value.text)
    }

    fun validateSubmit(value: RemoteSubmit) {
        if (value.gen < 0L || value.ts < 0L) throw WireFormatException("RemoteSubmit counters are out of bounds")
    }

    fun validateStatus(value: RemoteStatus) {
        if (value.sq < 0L) throw WireFormatException("RemoteStatus.sq is out of bounds")
        val edit = value.edit ?: return
        if (edit.gen < 0L) throw WireFormatException("RemoteEdit.gen is out of bounds")
        if (edit.action !in RemoteLimits.EDIT_ACTIONS) throw WireFormatException("RemoteEdit.action is unknown")
        edit.hint?.let {
            if (it.length > RemoteLimits.MAX_HINT_CHARS) throw WireFormatException("RemoteEdit.hint is too long")
        }
        if (edit.password && edit.text != null) {
            throw WireFormatException("RemoteEdit must not carry password text")
        }
        edit.text?.let { validateTextValue("RemoteEdit.text", it) }
    }

    private fun validateTextValue(field: String, text: String) {
        if (text.length > RemoteLimits.MAX_TEXT_CHARS) throw WireFormatException("$field is too long")
        if (text.any { it == '\u0000' }) throw WireFormatException("$field contains NUL")
    }
}

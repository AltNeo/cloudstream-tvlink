package com.lagradost.cloudstream3.tvlink

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.lagradost.cloudstream3.lanlink.wire.HandoffLimits

/** Phone display name shown to TVs. Display only: never an identity or routing key. */
internal object TvLinkDeviceName {
    const val SETTINGS_KEY = "device_name"
    const val FALLBACK = "Phone"
    const val MAX_UTF8_BYTES = HandoffLimits.MAX_NAME_UTF8_BYTES

    /** Settings.Global device_name, then Build.MODEL, then the fixed fallback. */
    fun phone(context: Context): String {
        val configured = try {
            Settings.Global.getString(context.contentResolver, SETTINGS_KEY)
        } catch (_: Throwable) {
            null
        }
        return choose(configured, Build.MODEL)
    }

    /** Pure preference/fallback order used by [phone] and unit tests. */
    fun choose(configuredDeviceName: String?, model: String?): String =
        cleanOrNull(configuredDeviceName) ?: cleanOrNull(model) ?: FALLBACK

    fun clean(raw: String?, fallback: String = FALLBACK): String =
        cleanOrNull(raw) ?: fallback

    /**
     * Same wire/display name bounds as ProfileBindingOffer.phoneName: printable non-blank
     * metadata text (no controls/formats/separators/surrogates) within 256 UTF-8 bytes.
     */
    fun cleanOrNull(raw: String?, maxBytes: Int = MAX_UTF8_BYTES): String? {
        if (raw == null || maxBytes <= 0) return null
        val out = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < raw.length) {
            val codePoint = raw.codePointAt(index)
            index += Character.charCount(codePoint)
            if (isForbidden(codePoint)) continue
            val part = String(Character.toChars(codePoint))
            val size = part.toByteArray(Charsets.UTF_8).size
            if (bytes + size > maxBytes) break
            out.append(part)
            bytes += size
        }
        return out.toString().trim().ifEmpty { null }
    }

    private fun isForbidden(codePoint: Int): Boolean {
        if (Character.isISOControl(codePoint)) return true
        return when (Character.getType(codePoint)) {
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt() -> true
            else -> false
        }
    }
}

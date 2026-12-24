package com.lagradost.cloudstream3.tvlink.handoff

/** Marker for TV-reconstructed player links whose diagnostics are redacted. */
internal interface RedactedPlayerLink

/**
 * Read-through view of a rebuilt TV request-header map whose diagnostics never print names or
 * values. Delegates all Map operations and equality/hashCode to the validated wire map.
 */
internal class RedactedHeadersMap(
    private val delegate: Map<String, String>,
) : Map<String, String> by delegate {
    override fun toString(): String = "Headers(count=${delegate.size})"

    override fun equals(other: Any?): Boolean = when (other) {
        is RedactedHeadersMap -> delegate == other.delegate
        else -> delegate == other
    }

    override fun hashCode(): Int = delegate.hashCode()
}

internal fun Map<String, String>.redactedHeaders(): Map<String, String> =
    RedactedHeadersMap(this)

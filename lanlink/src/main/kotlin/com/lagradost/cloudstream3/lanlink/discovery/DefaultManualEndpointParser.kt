package com.lagradost.cloudstream3.lanlink.discovery

object DefaultManualEndpointParser : ManualEndpointParser {
    override fun parse(value: String): ManualEndpoint? =
        throw NotImplementedError("TVLINK-RED:manual_endpoint_accepts_numeric_addresses|manual_endpoint_rejects_ambiguous_input")
}

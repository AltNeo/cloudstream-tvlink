package com.lagradost.cloudstream3.lanlink.discovery

data class ManualEndpoint(val host: String, val port: Int)

interface ManualEndpointParser {
    fun parse(value: String): ManualEndpoint?
}

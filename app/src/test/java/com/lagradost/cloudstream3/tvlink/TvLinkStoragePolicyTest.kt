package com.lagradost.cloudstream3.tvlink

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Test

class TvLinkStoragePolicyTest {
    @Test
    fun backup_rules_do_not_name_tv_link_paths() {
        listOf("backup_descriptor.xml", "data_extraction_rules.xml").forEach { name ->
            val file = File("src/main/res/xml", name)
            val elements = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
                .getElementsByTagName("*")
            for (index in 0 until elements.length) {
                val path = elements.item(index).attributes.getNamedItem("path")?.nodeValue.orEmpty()
                assertFalse("$name names a TV Link path: $path", path.split('/').any { it == "tvlink" })
            }
        }
    }

    @Test
    fun storage_sources_do_not_log() {
        val packageDirectory = File("src/main/java/com/lagradost/cloudstream3/tvlink")
        val forbidden = Regex("""\bLog\s*\.|\bprintln\s*\(""")
        listOf("TvLinkStorageWiring.kt", "TvLinkStateStore.kt").forEach { name ->
            assertFalse("$name contains a logging call", forbidden.containsMatchIn(File(packageDirectory, name).readText()))
        }
    }
}

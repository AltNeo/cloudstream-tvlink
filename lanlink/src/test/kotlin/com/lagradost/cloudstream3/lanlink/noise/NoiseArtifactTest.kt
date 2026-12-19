package com.lagradost.cloudstream3.lanlink.noise

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseArtifactTest {
    @Test(timeout = 45_000)
    fun noise_private_artifact_reproducible() {
        withFixture { directory, input ->
            val artifact = File(directory, "isolated.jar")
            val build = run(directory, "--final-artifact", input.path, artifact.path)
            assertEquals(build.output, 0, build.exit)
            val verify = run(directory, "--verify-final-artifact", artifact.path)
            assertEquals(verify.output, 0, verify.exit)
            val digest = MessageDigest.getInstance("SHA-256").digest(artifact.readBytes())
                .joinToString("") { "%02x".format(it) }
            assertEquals("aaeadfe345755f01a584a4e750c093d8163da1b4a5b7b182de79f7c2ead1faec", digest)
            JarFile(artifact).use { jar ->
                val names = jar.entries().asSequence().map { it.name }.toSet()
                val manifest = jar.getInputStream(jar.getJarEntry("META-INF/TVLINK-BC-MANIFEST.txt"))
                    .bufferedReader().use { it.readLines() }
                val classes = manifest.filter { it.startsWith("class=") }.map { it.removePrefix("class=") }.toSet()
                assertEquals(362, classes.size)
                assertEquals(classes, names.filter { it.endsWith(".class") }.toSet())
                assertTrue("Redistributed artifact includes the upstream notice", "META-INF/LICENSE.md" in names)
                assertFalse(names.any { it.startsWith("org/bouncycastle/") || it.startsWith("META-INF/services/") })
            }
            artifact.appendBytes(byteArrayOf(1))
            val tampered = run(directory, "--verify-final-artifact", artifact.path)
            assertTrue(tampered.output, tampered.exit != 0)
            assertTrue(tampered.output, tampered.output.contains("E_BC_ARTIFACT_HASH"))
        }
    }

    @Test(timeout = 45_000)
    fun noise_private_artifact_rejects_changed_input() {
        withFixture { directory, input ->
            val tampered = input.copyTo(File(directory, "modified.jar"))
            tampered.appendBytes(byteArrayOf(1))
            val artifact = File(directory, "isolated.jar")
            val result = run(directory, "--final-artifact", tampered.path, artifact.path)
            assertTrue(result.output, result.exit != 0)
            assertTrue(result.output, result.output.contains("E_BC_HASH"))
            assertFalse(artifact.exists())
        }
    }

    private data class Result(val exit: Int, val output: String)

    private fun run(directory: File, vararg args: String): Result {
        val output = File(directory, "process-output")
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val transformer = fixtureProperty("noise.bc.transformer")
        val process = ProcessBuilder(java, transformer, *args)
            .redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("Transformer did not finish", process.waitFor(15, TimeUnit.SECONDS))
            return Result(process.exitValue(), output.readText())
        } finally {
            process.destroyForcibly()
        }
    }

    private fun fixtureProperty(name: String): String =
        checkNotNull(System.getProperty(name)) { "Run with the LAN Link Gradle suite to set $name" }

    private fun withFixture(block: (File, File) -> Unit) {
        val input = File(fixtureProperty("noise.bc.input"))
        val directory = Files.createTempDirectory("tvlink-bc-qa-").toFile()
        try {
            block(directory, input)
        } finally {
            directory.deleteRecursively()
        }
    }
}

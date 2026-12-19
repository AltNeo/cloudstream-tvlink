package com.lagradost.cloudstream3.lanlink.noise

import java.io.File
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.concurrent.TimeUnit
import javax.tools.ToolProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseArtifactWiringTest {
    @Test(timeout = 180_000)
    fun noise_runtime_wiring_ignores_stale_legacy_jar() = inScratchDirectory { directory ->
        val build = directory.resolve("build")
        val generated = build.resolve("generated/noise")
        val artifact = generated.resolve("bc-raw-x25519-final.jar")
        val legacy = generated.resolve("bc-lightweight-private.jar")
        generated.mkdirs()
        JarOutputStream(legacy.outputStream()).use { jar ->
            jar.putNextEntry(JarEntry("legacy/retired.txt"))
            jar.write(1)
            jar.closeEntry()
        }
        val init = directory.resolve("check-runtime-wiring.gradle")
        init.writeText(
            """
            gradle.beforeProject { p ->
                if (p.path != ':lanlink') return
                p.layout.buildDirectory.set(new File(System.getProperty('tvlink.noise.project.build')))
                p.afterEvaluate {
                    p.tasks.register('reportNoiseWiring') {
                        def runtime = p.configurations.runtimeClasspath
                        def tests = p.configurations.testRuntimeClasspath
                        dependsOn(runtime, tests)
                        doLast {
                            [runtime, tests].each { configuration ->
                                configuration.files.each { file ->
                                    println("TVLINK_CP=" + configuration.name + ":" + file.name)
                                }
                            }
                        }
                    }
                }
            }
            """.trimIndent(),
        )
        val command = gradle(directory) + arrayOf(
            "--no-configuration-cache", "-I", init.path,
            "-Dtvlink.noise.project.build=${build.path}", ":lanlink:reportNoiseWiring",
        )
        val output = run(directory, *command)
        for (configuration in listOf("runtimeClasspath", "testRuntimeClasspath")) {
            val prefix = "TVLINK_CP=$configuration:"
            val names = output.lineSequence().filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix) }.toList()
            assertEquals("Exactly one qualified artifact in $configuration", 1, names.count { it == artifact.name })
            assertFalse("No raw or retired artifact in $configuration", names.any {
                it == legacy.name || it.startsWith("bcprov-jdk18on-")
            })
        }
        assertTrue("Stale fixture remains present during resolution", legacy.isFile)

        artifact.appendBytes(byteArrayOf(1))
        val corrupted = runProcess(directory, *(command + arrayOf("-x", ":lanlink:generateRawX25519Artifact")))
        assertTrue(corrupted.output, corrupted.exit != 0)
        assertTrue(
            "Consumer must fail verification: ${corrupted.output}",
            corrupted.output.contains("E_BC_ARTIFACT_HASH"),
        )
    }

    @Test(timeout = 30_000)
    fun noise_closure_retains_descriptor_only_classes() = inScratchDirectory { directory ->
        val source = File(directory, "Owner.java")
        source.writeText(
            """
            package org.bouncycastle.crypto.digests;
            import java.util.List;
            class Owner {
                DescriptorField field;
                DescriptorMethod method(DescriptorArray[] input) { return null; }
                List<DescriptorGeneric> signatures;
            }
            class DescriptorField {}
            class DescriptorMethod {}
            class DescriptorArray {}
            class DescriptorGeneric {}
            """.trimIndent(),
        )
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "Run under host JDK 17" }
        assertEquals(0, compiler.run(null, null, null, "-d", directory.path, source.path))
        val prefix = "org/bouncycastle/crypto/digests/"
        val owner = File(directory, "${prefix}Owner.class")
        val transformer = checkNotNull(System.getProperty("noise.bc.transformer"))
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val result = run(directory, java, transformer, "--class-references", owner.path)
        for (reference in listOf("DescriptorField", "DescriptorMethod", "DescriptorArray", "DescriptorGeneric")) {
            assertTrue(result, "$prefix$reference.class" in result.lineSequence().toSet())
        }
    }

    @Test(timeout = 265_000)
    fun noise_build_reuses_configuration_cache() = inScratchDirectory { directory ->
        val help = gradle(directory) + ":lanlink:help"
        val init = File(directory, "reject-eager-resolution.gradle")
        init.writeText(
            "gradle.beforeProject { p -> if (p.path == ':lanlink') p.configurations.configureEach { c -> " +
                "if (c.name == 'noiseBcInput') c.setCanBeResolved(false) } }",
        )
        run(directory, *help, "--no-configuration-cache", "-I", init.path)
        val cached = help + arrayOf("--configuration-cache", "--configuration-cache-problems=fail")
        run(directory, *cached)
        val repeated = run(directory, *cached)
        assertTrue(repeated, repeated.contains("Reusing configuration cache"))
    }

    private fun gradle(directory: File): Array<String> {
        val root = File("..").canonicalFile
        return arrayOf(
            File(root, "gradlew").path, "-p", root.path, "--offline", "--console=plain",
            "--project-cache-dir", directory.resolve("project-cache").path,
        )
    }

    private data class ProcessResult(val exit: Int, val output: String)

    private fun run(directory: File, vararg command: String): String {
        val result = runProcess(directory, *command)
        assertEquals(result.output, 0, result.exit)
        return result.output
    }

    private fun runProcess(directory: File, vararg command: String): ProcessResult {
        val output = File(directory, "process-output")
        val process = ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("Child process did not finish", process.waitFor(85, TimeUnit.SECONDS))
            return ProcessResult(process.exitValue(), output.readText())
        } finally {
            process.destroyForcibly()
        }
    }

    private fun inScratchDirectory(action: (File) -> Unit) {
        val directory = Files.createTempDirectory("tvlink-noise-wiring-").toFile()
        try {
            action(directory)
        } finally {
            directory.deleteRecursively()
        }
    }
}

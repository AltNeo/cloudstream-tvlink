import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(libs.versions.jvmTarget.get()))
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(libs.versions.jvmTarget.get().toInt())
}

val noiseBcInput by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies.add(noiseBcInput.name, "org.bouncycastle:bcprov-jdk18on:1.87")

abstract class NoiseBcArguments : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val inputFile: RegularFileProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    override fun asArguments(): Iterable<String> =
        listOf(inputFile.get().asFile.absolutePath, outputFile.get().asFile.absolutePath)
}

abstract class NoiseVerifyArguments : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val artifact: RegularFileProperty

    override fun asArguments(): Iterable<String> =
        listOf("--verify-final-artifact", artifact.get().asFile.absolutePath)
}

abstract class NoiseArtifactTestArguments : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val transformer: RegularFileProperty

    override fun asArguments(): Iterable<String> = listOf(
        "-Dnoise.bc.input=${sourceJar.get().asFile.absolutePath}",
        "-Dnoise.bc.transformer=${transformer.get().asFile.absolutePath}",
    )
}

val rawX25519Artifact = layout.buildDirectory.file("generated/noise/bc-raw-x25519-final.jar")
val rawX25519VerificationStamp = layout.buildDirectory.file("generated/noise/bc-raw-x25519-final.verified")
val noiseBcInputFile = noiseBcInput.elements.map { files -> files.single().asFile }
val noiseBcTransformer = layout.projectDirectory.file("tools/MinimizeBc.java")
val hostJavaVersion = System.getProperty("java.specification.version")
if (hostJavaVersion != "17") {
    throw GradleException("The artifact transformer requires host JDK 17, but Gradle is running on Java $hostJavaVersion.")
}
val javaExecutable = File(System.getProperty("java.home"), "bin/java").absolutePath

val generateRawX25519Artifact by tasks.registering(Exec::class) {
    inputs.file(noiseBcInputFile).withPathSensitivity(PathSensitivity.NONE)
    inputs.file(noiseBcTransformer).withPathSensitivity(PathSensitivity.NONE)
    outputs.file(rawX25519Artifact)
    executable(javaExecutable)
    args(noiseBcTransformer.asFile.absolutePath, "--final-artifact")
    argumentProviders.add(objects.newInstance<NoiseBcArguments>().apply {
        inputFile.fileProvider(noiseBcInputFile)
        outputFile.set(rawX25519Artifact)
    })
}

val verifyRawX25519Artifact by tasks.registering(Exec::class) {
    val verificationStamp = rawX25519VerificationStamp
    dependsOn(generateRawX25519Artifact)
    inputs.file(rawX25519Artifact).withPathSensitivity(PathSensitivity.NONE)
    inputs.file(noiseBcTransformer).withPathSensitivity(PathSensitivity.NONE)
    outputs.file(verificationStamp)
    executable(javaExecutable)
    args(noiseBcTransformer.asFile.absolutePath)
    argumentProviders.add(objects.newInstance<NoiseVerifyArguments>().apply {
        artifact.set(rawX25519Artifact)
    })
    doLast {
        val stamp = verificationStamp.get().asFile
        stamp.parentFile.mkdirs()
        stamp.writeText("verified\n")
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(files(rawX25519Artifact).builtBy(verifyRawX25519Artifact))
    testImplementation(libs.junit)
}

tasks.test {
    jvmArgumentProviders.add(objects.newInstance<NoiseArtifactTestArguments>().apply {
        sourceJar.fileProvider(noiseBcInput.elements.map { it.single().asFile })
        transformer.set(layout.projectDirectory.file("tools/MinimizeBc.java"))
    })
}

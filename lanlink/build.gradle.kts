import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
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
    @get:Input
    abstract val inputPath: Property<String>

    @get:Input
    abstract val outputPath: Property<String>

    override fun asArguments(): Iterable<String> = listOf(inputPath.get(), outputPath.get())
}

abstract class NoiseVerifyArguments : CommandLineArgumentProvider {
    @get:Input
    abstract val artifactPath: Property<String>

    override fun asArguments(): Iterable<String> = listOf("--verify-final-artifact", artifactPath.get())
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
val noiseBcInputFile = noiseBcInput.elements.map { files -> files.single().asFile }
val noiseBcTransformer = layout.projectDirectory.file("tools/MinimizeBc.java")
val hostJavaVersion = System.getProperty("java.specification.version")
if (hostJavaVersion != "17") {
    throw GradleException("The artifact transformer requires host JDK 17, but Gradle is running on Java $hostJavaVersion.")
}
val javaExecutable = File(System.getProperty("java.home"), "bin/java").absolutePath

val generateRawX25519Artifact by tasks.registering(Exec::class) {
    inputs.file(noiseBcInputFile)
    inputs.file(noiseBcTransformer)
    outputs.file(rawX25519Artifact)
    executable(javaExecutable)
    args(noiseBcTransformer.asFile.absolutePath, "--final-artifact")
    argumentProviders.add(objects.newInstance<NoiseBcArguments>().apply {
        inputPath.set(noiseBcInputFile.map { it.absolutePath })
        outputPath.set(rawX25519Artifact.map { it.asFile.absolutePath })
    })
}

val verifyRawX25519Artifact by tasks.registering(Exec::class) {
    dependsOn(generateRawX25519Artifact)
    inputs.file(rawX25519Artifact)
    inputs.file(noiseBcTransformer)
    executable(javaExecutable)
    args(noiseBcTransformer.asFile.absolutePath)
    argumentProviders.add(objects.newInstance<NoiseVerifyArguments>().apply {
        artifactPath.set(rawX25519Artifact.map { it.asFile.absolutePath })
    })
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

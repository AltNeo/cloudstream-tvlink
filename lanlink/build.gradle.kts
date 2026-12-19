import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(libs.versions.jvmTarget.get()))
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    testImplementation(libs.junit)
}

private val noiseBcInput by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies.add(noiseBcInput.name, "org.bouncycastle:bcprov-jdk18on:1.87")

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

tasks.test {
    jvmArgumentProviders.add(objects.newInstance<NoiseArtifactTestArguments>().apply {
        sourceJar.fileProvider(noiseBcInput.elements.map { it.single().asFile })
        transformer.set(layout.projectDirectory.file("tools/MinimizeBc.java"))
    })
}

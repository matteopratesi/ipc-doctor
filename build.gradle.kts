// SPDX-License-Identifier: Apache-2.0
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

group = "io.github.matteopratesi"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.github.ajalt.clikt:clikt-core:5.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Java 21 bytecode and API, whatever JDK (21 or later) runs the build.
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        freeCompilerArgs.add("-Xjdk-release=21")
        allWarningsAsErrors = true
    }
}

application {
    mainClass = "io.github.matteopratesi.ipcdoctor.cli.MainKt"
}

tasks.test {
    useJUnitPlatform()
    val testdata = layout.projectDirectory.dir("testdata/pidin")
    val scripts = layout.projectDirectory.dir("scripts")
    val captureScript = scripts.file("capture.sh")
    val scratch = layout.buildDirectory.dir("tmp/test-files")
    val rawSamples = providers.environmentVariable("IPCD_RAW_SAMPLES").orElse("")
    // Not sources: without these the task stays up to date when they change.
    inputs.dir(testdata).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(scripts).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("rawSamples", rawSamples)
    // The files that RawSamplesTest reads. A directory that does not exist is no error here: the tests fail.
    if (rawSamples.get().isNotEmpty()) {
        inputs.files(rawSamples).withPropertyName("rawSampleFiles").withPathSensitivity(PathSensitivity.RELATIVE)
    }
    systemProperty("ipcd.testdata", testdata.asFile.path)
    systemProperty("ipcd.captureScript", captureScript.asFile.path)
    systemProperty("ipcd.scripts", scripts.asFile.path)
    systemProperty("ipcd.version", version.toString())
    systemProperty("java.io.tmpdir", scratch.get().asFile.path)
    doFirst { scratch.get().asFile.mkdirs() }
    testLogging { events("failed", "skipped") }
}

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin { jvmToolchain(17) }

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    // The app supplies the Android build of QuickJS; tests use the desktop JVM build.
    compileOnly("io.github.dokar3:quickjs-kt:1.1.4")
    testImplementation("io.github.dokar3:quickjs-kt:1.1.4")
    // ONNX Runtime's Java API. Its native library is not part of the app: the user installs it as a
    // runtime. Tests use the desktop build.
    compileOnly("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

tasks.test {
    useJUnitPlatform()
    // Speech tests run only when the Whisper files are present locally; they are not downloaded by the build.
    System.getenv("BUGOS_ANDROID_LLAMA_DIR")?.let { systemProperty("bugos.androidLlama", it) }
    System.getenv("BUGOS_LLAMA_DIR")?.let { systemProperty("bugos.llama", it) }
    System.getenv("BUGOS_WHISPER_DIR")?.let { systemProperty("bugos.whisper", it) }
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = false; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

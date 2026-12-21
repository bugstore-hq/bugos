plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.localml.bugos"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "dev.localml.bugos"
        minSdk = 31 // Android 12
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // The Bugstore catalogue this build installs from, and the organisation key it must be signed with:
        // -Pbugstore.url=https://… -Pbugstore.key=<base64 public key from bug-store/registry/org.json>. Without both, Bugstore is empty.
        buildConfigField("String", "BUGSTORE_URL", "\"${(project.findProperty("bugstore.url") as String?).orEmpty()}\"")
        // Where the on-device search runtime is downloaded from, for trying a build that is not published yet.
        buildConfigField("String", "SEARCH_RUNTIME_URL", "\"${(project.findProperty("search.url") as String?).orEmpty()}\"")
        buildConfigField("String", "BUGSTORE_KEY", "\"${(project.findProperty("bugstore.key") as String?).orEmpty()}\"")
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // ONNX Runtime's native library is deliberately left out of the app: the user installs it as a runtime.
    packaging { jniLibs { excludes += setOf("**/libonnxruntime.so", "**/libonnxruntime4j_jni.so") } }
    packaging { resources { excludes += setOf("META-INF/versions/**", "META-INF/*.md", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/INDEX.LIST", "META-INF/AL2.0", "META-INF/LGPL2.1") } }
}

dependencies {
    implementation(project(":core"))
    implementation("io.github.dokar3:quickjs-kt:1.1.4")
    // Android's process-isolated JavaScript sandbox, for code an app asks BugOS to run (ctx.code.run).
    implementation("androidx.javascriptengine:javascriptengine:1.0.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    // Java API only (about 150 KB); see the jniLibs exclusion above.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-process:2.11.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0") // background update checks
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.camera:camera-core:1.7.0")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")

    // On-device models: text recognition is bundled; translation packs download once per language.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "jav.brain.android"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        // Same ID for debug and release: same app, debug just adds the debug UI.
        applicationId = "com.codrutsoft.jav.brain"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }


    buildTypes {
        debug {
            resValue("string", "app_name", "Jav Brain (debug)")
            // llama.cpp is unusably slow unoptimized; the CMake args above force Release for debug too.
        }
        release {
            isMinifyEnabled = false
            resValue("string", "app_name", "Jav Brain")
            // TODO: real signing config. Debug key for now so the APK installs.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures { resValues = true }

    // The model (1.3 GB+) is not in the APK: ./gradlew :app-android:pushModel copies it to the app's external files dir.

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        resources.excludes += listOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties", "META-INF/*.kotlin_module",
            "META-INF/LICENSE.md", "META-INF/LICENSE-notice.md", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        // The NPU loader (FastRPC) opens libggml-htp-v73.so by path: native libraries must be extracted on install.
        jniLibs.useLegacyPackaging = true
    }
}

kotlin { jvmToolchain(21) }

/** adb push of the default model (BrainConfig.model.path) to /sdcard/Android/data/<app>/files/models/. */
val pushModel by tasks.registering(Exec::class) {
    group = "install"
    description = "Copies the default LLM to the phone over adb"
    val model = "llm/Qwen3.5-2B-Q4_0.gguf"   // Q4_0: what the NPU runs (the CPU too)
    val dest = "/sdcard/Android/data/com.codrutsoft.jav.brain/files/models/$model"
    commandLine("sh", "-c", "adb shell mkdir -p ${dest.substringBeforeLast('/')} && adb push ${rootProject.file("models/$model").absolutePath} $dest")
}

dependencies {
    implementation(project(":android-host"))
    implementation(libs.androidx.core)
    implementation(libs.coroutines.android)
    // Release builds ship without Compose or the debug UI.
    debugImplementation(project(":debug-ui"))
    debugImplementation(libs.androidx.activity.compose)
    releaseCompileOnly(libs.compose.runtime)
}

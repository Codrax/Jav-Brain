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
        externalNativeBuild { cmake { arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_static") } }
    }

    // libjavllama: llama.cpp + JNI wrapper, same CMake project as the desktop build.
    externalNativeBuild { cmake { path = rootProject.file("native/CMakeLists.txt") } }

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
        resources.excludes += listOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties", "META-INF/*.kotlin_module")
    }
}

kotlin { jvmToolchain(21) }

/** adb push of the default model (BrainConfig.model.path) to /sdcard/Android/data/<app>/files/models/. */
val pushModel by tasks.registering(Exec::class) {
    group = "install"
    description = "Copies the default LLM to the phone over adb"
    val model = "llm/Qwen3.5-2B-Q4_K_M.gguf"
    val dest = "/sdcard/Android/data/com.codrutsoft.jav.brain/files/models/$model"
    commandLine("sh", "-c", "adb shell mkdir -p ${dest.substringBeforeLast('/')} && adb push ${rootProject.file("models/$model").absolutePath} $dest")
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.core)
    implementation(libs.coroutines.android)
    // Release builds ship without Compose or the debug UI.
    debugImplementation(project(":debug-ui"))
    debugImplementation(libs.androidx.activity.compose)
    releaseCompileOnly(libs.compose.runtime)
}


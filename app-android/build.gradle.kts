plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Phone NPU (Snapdragon Hexagon): built when the Hexagon SDK is installed (HEXAGON_SDK_ROOT, or the default place
// ~/.local/share/hexagon/6.7.0.0). Without it the app builds CPU-only.
val hexagonSdk = (System.getenv("HEXAGON_SDK_ROOT") ?: (System.getProperty("user.home") + "/.local/share/hexagon/6.7.0.0")).let(::File)
val hexagonTools = File(hexagonSdk, "tools/HEXAGON_Tools/21.0.04")
val htpOut = layout.buildDirectory.dir("htp/arm64-v8a").get().asFile
/** The CMake on the PATH ("4.5.2"), if any. */
val systemCmakeVersion: String? = runCatching {
    val out = providers.exec { commandLine("cmake", "--version"); isIgnoreExitValue = true }.standardOutput.asText.get()
    Regex("""cmake version (\d+\.\d+\.\d+)""").find(out)?.groupValues?.get(1)
}.getOrNull()
val npuArgs = if (File(hexagonTools, "Tools/bin/hexagon-clang").isFile) listOf(
    "-DJAV_NPU=ON", "-DHEXAGON_SDK_ROOT=${hexagonSdk.absolutePath}", "-DHEXAGON_TOOLS_ROOT=${hexagonTools.absolutePath}",
    "-DJAV_HTP_OUT=${htpOut.absolutePath}",
) else emptyList()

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
        externalNativeBuild { cmake { arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_static") + npuArgs } }
    }

    // NDK 29: what llama.cpp's Hexagon (NPU) build is validated against.
    ndkVersion = "29.0.14206865"

    // libjavllama: llama.cpp + JNI wrapper, same CMake project as the desktop build. The NPU half needs CMake ≥ 3.22.2,
    // newer than the SDK's 3.22.1: with the NPU, use the CMake on the PATH (AGP finds it by version).
    externalNativeBuild { cmake {
        path = rootProject.file("native/CMakeLists.txt")
        if (npuArgs.isNotEmpty()) systemCmakeVersion?.let { version = it }
    } }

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

    // The NPU half, copied out of the CMake build (see native/CMakeLists.txt).
    sourceSets.getByName("main").jniLibs.directories.add(htpOut.parentFile.absolutePath)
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
    implementation(project(":core"))
    implementation(libs.androidx.core)
    implementation(libs.coroutines.android)
    // Release builds ship without Compose or the debug UI.
    debugImplementation(project(":debug-ui"))
    debugImplementation(libs.androidx.activity.compose)
    releaseCompileOnly(libs.compose.runtime)
}

// The NPU library is produced by the CMake build: merge it only after the native build ran.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(tasks.matching { it.name.startsWith("buildCMake") })
}

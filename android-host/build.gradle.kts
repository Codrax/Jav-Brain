// The module's Android host (engine owner, platform pieces): used by this repo's app and bundled by the Javy app.
plugins {
    alias(libs.plugins.android.library)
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
    namespace = "jav.brain.host"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        minSdk = 26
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
    // The NPU half, copied out of the CMake build (see native/CMakeLists.txt). The app must extract native
    // libraries (packaging.jniLibs.useLegacyPackaging): FastRPC opens libggml-htp-v73.so by path.
    sourceSets.getByName("main").jniLibs.directories.add(htpOut.parentFile.absolutePath)
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin { jvmToolchain(21) }

dependencies {
    api(project(":core"))
    implementation(libs.androidx.core)
    implementation(libs.coroutines.android)
}

// The NPU library is produced by the CMake build: merge it only after the native build ran.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(tasks.matching { it.name.startsWith("buildCMake") })
}

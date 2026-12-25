import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core"))
    implementation(project(":debug-ui"))
    implementation(compose.desktop.currentOs)
    implementation(libs.coroutines.swing)
    runtimeOnly("org.slf4j:slf4j-nop:2.0.17")
}

// ---- libjavllama for this machine (llama.cpp + JNI wrapper, CMake + host compiler) -----------------
val nativeSrc = rootProject.file("native")
val nativeOut = layout.buildDirectory.dir("native")
val jdkHome = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
    .map { it.metadata.installationPath.asFile.absolutePath }

val cmakeConfigure by tasks.registering(Exec::class) {
    group = "native"
    inputs.file(nativeSrc.resolve("CMakeLists.txt"))
    inputs.property("cpuOnly", providers.gradleProperty("jav.cpu").orElse("false"))
    outputs.file(nativeOut.map { it.file("CMakeCache.txt") })
    environment("JAVA_HOME", jdkHome.get())
    // GPU (Vulkan) when the headers and the shader compiler are installed; -Pjav.cpu=true forces a CPU-only build.
    val vulkan = providers.gradleProperty("jav.cpu").orNull != "true" &&
        (File("/usr/include/vulkan/vulkan.h").isFile || System.getenv("VULKAN_SDK") != null) &&
        System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, "glslc").canExecute() || File(it, "glslc.exe").isFile }
    commandLine("cmake", "-S", nativeSrc.absolutePath, "-B", nativeOut.get().asFile.absolutePath, "-DCMAKE_BUILD_TYPE=Release", "-DJAV_VULKAN=${if (vulkan) "ON" else "OFF"}")
}

val buildNative by tasks.registering(Exec::class) {
    group = "native"
    description = "Builds libjavllama for the desktop JVM"
    dependsOn(cmakeConfigure)
    inputs.dir(nativeSrc.resolve("jni"))
    inputs.file(nativeSrc.resolve("CMakeLists.txt"))
    outputs.dir(nativeOut)
    val jobs = Runtime.getRuntime().availableProcessors()
    commandLine("cmake", "--build", nativeOut.get().asFile.absolutePath, "--target", "javllama", "-j", "$jobs")
}

val libPath = nativeOut.map { it.asFile.absolutePath }

compose.desktop {
    application {
        mainClass = "jav.brain.desktop.MainKt"
        args += listOf("--models", rootProject.file("models").absolutePath)
        jvmArgs += listOf("-Djava.library.path=${libPath.get()}")
        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Msi)
            packageName = "jav-brain"
            packageVersion = "0.1.0"
        }
    }
}

tasks.matching { it.name == "run" }.configureEach { dependsOn(buildNative) }

// Same as `run`, but with the realtime debug window.
tasks.register<JavaExec>("runDebug") {
    group = "application"
    description = "Run the brain with the debug UI"
    dependsOn("jar", buildNative)
    mainClass.set("jav.brain.desktop.MainKt")
    classpath = sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    jvmArgs("-Djava.library.path=${libPath.get()}")
    args("--models", rootProject.file("models").absolutePath, "--debug-ui")
    workingDir = rootProject.projectDir
}

// Prints the runtime classpath, for running with plain `java` (scripts, tests). Also builds the native lib.
tasks.register("printClasspath") {
    val cp = sourceSets["main"].runtimeClasspath
    val jar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    dependsOn("jar", buildNative)
    doLast { println((listOf(jar.get().asFile) + cp.files).joinToString(":")) }
}

# libjavllama: JNI wrapper around llama.cpp. Built for the desktop JVM (host compiler, see
# app-desktop/build.gradle.kts) and for Android (NDK, externalNativeBuild in app-android).
cmake_minimum_required(VERSION 3.22)
project(javllama C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if (NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

# llama + ggml as static libraries inside the one JNI .so
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)    # ggml's own thread pool: no libomp/libgomp to ship

if (ANDROID)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    if (ANDROID_ABI STREQUAL "arm64-v8a")
        # Snapdragon 8 Gen 2 (S23): fp16 + dot product + int8 matmul.
        set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16+dotprod+i8mm" CACHE STRING "" FORCE)
    endif()
endif()

# Desktop GPU: -DJAV_VULKAN=ON (needs vulkan-headers + glslc). app-desktop turns it on when both are there.
option(JAV_VULKAN "Build llama.cpp with the Vulkan backend" OFF)
if (JAV_VULKAN AND NOT ANDROID)
    set(GGML_VULKAN ON CACHE BOOL "" FORCE)
endif()

# Phone NPU: -DJAV_NPU=ON on Android arm64 with HEXAGON_SDK_ROOT / HEXAGON_TOOLS_ROOT (the app's Gradle build passes
# them when the Hexagon SDK is installed). Builds llama.cpp's Hexagon backend; the NPU half (libggml-htp-v73.so,
# the Snapdragon 8 Gen 2's DSP) is copied to JAV_HTP_OUT for the APK.
option(JAV_NPU "Build llama.cpp with the Hexagon NPU backend (Android arm64)" OFF)
set(JAV_HTP_OUT "" CACHE PATH "Where to copy the NPU library (libggml-htp-*.so)")
if (JAV_NPU AND ANDROID AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_HEXAGON ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
    set(PREBUILT_LIB_DIR "android_aarch64" CACHE STRING "" FORCE)
    set(JAV_WITH_NPU ON)
endif()

# Image understanding (Qwen3.5's vision file, mmproj-*.gguf): llama.cpp's multimodal library, standalone.
set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
set(MTMD_VIDEO OFF CACHE BOOL "" FORCE)
add_subdirectory(llama.cpp)

find_package(JNI QUIET)   # desktop only; the NDK provides jni.h itself
add_library(javllama SHARED jni/jav_llama.cpp)
target_link_libraries(javllama PRIVATE llama mtmd)
if (JAV_WITH_NPU)
    # The NPU library is built by an ExternalProject (Hexagon compiler); build v73 and ship it next to libjavllama.
    add_dependencies(javllama htp-v73)
    target_compile_definitions(javllama PRIVATE JAV_NPU=1)
    if (JAV_HTP_OUT)
        add_custom_command(TARGET javllama POST_BUILD
            COMMAND ${CMAKE_COMMAND} -E make_directory ${JAV_HTP_OUT}
            COMMAND ${CMAKE_COMMAND} -E copy_if_different ${CMAKE_BINARY_DIR}/llama.cpp/ggml/src/ggml-hexagon/libggml-htp-v73.so ${JAV_HTP_OUT}/)
    endif()
endif()
# The single-sequence batch API (llama_batch_get_one / llama_decode) is deprecated in favour of llama_batch_ext;
# it still works and is all we need for one conversation at a time. TODO: move to llama_batch_ext + llama_process.
target_compile_options(javllama PRIVATE -Wno-deprecated-declarations)
if (ANDROID)
    target_link_libraries(javllama PRIVATE log android)
elseif (JNI_FOUND)
    target_include_directories(javllama PRIVATE ${JNI_INCLUDE_DIRS})
endif()
if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(javllama PRIVATE -O3 -fvisibility=hidden)
endif()

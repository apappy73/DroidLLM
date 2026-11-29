# Builds one native runtime: the PrismML fork of llama.cpp plus the thin JNI shim that
# :engine:impl talks to (docs/05-native-build.md). The fork sources are fetched by the
# `fetchLlamaCpp` Gradle task and passed in as LLAMA_CPP_DIR.
cmake_minimum_required(VERSION 3.22)

project(droidllm_jni C CXX)

set(LLAMA_CPP_DIR "" CACHE PATH "Path to the fetched PrismML llama.cpp fork sources")

if (NOT EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR
        "llama.cpp fork sources not found at '${LLAMA_CPP_DIR}'. "
        "Run the ':engine:impl:fetchLlamaCpp' Gradle task first.")
endif()

# Build ggml's CPU backend once per ARM feature level and pick the best one the device supports
# at load time. A single baseline (armv8-a + NEON) build leaves the dot-product, fp16 and i8mm
# instructions unused, which is the dominant reason decode ran at a few tokens/s: the fork's
# NEON int8 kernels fall back to a vmull_s8 emulation of vdotq_s32 (ggml-cpu/ggml-cpu-impl.h).
# Turn off with -PDROIDLLM_ANDROID_CPU_VARIANTS=false for a single baseline build.
option(DROIDLLM_ANDROID_CPU_VARIANTS
    "Build all ggml Android CPU variants on arm64-v8a and select one at runtime" ON)

if (DROIDLLM_ANDROID_CPU_VARIANTS AND ANDROID AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(DROIDLLM_USE_CPU_VARIANTS ON)
    # Variants are separate loadable modules, which ggml only produces when backends are loaded
    # dynamically (GGML_CPU_ALL_VARIANTS requires GGML_BACKEND_DL, which requires BUILD_SHARED_LIBS).
    # GGML_NATIVE is incompatible with GGML_BACKEND_DL, so it must be off to take the variant path.
    set(GGML_NATIVE           OFF CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL       ON  CACHE BOOL "" FORCE)
    set(GGML_CPU_ALL_VARIANTS ON  CACHE BOOL "" FORCE)
    message(STATUS "droidllm: building runtime-selected ggml CPU variants for ${ANDROID_ABI}")
endif()

# The fork defaults to the values below for a standalone build; pin them explicitly so an
# add_subdirectory build cannot pick up a different default. Tools, tests, server and the
# unified binary are not shipped (docs/05-native-build.md §2).
set(BUILD_SHARED_LIBS    ON  CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP      OFF CACHE BOOL "" FORCE)
# libmtmd is the multimodal library VisionEngine drives (docs/04-engine-api.md §2). With
# LLAMA_BUILD_TOOLS off, the fork still adds tools/mtmd on its own when this is on.
set(LLAMA_BUILD_MTMD     ON  CACHE BOOL "" FORCE)

# Android has no OpenMP runtime; Vulkan is an opt-in backend added later (docs/05-native-build.md §5).
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_CUDA   OFF CACHE BOOL "" FORCE)

# The third-party kernels must be optimized even in a debug app build: AGP passes
# CMAKE_BUILD_TYPE=Debug for the debug variant, which would make decode an order of magnitude
# slower. Our own shim keeps symbols.
set(CMAKE_C_FLAGS_DEBUG   "-O3 -g" CACHE STRING "" FORCE)
set(CMAKE_CXX_FLAGS_DEBUG "-O3 -g" CACHE STRING "" FORCE)

add_subdirectory(${LLAMA_CPP_DIR} ${CMAKE_CURRENT_BINARY_DIR}/llama.cpp)

add_library(droidllm_jni SHARED
    droidllm_jni.cpp
    android_cpu_backend.cpp)

target_compile_features(droidllm_jni PRIVATE cxx_std_17)
target_compile_options(droidllm_jni PRIVATE -fvisibility=hidden -Wall -Wextra)
target_include_directories(droidllm_jni PRIVATE
    ${LLAMA_CPP_DIR}/include
    ${LLAMA_CPP_DIR}/ggml/include
    # mtmd.h / mtmd-helper.h — the multimodal API VisionEngine drives (docs/04-engine-api.md §2).
    ${LLAMA_CPP_DIR}/tools/mtmd)
target_link_libraries(droidllm_jni PRIVATE llama ggml mtmd)

# Log is the only Android library the shim needs.
find_library(log-lib log)
target_link_libraries(droidllm_jni PRIVATE ${log-lib})

if (DROIDLLM_USE_CPU_VARIANTS)
    # The variants are ggml's own targets. List their file names for the runtime loader instead of
    # hard-coding ggml's naming, so a fork bump that renames a variant cannot silently break loading.
    get_filename_component(DROIDLLM_GGML_SRC_DIR "${LLAMA_CPP_DIR}/ggml/src" ABSOLUTE)
    get_property(DROIDLLM_GGML_TARGETS DIRECTORY "${DROIDLLM_GGML_SRC_DIR}" PROPERTY BUILDSYSTEM_TARGETS)
    set(DROIDLLM_CPU_VARIANT_TARGETS "")
    foreach (target IN LISTS DROIDLLM_GGML_TARGETS)
        if (target MATCHES "^ggml-cpu-android_")
            # Skip ggml's per-variant helper targets (e.g. the "-feats" object library).
            get_target_property(target_type ${target} TYPE)
            if (target_type STREQUAL "MODULE_LIBRARY" OR target_type STREQUAL "SHARED_LIBRARY")
                list(APPEND DROIDLLM_CPU_VARIANT_TARGETS ${target})
            endif()
        endif()
    endforeach()
    if (NOT DROIDLLM_CPU_VARIANT_TARGETS)
        message(FATAL_ERROR "DROIDLLM_ANDROID_CPU_VARIANTS is on but ggml defined no Android CPU variants")
    endif()

    set(DROIDLLM_CPU_VARIANT_NAMES "")
    foreach (target IN LISTS DROIDLLM_CPU_VARIANT_TARGETS)
        list(APPEND DROIDLLM_CPU_VARIANT_NAMES "\"$<TARGET_FILE_NAME:${target}>\"")
    endforeach()
    list(JOIN DROIDLLM_CPU_VARIANT_NAMES ", " DROIDLLM_CPU_VARIANT_LIST)

    set(DROIDLLM_GENERATED_DIR "${CMAKE_CURRENT_BINARY_DIR}/droidllm_generated")
    file(MAKE_DIRECTORY "${DROIDLLM_GENERATED_DIR}")
    file(GENERATE
        OUTPUT "${DROIDLLM_GENERATED_DIR}/droidllm_cpu_variants.h"
        CONTENT "#pragma once\n#define DROIDLLM_CPU_VARIANT_LIBS ${DROIDLLM_CPU_VARIANT_LIST}\n")

    target_include_directories(droidllm_jni PRIVATE "${DROIDLLM_GENERATED_DIR}")
    target_compile_definitions(droidllm_jni PRIVATE DROIDLLM_ANDROID_CPU_VARIANTS=1)
    # The variants are opened at runtime, not linked, so make sure the build produces them.
    add_dependencies(droidllm_jni ${DROIDLLM_CPU_VARIANT_TARGETS})
endif()

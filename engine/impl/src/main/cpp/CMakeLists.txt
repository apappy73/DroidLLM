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
# The Jinja chat stack lives in the fork's `common` library; the JNI shim renders prompts through
# `common_chat_templates_apply` so the model's own template decides the prompt — including whether
# thinking is enabled (`docs/08-improvement-plan.md` §5 D2). `common` is the only extra target
# `LLAMA_BUILD_COMMON` adds here, since tools/tests/examples stay off below.
set(LLAMA_BUILD_COMMON   ON  CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP      OFF CACHE BOOL "" FORCE)
# libmtmd is the multimodal library VisionEngine drives (docs/04-engine-api.md §2). With
# LLAMA_BUILD_TOOLS off, the fork still adds tools/mtmd on its own when this is on.
set(LLAMA_BUILD_MTMD     ON  CACHE BOOL "" FORCE)

# Android has no OpenMP runtime (docs/05-native-build.md §5).
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CUDA   OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)

# The third-party kernels must be optimized even in a debug app build: AGP passes
# CMAKE_BUILD_TYPE=Debug for the debug variant, which would make decode an order of magnitude
# slower. Our own shim keeps symbols.
set(CMAKE_C_FLAGS_DEBUG   "-O3 -g" CACHE STRING "" FORCE)
set(CMAKE_CXX_FLAGS_DEBUG "-O3 -g" CACHE STRING "" FORCE)

# --- Vulkan acceleration (docs/08-improvement-plan.md §2 A3) --------------------------------------
# The Adreno GPU driven through ggml's Vulkan backend. The fork already ships the backend source; it
# is only compiled when GGML_VULKAN is on. The :engine:impl Gradle build turns it on and supplies
# DROIDLLM_VULKAN_HEADERS_DIR (see docs/05-native-build.md §5). The NDK sysroot has the C Vulkan
# headers only, so the C++ ones (vulkan/vulkan.hpp) come from Khronos Vulkan-Headers.
option(DROIDLLM_ANDROID_VULKAN "Build the ggml Vulkan backend for Adreno GPUs" OFF)
set(DROIDLLM_VULKAN_HEADERS_DIR "" CACHE PATH "Khronos Vulkan-Headers directory (holds vulkan/vulkan.hpp)")
set(DROIDLLM_VULKAN_HOST_TOOLCHAIN "" CACHE FILEPATH
    "Toolchain file used to build vulkan-shaders-gen; set it to skip MSVC auto-detection")

if (DROIDLLM_ANDROID_VULKAN)
    if (NOT EXISTS "${DROIDLLM_VULKAN_HEADERS_DIR}/vulkan/vulkan.hpp")
        message(FATAL_ERROR
            "DROIDLLM_VULKAN_HEADERS_DIR='${DROIDLLM_VULKAN_HEADERS_DIR}' has no vulkan/vulkan.hpp. "
            "Run the ':engine:impl:fetchVulkanHeaders' Gradle task first.")
    endif()

    set(GGML_VULKAN ON CACHE BOOL "" FORCE)
    # Pre-seed Vulkan_INCLUDE_DIR: find_package(Vulkan) would otherwise pick the NDK's C-only headers.
    set(Vulkan_INCLUDE_DIR "${DROIDLLM_VULKAN_HEADERS_DIR}" CACHE PATH "" FORCE)

    # glslc ships with the NDK under shader-tools and runs on the build host.
    if (CMAKE_HOST_SYSTEM_NAME STREQUAL "Windows")
        set(_droidllm_shaderc_host "windows-x86_64")
        set(_droidllm_shaderc_suffix ".exe")
    elseif (CMAKE_HOST_SYSTEM_NAME STREQUAL "Darwin")
        set(_droidllm_shaderc_host "darwin-x86_64")
        set(_droidllm_shaderc_suffix "")
    else()
        set(_droidllm_shaderc_host "linux-x86_64")
        set(_droidllm_shaderc_suffix "")
    endif()
    set(Vulkan_GLSLC_EXECUTABLE
        "${ANDROID_NDK}/shader-tools/${_droidllm_shaderc_host}/glslc${_droidllm_shaderc_suffix}"
        CACHE FILEPATH "" FORCE)
    if (NOT EXISTS "${Vulkan_GLSLC_EXECUTABLE}")
        message(FATAL_ERROR "glslc not found at '${Vulkan_GLSLC_EXECUTABLE}'")
    endif()

    # find_package(SPIRV-Headers CONFIG) wants an installed config the NDK does not ship; point it at
    # the SPIR-V headers bundled in the NDK's shaderc sources.
    set(_droidllm_spirv_include
        "${ANDROID_NDK}/sources/third_party/shaderc/third_party/spirv-tools/external/spirv-headers/include")
    if (NOT EXISTS "${_droidllm_spirv_include}/spirv/unified1/spirv.hpp")
        message(FATAL_ERROR "SPIR-V headers not found under '${_droidllm_spirv_include}'")
    endif()
    set(_droidllm_spirv_cfg "${CMAKE_CURRENT_BINARY_DIR}/droidllm_spirv_headers")
    file(MAKE_DIRECTORY "${_droidllm_spirv_cfg}")
    file(WRITE "${_droidllm_spirv_cfg}/SPIRV-HeadersConfig.cmake"
        "include_directories(\"${_droidllm_spirv_include}\")\n")
    set(SPIRV-Headers_DIR "${_droidllm_spirv_cfg}" CACHE PATH "" FORCE)

    # ggml compiles the shaders with `vulkan-shaders-gen`, a host tool it builds through
    # ExternalProject. A non-Windows host compiler is found normally; on Windows cl.exe is on PATH
    # only inside a Visual Studio developer prompt, so hand ggml a toolchain file naming cl.exe plus
    # the MSVC and Windows SDK include/lib directories (see docs/05-native-build.md §5).
    if (DROIDLLM_VULKAN_HOST_TOOLCHAIN)
        set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN "${DROIDLLM_VULKAN_HOST_TOOLCHAIN}" CACHE FILEPATH "" FORCE)
    elseif (CMAKE_CROSSCOMPILING AND CMAKE_HOST_SYSTEM_NAME STREQUAL "Windows")
        set(_droidllm_cl_candidates "")
        file(GLOB _droidllm_vs_roots
            "C:/Program Files/Microsoft Visual Studio/*/*"
            "C:/Program Files (x86)/Microsoft Visual Studio/*/*")
        foreach (_droidllm_vs_root IN LISTS _droidllm_vs_roots)
            file(GLOB _droidllm_found_cl "${_droidllm_vs_root}/VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe")
            list(APPEND _droidllm_cl_candidates ${_droidllm_found_cl})
        endforeach()
        list(SORT _droidllm_cl_candidates)
        if (NOT _droidllm_cl_candidates)
            message(FATAL_ERROR
                "No MSVC cl.exe found for the Vulkan shader generator. Build from a Visual Studio "
                "developer prompt or set -DGGML_VULKAN_SHADERS_GEN_TOOLCHAIN=<file>.")
        endif()
        list(GET _droidllm_cl_candidates -1 _droidllm_cl)
        get_filename_component(_droidllm_msvc_bin_dir  "${_droidllm_cl}" DIRECTORY)
        get_filename_component(_droidllm_msvc_host_dir "${_droidllm_msvc_bin_dir}" DIRECTORY)
        get_filename_component(_droidllm_msvc_dir      "${_droidllm_msvc_host_dir}" DIRECTORY)
        get_filename_component(_droidllm_msvc_root     "${_droidllm_msvc_dir}" DIRECTORY)

        file(GLOB _droidllm_sdk_include_dirs "C:/Program Files (x86)/Windows Kits/10/Include/10.0.*")
        list(SORT _droidllm_sdk_include_dirs)
        if (NOT _droidllm_sdk_include_dirs)
            message(FATAL_ERROR "No Windows 10 SDK found under 'C:/Program Files (x86)/Windows Kits/10/Include'")
        endif()
        list(GET _droidllm_sdk_include_dirs -1 _droidllm_sdk_include_dir)
        get_filename_component(_droidllm_sdk_version "${_droidllm_sdk_include_dir}" NAME)
        set(_droidllm_sdk_root "C:/Program Files (x86)/Windows Kits/10")

        # cl.exe expects the vcvarsall.bat environment (INCLUDE, LIB) to find the CRT headers and
        # import libraries; without it the compiler-id link step fails on LIBCMT.lib. Set the same
        # variables vcvarsall would, plus the cache entries the Ninja generator reads.
        set(_droidllm_msvc_include "${_droidllm_msvc_root}/include")
        set(_droidllm_msvc_lib     "${_droidllm_msvc_root}/lib/x64")
        set(_droidllm_sdk_lib_root "${_droidllm_sdk_root}/Lib/${_droidllm_sdk_version}")
        set(_droidllm_include_list
            "${_droidllm_msvc_include};${_droidllm_sdk_include_dir}/ucrt;${_droidllm_sdk_include_dir}/um;${_droidllm_sdk_include_dir}/shared;${_droidllm_sdk_include_dir}/winrt")
        set(_droidllm_lib_list
            "${_droidllm_msvc_lib};${_droidllm_sdk_lib_root}/ucrt/x64;${_droidllm_sdk_lib_root}/um/x64")

        set(_droidllm_host_toolchain "${CMAKE_CURRENT_BINARY_DIR}/droidllm_vulkan_host_toolchain.cmake")
        file(WRITE "${_droidllm_host_toolchain}" "\
set(CMAKE_BUILD_TYPE Release)
set(CMAKE_C_COMPILER \"${_droidllm_cl}\")
set(CMAKE_CXX_COMPILER \"${_droidllm_cl}\")
set(CMAKE_RC_COMPILER \"${_droidllm_sdk_root}/bin/${_droidllm_sdk_version}/x64/rc.exe\")
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE NEVER)
set(ENV{INCLUDE} \"${_droidllm_include_list}\")
set(ENV{LIB} \"${_droidllm_lib_list}\")
include_directories(\"${_droidllm_msvc_include}\")
include_directories(\"${_droidllm_sdk_include_dir}/ucrt\")
include_directories(\"${_droidllm_sdk_include_dir}/um\")
include_directories(\"${_droidllm_sdk_include_dir}/shared\")
include_directories(\"${_droidllm_sdk_include_dir}/winrt\")
link_directories(\"${_droidllm_msvc_lib}\")
link_directories(\"${_droidllm_sdk_lib_root}/ucrt/x64\")
link_directories(\"${_droidllm_sdk_lib_root}/um/x64\")
")
        if (CMAKE_MAKE_PROGRAM)
            file(TO_CMAKE_PATH "${CMAKE_MAKE_PROGRAM}" _droidllm_make_program)
            file(APPEND "${_droidllm_host_toolchain}"
                "set(CMAKE_MAKE_PROGRAM \"${_droidllm_make_program}\" CACHE FILEPATH \"\" FORCE)\n")
        endif()
        set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN "${_droidllm_host_toolchain}" CACHE FILEPATH "" FORCE)
        message(STATUS "droidllm: Vulkan host toolchain: ${_droidllm_host_toolchain} (cl: ${_droidllm_cl})")
    endif()

    message(STATUS "droidllm: Vulkan backend enabled (headers: ${DROIDLLM_VULKAN_HEADERS_DIR})")
endif()

add_subdirectory(${LLAMA_CPP_DIR} ${CMAKE_CURRENT_BINARY_DIR}/llama.cpp)

add_library(droidllm_jni SHARED
    droidllm_jni.cpp
    android_cpu_backend.cpp
    android_accel_backend.cpp)

target_compile_features(droidllm_jni PRIVATE cxx_std_17)
target_compile_options(droidllm_jni PRIVATE -fvisibility=hidden -Wall -Wextra)
target_include_directories(droidllm_jni PRIVATE
    ${LLAMA_CPP_DIR}/include
    ${LLAMA_CPP_DIR}/ggml/include
    # mtmd.h / mtmd-helper.h — the multimodal API VisionEngine drives (docs/04-engine-api.md §2).
    ${LLAMA_CPP_DIR}/tools/mtmd
    # chat.h — the Jinja chat-template API the shim renders prompts with (§5 D2). `llama-common`
    # also exports its own include dir, but naming it here keeps the shim readable.
    ${LLAMA_CPP_DIR}/common)
# llama-common carries the Jinja chat stack (chat.cpp / jinja/*); mtmd must not link it, but the
# shim is free to (tools/mtmd/CMakeLists.txt only forbids it on the mtmd target itself).
target_link_libraries(droidllm_jni PRIVATE llama ggml mtmd llama-common)

# Log is the only Android library the shim needs.
find_library(log-lib log)
target_link_libraries(droidllm_jni PRIVATE ${log-lib})

# The acceleration modules are opened at runtime by name (as the CPU variants are), which only works
# when ggml builds each backend as a separate module (GGML_BACKEND_DL). With a backend linked in
# statically ggml registers it itself, so the runtime loader is compiled out (docs/05-native-build.md §5).
if (DROIDLLM_ANDROID_VULKAN AND GGML_BACKEND_DL)
    target_compile_definitions(droidllm_jni PRIVATE DROIDLLM_ANDROID_ACCEL_BACKENDS=1)
endif()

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

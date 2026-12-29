# 地端翻譯引擎：llama.cpp（固定版本）＋ JNI
cmake_minimum_required(VERSION 3.22.1)
project(mihonai-llm C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)

# 每種指令集各編一份 CPU 後端，執行時挑這支手機能用的最快版本
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_SYSTEM_ARCH "ARM")
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(GGML_SYSTEM_ARCH "x86")
endif()
set(GGML_NATIVE OFF)
set(GGML_BACKEND_DL ON)
set(GGML_CPU_ALL_VARIANTS ON)
set(GGML_OPENMP OFF)
set(GGML_LLAMAFILE OFF)
set(GGML_CPU_KLEIDIAI OFF)
set(BUILD_SHARED_LIBS ON)

set(LLAMA_BUILD_COMMON OFF)
set(LLAMA_BUILD_TESTS OFF)
set(LLAMA_BUILD_TOOLS OFF)
set(LLAMA_BUILD_EXAMPLES OFF)
set(LLAMA_BUILD_SERVER OFF)
set(LLAMA_BUILD_APP OFF)
set(LLAMA_OPENSSL OFF)

# 開發時可用 -DFETCHCONTENT_SOURCE_DIR_LLAMA=<路徑> 指向本機的原始碼
include(FetchContent)
FetchContent_Declare(llama
        URL https://github.com/ggml-org/llama.cpp/archive/refs/tags/b13044.tar.gz
        URL_HASH SHA256=ad7830a2dbae208cf8e94ac783dc6b15b62206913311e7d0c9bfbc9c5db01f0c
        DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
FetchContent_MakeAvailable(llama)

add_library(mihonai-llm SHARED llm_jni.cpp)
target_compile_options(mihonai-llm PRIVATE -Wall -Wextra)
target_link_libraries(mihonai-llm PRIVATE llama ggml log)

# CPU 後端是執行時才 dlopen 的，不會自動變成相依目標，要明講才會編進 APK。
# x86_64 只有模擬器和少數平板會用到，挑三種就夠，免得 APK 平白變大。
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(_cpu_pattern "^ggml-cpu-android_[a-z0-9._]+$")
else()
    set(_cpu_pattern "^ggml-cpu-(sse42|haswell|icelake)$")
endif()
get_property(_cpu_variants DIRECTORY "${llama_SOURCE_DIR}/ggml/src" PROPERTY BUILDSYSTEM_TARGETS)
set(_cpu_names "")
foreach(_t IN LISTS _cpu_variants)
    if(_t MATCHES "${_cpu_pattern}")
        add_dependencies(mihonai-llm ${_t})
        list(APPEND _cpu_names "\"lib${_t}.so\"")
    endif()
endforeach()
list(JOIN _cpu_names "," _cpu_names)
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/generated/cpu_backends.h"
        "static const char * const kCpuBackends[] = {${_cpu_names}};\n")
target_include_directories(mihonai-llm PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/generated")

cmake_minimum_required(VERSION 3.31.6)
project(llamacpp VERSION 0.1.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---------------------------------------------------------------------------
# ABI 相关配置（ADR-003 冻结条款）
# ---------------------------------------------------------------------------
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_SYSTEM_ARCH "ARM")
    set(GGML_CPU_KLEIDIAI ON)   # KleidiAI：ARM 端关键加速
    set(GGML_OPENMP ON)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(GGML_SYSTEM_ARCH "x86")
    set(GGML_CPU_KLEIDIAI OFF)
    set(GGML_OPENMP OFF)
else()
    message(FATAL_ERROR "不支持的 ABI: ${ANDROID_ABI}（冻结面 F-05 仅允许 arm64-v8a / x86_64）")
endif()

# ---------------------------------------------------------------------------
# 引入 vendored llama.cpp
#   由 tools/bootstrap.sh 从 github.com 拉取并 pin 到 tag（禁止改 master）
# ---------------------------------------------------------------------------
set(LLAMA_DIR ${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/llama.cpp)

if(NOT EXISTS ${LLAMA_DIR}/CMakeLists.txt)
    message(FATAL_ERROR
        "未找到 vendored llama.cpp: ${LLAMA_DIR}\n"
        "请先执行: bash tools/bootstrap.sh")
endif()

add_subdirectory(${LLAMA_DIR} ${CMAKE_CURRENT_BINARY_DIR}/llama-build)

# ---------------------------------------------------------------------------
# JNI 层
# ---------------------------------------------------------------------------
add_library(naoacrtoc_llamacpp SHARED
        llamacpp_jni.cpp)

target_compile_definitions(naoacrtoc_llamacpp PRIVATE
        GGML_SYSTEM_ARCH=${GGML_SYSTEM_ARCH}
        GGML_CPU_KLEIDIAI=$<BOOL:${GGML_CPU_KLEIDIAI}>
        GGML_OPENMP=$<BOOL:${GGML_OPENMP}>)

target_include_directories(naoacrtoc_llamacpp PRIVATE
        ${LLAMA_DIR}
        ${LLAMA_DIR}/common
        ${LLAMA_DIR}/include
        ${LLAMA_DIR}/ggml/include
        ${LLAMA_DIR}/ggml/src)

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(naoacrtoc_llamacpp
        llama
        common
        ggml
        ggml-cpu
        ggml-base
        ${android-lib}
        ${log-lib})
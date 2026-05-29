# Petzval Studio Upscayl shim — Phase 11.K.B.
#
# Builds:
#   libpetzval_upscayl.so   — the shared library JNI loads in 11.K.C
#   test_upscayl            — standalone smoke test for the C++ side
#
# Statically links Tencent's ncnn (per 🦆 #16): libncnn.a + glslang/SPIRV
# satellites come from vendor/upscayl/ncnn/ which is staged by
# vendor/build-upscayl-bundle.sh (Phase 11.K.A).
#
# Build:
#   cmake -S . -B build -DCMAKE_BUILD_TYPE=Release
#   cmake --build build -j

cmake_minimum_required(VERSION 3.16)
project(petzval_upscayl CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
endif()

# --- ncnn bundle (from vendor/build-upscayl-bundle.sh) ----------------------
get_filename_component(REPO_ROOT "${CMAKE_SOURCE_DIR}/../.." ABSOLUTE)
set(NCNN_DIR "${REPO_ROOT}/vendor/upscayl/ncnn")
if(NOT EXISTS "${NCNN_DIR}/lib/libncnn.a")
    message(FATAL_ERROR
        "ncnn static library not found at ${NCNN_DIR}/lib/libncnn.a.\n"
        "Run vendor/build-upscayl-bundle.sh first to stage the artifacts.")
endif()

# ncnn's static lib has unresolved symbols against glslang + SPIRV (for
# runtime SPIR-V compilation when Vulkan is enabled). Link them in order
# the symbols resolve: ncnn first, then glslang's components.
set(NCNN_LIBS
    "${NCNN_DIR}/lib/libncnn.a"
    "${NCNN_DIR}/lib/libglslang.a"
    "${NCNN_DIR}/lib/libMachineIndependent.a"
    "${NCNN_DIR}/lib/libGenericCodeGen.a"
    "${NCNN_DIR}/lib/libOSDependent.a"
    "${NCNN_DIR}/lib/libSPIRV.a"
    "${NCNN_DIR}/lib/libglslang-default-resource-limits.a"
)

# --- System dependencies that ncnn-Vulkan pulls in --------------------------
find_package(Vulkan REQUIRED)
find_package(OpenMP REQUIRED)
find_package(Threads REQUIRED)
find_package(JNI REQUIRED)        # for petzval_upscayl_jni.cpp

# --- The shim (shared library) ----------------------------------------------
# Phase 11.K.B's pure shim + 11.K.C's JNI bridge live in the same .so.
# When the JVM does System.load() it gets both surfaces in one artifact.
add_library(petzval_upscayl SHARED
    petzval_upscayl.cpp
    petzval_upscayl_jni.cpp
)
target_include_directories(petzval_upscayl PUBLIC
    "${CMAKE_SOURCE_DIR}"            # for our own .h
    "${NCNN_DIR}/include"            # for <ncnn/...> if used
    "${NCNN_DIR}/include/ncnn"       # ncnn upstream uses bare <net.h>
)
target_include_directories(petzval_upscayl PRIVATE
    ${JNI_INCLUDE_DIRS}              # for <jni.h>
)
target_link_libraries(petzval_upscayl PRIVATE
    ${NCNN_LIBS}
    Vulkan::Vulkan
    OpenMP::OpenMP_CXX
    Threads::Threads
    ${CMAKE_DL_LIBS}
)
target_compile_options(petzval_upscayl PRIVATE -Wall -Wextra -O2)

# --- Standalone smoke test --------------------------------------------------
add_executable(test_upscayl test_upscayl.cpp)
target_link_libraries(test_upscayl PRIVATE petzval_upscayl)
target_compile_options(test_upscayl PRIVATE -Wall -Wextra -O2)

# --- Summary ----------------------------------------------------------------
message(STATUS "petzval_upscayl configured:")
message(STATUS "  ncnn dir:    ${NCNN_DIR}")
message(STATUS "  build type:  ${CMAKE_BUILD_TYPE}")

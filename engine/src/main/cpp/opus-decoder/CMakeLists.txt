cmake_minimum_required(VERSION 3.16)
project(zirmeto_opus_decoder LANGUAGES C CXX)
# Android's own Opus decoder is libopus in fixed point, and so is this one: a floating-point build gives other
# samples, which changed a word in a test transcript. The encoder keeps its floating-point build. libopus uses the
# same target names in both, so this one is configured and built as a separate project from the same source.
include(ExternalProject)
get_filename_component(SOURCE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.." ABSOLUTE)
set(FIXED_BUILD "${CMAKE_CURRENT_BINARY_DIR}/libopus")
set(FIXED_LIBRARY "${FIXED_BUILD}/libopus.a")
ExternalProject_Add(opus_fixed
  SOURCE_DIR "${OPUS_SOURCE}"
  BINARY_DIR "${FIXED_BUILD}"
  PREFIX "${CMAKE_CURRENT_BINARY_DIR}/libopus-steps"
  CMAKE_ARGS
    "-DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}"
    "-DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}"
    "-DANDROID_ABI=${ANDROID_ABI}"
    "-DANDROID_PLATFORM=${ANDROID_PLATFORM}"
    "-DCMAKE_BUILD_TYPE=Release"
    "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
    "-DCMAKE_C_FLAGS=-ffile-prefix-map=${SOURCE_ROOT}=."
    "-DBUILD_TESTING=OFF"
    "-DOPUS_BUILD_SHARED_LIBRARY=OFF"
    "-DOPUS_BUILD_TESTING=OFF"
    "-DOPUS_BUILD_PROGRAMS=OFF"
    "-DOPUS_FIXED_POINT=ON"
    # Plain C on every phone, as in the parity tests with Android's decoder.
    "-DOPUS_DISABLE_INTRINSICS=ON"
    "-DOPUS_HARDENING=ON"
  BUILD_COMMAND "${CMAKE_COMMAND}" --build "${FIXED_BUILD}" --target opus
  BUILD_BYPRODUCTS "${FIXED_LIBRARY}"
  INSTALL_COMMAND ""
  TEST_COMMAND ""
)
add_library(zirmeto_opus_decoder SHARED opus-decoder-jni.cpp)
add_dependencies(zirmeto_opus_decoder opus_fixed)
target_include_directories(zirmeto_opus_decoder PRIVATE "${OPUS_SOURCE}/include")
target_compile_features(zirmeto_opus_decoder PRIVATE cxx_std_17)
target_compile_options(zirmeto_opus_decoder PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
target_link_libraries(zirmeto_opus_decoder PRIVATE "${FIXED_LIBRARY}" m)
target_link_options(zirmeto_opus_decoder PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--no-undefined" "-Wl,--exclude-libs,ALL" "-Wl,--gc-sections")

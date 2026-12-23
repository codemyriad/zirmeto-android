cmake_minimum_required(VERSION 3.18)
project(zirmeto_galaxy LANGUAGES C CXX)

if(NOT ANDROID OR NOT ANDROID_ABI STREQUAL "arm64-v8a" OR NOT ZI_OPENCL_ENCODER)
  message(FATAL_ERROR "Use tools/galaxy/prepare-app.sh for the arm64 test library")
endif()

set(root "${CMAKE_CURRENT_SOURCE_DIR}/../..")
# Keep the random build directory and the builder's home out of __FILE__.
add_compile_options("-ffile-prefix-map=${ZI_TRANSCRIBE_SOURCE}=transcribe.cpp")
add_subdirectory("${root}/third_party/zirmeto-inference" inference)
add_library(zirmeto_opencl SHARED "${root}/engine/src/main/cpp/transcribe/transcribe-jni.cpp")
target_compile_features(zirmeto_opencl PRIVATE cxx_std_17)
target_compile_definitions(zirmeto_opencl PRIVATE ZI_GALAXY_APP)
target_link_libraries(zirmeto_opencl PRIVATE Zirmeto::Inference)
target_link_options(zirmeto_opencl PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)

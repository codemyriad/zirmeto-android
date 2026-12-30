cmake_minimum_required(VERSION 3.16)
# AGP passes Debug or RelWithDebInfo. The encoder must behave identically in every variant (a
# resumed checkpoint primes a fresh encoder and continues the same stream), so libopus and the JNI
# shim always use the Release flags.
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
project(zirmeto_audio LANGUAGES C CXX)
# Do not ship host checkout paths in native diagnostics or assertion strings.
get_filename_component(REPOSITORY_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
add_compile_options("-ffile-prefix-map=${REPOSITORY_ROOT}=.")
if(NOT OPUS_SOURCE OR NOT EXISTS "${OPUS_SOURCE}/CMakeLists.txt")
  message(FATAL_ERROR "OPUS_SOURCE does not point at the libopus source. Run scripts/setup.sh.")
endif()
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
add_subdirectory(${OPUS_SOURCE} opus)
add_library(zirmeto_opus SHARED opus-jni.cpp)
target_link_libraries(zirmeto_opus PRIVATE opus)
target_compile_features(zirmeto_opus PRIVATE cxx_std_17)
target_link_options(zirmeto_opus PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--no-undefined" "-Wl,--exclude-libs,ALL")

# The app's own recordings and mono Ogg Opus files from other writers are decoded by a fixed-point libopus in a
# library of its own.
add_subdirectory(opus-decoder)

# Read the process architecture/HWCAP without loading any model runtime. Supported on both packaged ABIs.
add_library(zirmeto_capability SHARED whistle-capability.c)
target_compile_options(zirmeto_capability PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
target_link_options(zirmeto_capability PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--no-undefined")

# Frame-by-frame Silero VAD v6.3 via the bundled libonnxruntime.so for Cohere finalization (D-1352).
add_library(zirmeto_silero_vad SHARED silero-vad-jni.c)
target_include_directories(zirmeto_silero_vad PRIVATE "${ORT_INCLUDES}")
target_compile_options(zirmeto_silero_vad PRIVATE -Wall -Wextra -Werror -fvisibility=hidden -ffp-contract=off)
target_link_libraries(zirmeto_silero_vad PRIVATE dl m)
target_link_options(zirmeto_silero_vad PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--no-undefined")

# Cohere Transcribe 2 Nano's runtime (D-1341): required on both ABIs.
add_subdirectory(transcribe)

# Batch-one text retrieval shares the ORT runtime already packaged with sherpa.
set(SPM_ENABLE_SHARED OFF CACHE BOOL "" FORCE)
set(SPM_ENABLE_TCMALLOC OFF CACHE BOOL "" FORCE)
add_subdirectory("${SENTENCEPIECE_SOURCE}" sentencepiece EXCLUDE_FROM_ALL)
target_link_libraries(sentencepiece-static INTERFACE log)
add_library(zirmeto_embeddings SHARED embedding-ort.c embedding-tokenizer.cpp)
target_include_directories(zirmeto_embeddings PRIVATE "${ORT_INCLUDES}" "${SENTENCEPIECE_SOURCE}/src")
target_link_libraries(zirmeto_embeddings PRIVATE sentencepiece-static dl)
target_compile_features(zirmeto_embeddings PRIVATE cxx_std_17)
target_link_options(zirmeto_embeddings PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--no-undefined" "-Wl,--exclude-libs,ALL")

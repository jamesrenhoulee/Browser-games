cmake_minimum_required(VERSION 3.22)
project(mandarin_native C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Static libs get linked into a shared library -> everything must be position independent.
# (CT2 unsets CMAKE_POSITION_INDEPENDENT_CODE internally, so set the flag itself.)
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -fPIC")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -fPIC")

# Sources are cloned into android-app/third_party/ by scripts/fetch-native-deps.sh (run by CI).
get_filename_component(TP "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party" ABSOLUTE)

# --- CTranslate2: CPU only, Ruy GEMM backend (ARM), static, no OpenMP ---
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_CLI OFF CACHE BOOL "" FORCE)
set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WITH_MKL OFF CACHE BOOL "" FORCE)
set(WITH_DNNL OFF CACHE BOOL "" FORCE)
set(WITH_OPENBLAS OFF CACHE BOOL "" FORCE)
set(WITH_ACCELERATE OFF CACHE BOOL "" FORCE)
set(WITH_CUDA OFF CACHE BOOL "" FORCE)
set(WITH_RUY ON CACHE BOOL "" FORCE)
set(OPENMP_RUNTIME NONE CACHE STRING "" FORCE)
add_subdirectory("${TP}/CTranslate2" ctranslate2 EXCLUDE_FROM_ALL)

# --- SentencePiece: static only ---
set(SPM_ENABLE_SHARED OFF CACHE BOOL "" FORCE)
set(SPM_ENABLE_TCMALLOC OFF CACHE BOOL "" FORCE)
set(SPM_BUILD_TEST OFF CACHE BOOL "" FORCE)
add_subdirectory("${TP}/sentencepiece" sentencepiece EXCLUDE_FROM_ALL)

# protobuf (inside sentencepiece) logs through liblog; make sure it is linked after it.
target_link_libraries(sentencepiece-static INTERFACE log)

add_library(mandarin_native SHARED translator_jni.cpp)
target_include_directories(mandarin_native PRIVATE "${TP}/sentencepiece/src")
target_link_libraries(mandarin_native PRIVATE ctranslate2 sentencepiece-static log)

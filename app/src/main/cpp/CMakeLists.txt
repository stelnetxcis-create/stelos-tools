cmake_minimum_required(VERSION 3.22)
project(ii_dictation LANGUAGES C CXX)
include(FetchContent)

# One CPU-only library. Keep the baseline ISA so older phones and emulators can load it.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
foreach(feature NATIVE OPENMP AVX AVX2 F16C FMA BMI2 SSE42)
    set(GGML_${feature} OFF CACHE BOOL "" FORCE)
endforeach()
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
add_compile_options(-O3 -ffunction-sections -fdata-sections)
# AGP configures each ABI separately. Share the verified archive across ABIs and variants.
set(archive "${CMAKE_CURRENT_SOURCE_DIR}/../../../.cxx/downloads/whisper-v1.9.6.tar.gz")
set(sha 7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445)
file(LOCK "${archive}.lock" TIMEOUT 180)
file(DOWNLOAD https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6
    "${archive}" EXPECTED_HASH SHA256=${sha} TLS_VERIFY ON TIMEOUT 150)
file(LOCK "${archive}.lock" RELEASE)
FetchContent_Declare(whisper_cpp
    URL "${archive}"
    URL_HASH SHA256=${sha}
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
    EXCLUDE_FROM_ALL)
FetchContent_MakeAvailable(whisper_cpp)

add_library(ii_dictation SHARED dictation.cpp)
target_compile_features(ii_dictation PRIVATE cxx_std_17)
target_link_libraries(ii_dictation PRIVATE whisper)
target_link_options(ii_dictation PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)

cmake_minimum_required(VERSION 3.22.1)
project(ja_acoustid LANGUAGES C CXX)

include(FetchContent)
set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(USE_INTERNAL_AVRESAMPLE OFF CACHE BOOL "" FORCE)
set(FFT_LIB kissfft CACHE STRING "" FORCE)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

FetchContent_Declare(
    chromaprint
    URL https://github.com/acoustid/chromaprint/archive/refs/tags/v1.6.2.tar.gz
    URL_HASH SHA256=d54ada62c16b2db396d3251ec54fc7a58909c163131a1cfcf7fa6407dbc14360
)
FetchContent_GetProperties(chromaprint)
if(NOT chromaprint_POPULATED)
    FetchContent_Populate(chromaprint)
endif()
set(KISSFFT_ROOT "${chromaprint_SOURCE_DIR}/src/3rdparty/kissfft")
add_subdirectory("${chromaprint_SOURCE_DIR}" "${chromaprint_BINARY_DIR}")

add_library(ja_acoustid SHARED acoustid_jni.cpp)
target_include_directories(ja_acoustid PRIVATE ${chromaprint_SOURCE_DIR}/src)
target_link_libraries(ja_acoustid PRIVATE chromaprint)

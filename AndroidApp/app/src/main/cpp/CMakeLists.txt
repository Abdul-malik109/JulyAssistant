cmake_minimum_required(VERSION 3.22.1)
project(july_tts LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Opt-in llama.cpp source tree path (passed via -DLLAMA_CPP_DIR=...).
# Kept opt-in so ubuntu-latest CI stays green without pre-cached llama.cpp.
if(NOT DEFINED LLAMA_CPP_DIR OR NOT EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(WARNING "LLAMA_CPP_DIR not set or missing; building stub libjuly_tts.so")
    add_library(july_tts SHARED july_tts_jni.cpp)
    target_compile_definitions(july_tts PRIVATE JULY_TTS_STUB=1)
else()
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
    set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
    set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    add_subdirectory("${LLAMA_CPP_DIR}" "${CMAKE_BINARY_DIR}/llama.cpp" EXCLUDE_FROM_ALL)

    add_library(july_tts SHARED july_tts_jni.cpp)
    target_include_directories(july_tts PRIVATE
        "${LLAMA_CPP_DIR}/include"
        "${LLAMA_CPP_DIR}/ggml/include"
        "${LLAMA_CPP_DIR}/tools/mtmd"
    )
    target_link_libraries(july_tts PRIVATE llama mtmd)
endif()

# Enforce 16 KB ELF page-size alignment (also default in NDK r28+).
target_link_options(july_tts PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
find_library(log-lib log)
target_link_libraries(july_tts PRIVATE ${log-lib})

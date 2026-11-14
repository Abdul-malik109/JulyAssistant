cmake_minimum_required(VERSION 3.22.1)
project(needle_jni)

add_library(needle STATIC IMPORTED)
set_target_properties(needle PROPERTIES
    IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/libneedle.a)

add_library(needle_jni SHARED native-lib.cpp)
target_include_directories(needle_jni PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(needle_jni needle log android)
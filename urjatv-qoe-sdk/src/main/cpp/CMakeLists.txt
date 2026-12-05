cmake_minimum_required(VERSION 3.22.1)
project(urjatv_jni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Reuse the exact same shared C++17 core-cpp directory used by AOSP Android.bp!
add_subdirectory(
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../core-cpp
    ${CMAKE_CURRENT_BINARY_DIR}/core-cpp-build
)

add_library(urjatv_jni SHARED
    UrjaJniBridge.cpp
)

find_library(android-lib android)
find_library(binder-ndk-lib binder_ndk)
find_library(log-lib log)

target_link_libraries(urjatv_jni PRIVATE
    urjatv_core
    ${android-lib}
    ${binder-ndk-lib}
    ${log-lib}
    dl
)

cmake_minimum_required(VERSION 3.22.1)
project(urjatv_core_cpp LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(urjatv_core STATIC
    src/LinuxKernelSampler.cpp
    src/Int8TinyMlScorer.cpp
    src/OtlpWireEncoder.cpp
)

target_include_directories(urjatv_core PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)

target_compile_options(urjatv_core PRIVATE -Wall -Wextra -O3)

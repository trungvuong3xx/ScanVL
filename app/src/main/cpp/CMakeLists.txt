cmake_minimum_required(VERSION 3.22.1)
project(scanvl_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(scanvl_native SHARED
    docaligner_engine.cpp
    image_ops.cpp
    scanvl_jni.cpp
)

target_compile_options(scanvl_native PRIVATE
    -O3
    -ffast-math
    -fno-exceptions
    -fno-rtti
    -fvisibility=hidden
    -Wall
)

# Android 15/16/17 mandatory 16 KB ELF LOAD segment alignment
target_link_options(scanvl_native PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)

target_link_libraries(scanvl_native
    ${jnigraphics-lib}
    ${log-lib}
)

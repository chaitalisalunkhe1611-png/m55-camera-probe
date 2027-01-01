cmake_minimum_required(VERSION 3.22.1)
project(m55_night_processor LANGUAGES CXX)

add_library(
    m55_night
    SHARED
    night_merger.cpp
    portrait_filter.cpp
    portrait_jni.cpp
    look_jni.cpp
    flagship_jni.cpp
)

target_compile_features(m55_night PRIVATE cxx_std_20)
target_compile_options(m55_night PRIVATE -Wall -Wextra -Werror)

# 16 KB page-size alignment for Android 15/16 compatibility
target_link_options(m55_night PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

find_library(log-lib log)
target_link_libraries(m55_night PRIVATE ${log-lib} jnigraphics)

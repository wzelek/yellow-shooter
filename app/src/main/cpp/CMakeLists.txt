cmake_minimum_required(VERSION 3.22.1)
project(vestdetect CXX)

add_library(vestdetect SHARED
        vest_detect.cpp
        jni_bridge.cpp)

target_compile_features(vestdetect PUBLIC cxx_std_17)
target_compile_options(vestdetect PRIVATE -O3 -fno-exceptions -fno-rtti -fvisibility=hidden)
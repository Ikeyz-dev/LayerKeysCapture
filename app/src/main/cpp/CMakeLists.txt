cmake_minimum_required(VERSION 3.18)
project(lkcapture)

add_library(lkcapture SHARED native-lib.cpp)

find_package(oboe REQUIRED CONFIG)
target_link_libraries(lkcapture log oboe::oboe)

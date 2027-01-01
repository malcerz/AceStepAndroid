cmake_minimum_required(VERSION 3.20)
project(acestep_android LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(ENGINE_DIR "" CACHE PATH "engines/audiogen z qvac-fabric-speech.cpp")

set(AUDIOGEN_INSTALL OFF CACHE BOOL "" FORCE)
set(AUDIOGEN_BUILD_MINIMAX OFF CACHE BOOL "" FORCE)
add_subdirectory("${ENGINE_DIR}" engine)

if (ANDROID)
    add_library(acestep_jni SHARED acestep_jni.cpp)
    target_link_libraries(acestep_jni PRIVATE audiogen-cpp log)
else()
    # Test całego potoku na komputerze (CPU), używany w GitHub Actions.
    add_executable(host_test host_test.cpp)
    target_include_directories(host_test PRIVATE "${ENGINE_DIR}/src")
    target_link_libraries(host_test PRIVATE audiogen-cpp)
endif()

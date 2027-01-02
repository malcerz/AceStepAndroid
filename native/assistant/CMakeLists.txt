# Asystent: upstream llama.cpp (native/assistant-src, patrz scripts/fetch-assistant-sources.sh)
# plus most JNI. Osobny projekt od native/CMakeLists.txt silnika ACE-Step, żeby
# istniejący build silnika się nie zmienił; buduje go scripts/build-assistant-android.sh.
cmake_minimum_required(VERSION 3.22)
project(acestep_assistant LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(ASSISTANT_SRC "${CMAKE_CURRENT_SOURCE_DIR}/../assistant-src" CACHE PATH
    "llama.cpp z scripts/fetch-assistant-sources.sh")
if (NOT EXISTS "${ASSISTANT_SRC}/include/llama.h")
    message(FATAL_ERROR "Brak ${ASSISTANT_SRC}/include/llama.h; uruchom scripts/fetch-assistant-sources.sh")
endif()

# Tylko biblioteka llama i backendy ggml (CPU + Hexagon), bez narzędzi i przykładów.
# GGML_BACKEND_DL=OFF: backendy są osobnymi bibliotekami assistant-*, ale linkowane
# przez DT_NEEDED, więc rejestr ggml jest statyczny i nic nie szuka plików backendów
# w katalogu aplikacji w czasie działania.
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_LIB_OUTPUT_PREFIX "assistant-" CACHE STRING "" FORCE)
# OFF tylko do hostowego sprawdzenia linkowania (bez Hexagon SDK); telefon wymaga ON.
option(ASSISTANT_HEXAGON "backend Hexagon (wymaga Hexagon SDK)" ON)
set(GGML_HEXAGON ${ASSISTANT_HEXAGON} CACHE BOOL "" FORCE)
set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
add_subdirectory("${ASSISTANT_SRC}" llama)

add_library(assistant_jni SHARED ../assistant_jni.cpp)
target_include_directories(assistant_jni PRIVATE ..)
target_link_libraries(assistant_jni PRIVATE llama)
if (ANDROID)
    target_link_libraries(assistant_jni PRIVATE log)
else()
    # Hostowe sprawdzenie linkowania: nagłówki JNI z JDK zamiast z NDK.
    if (NOT DEFINED ENV{JAVA_HOME})
        message(FATAL_ERROR "Build hostowy wymaga JAVA_HOME (nagłówki JNI)")
    endif()
    target_include_directories(assistant_jni PRIVATE
        "$ENV{JAVA_HOME}/include" "$ENV{JAVA_HOME}/include/linux")
endif()

install(TARGETS assistant_jni LIBRARY DESTINATION lib)

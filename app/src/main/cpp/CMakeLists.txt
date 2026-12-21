cmake_minimum_required(VERSION 3.18)
project(kadr_engine C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(SD_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/stable-diffusion.cpp")

set(SD_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_GGML_LIB OFF CACHE BOOL "" FORCE)
set(SD_WEBP OFF CACHE BOOL "" FORCE)
set(SD_WEBM OFF CACHE BOOL "" FORCE)
set(SD_OPENSSL OFF CACHE BOOL "" FORCE)
set(SD_BUILD_PCH OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

add_subdirectory("${SD_ROOT}" "${CMAKE_BINARY_DIR}/sd_build" EXCLUDE_FROM_ALL)

if(NOT ANDROID)
    # Locate JNI headers from OpenJDK
    set(JAVA_HOME_CANDIDATES
        "$ENV{JAVA_HOME}"
        "/data/data/com.termux/files/usr/lib/jvm/java-21-openjdk"
        "/data/data/com.termux/files/usr/lib/jvm/java-17-openjdk"
    )
    foreach(JH ${JAVA_HOME_CANDIDATES})
        if(EXISTS "${JH}/include/jni.h")
            set(JNI_INC "${JH}/include")
            break()
        endif()
    endforeach()
    if(NOT JNI_INC)
        message(FATAL_ERROR "jni.h not found")
    endif()
endif()

add_library(kadr_engine SHARED kadr_jni.cpp)

target_include_directories(kadr_engine PRIVATE
    "${SD_ROOT}/include"
)
if(NOT ANDROID)
    target_include_directories(kadr_engine PRIVATE
        "${JNI_INC}"
        "${JNI_INC}/linux"
    )
endif()

if(ANDROID)
    set(KADR_ZLIB z)
else()
    set(KADR_ZLIB /system/lib64/libz.so)
endif()

target_link_libraries(kadr_engine PRIVATE
    stable-diffusion
    log
    android
    m
    dl
    ${KADR_ZLIB}
)

# Ensure clean shared library without pulling Termux rpath or libs
set_target_properties(kadr_engine PROPERTIES
    SKIP_BUILD_RPATH TRUE
    BUILD_WITH_INSTALL_RPATH FALSE
    LINK_FLAGS "-Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384"
)

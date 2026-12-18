cmake_minimum_required(VERSION 3.20)
project(ca_proxy LANGUAGES CXX)

if(NOT CMAKE_SIZEOF_VOID_P EQUAL 4)
    message(FATAL_ERROR "ca_proxy must be built as 32-bit x86 (Win32) to match CA.exe.")
endif()

add_library(d3d9 SHARED
    src/dllmain.cpp
    src/config.cpp
    src/log.cpp
    src/d3d9_proxy.cpp
    src/features/integer_scale.cpp
    src/features/skip_intro.cpp
    src/features/auto_login.cpp
    d3d9.def
)

target_compile_features(d3d9 PRIVATE cxx_std_17)
target_compile_definitions(d3d9 PRIVATE WIN32_LEAN_AND_MEAN NOMINMAX)

if(MSVC)
    target_compile_options(d3d9 PRIVATE /W4 /EHsc /utf-8)
    # Link CRT statically so d3d9.dll has no external VC++ Redistributable dependency.
    set_property(TARGET d3d9 PROPERTY MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
endif()

target_link_libraries(d3d9 PRIVATE user32)

set_target_properties(d3d9 PROPERTIES
    OUTPUT_NAME "d3d9"
    PREFIX ""
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}/dist"
    RUNTIME_OUTPUT_DIRECTORY_RELEASE "${CMAKE_CURRENT_SOURCE_DIR}/dist"
    RUNTIME_OUTPUT_DIRECTORY_DEBUG "${CMAKE_CURRENT_SOURCE_DIR}/dist"
)

add_custom_command(TARGET d3d9 POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E copy_if_different
        "${CMAKE_CURRENT_SOURCE_DIR}/ca_proxy.ini"
        "${CMAKE_CURRENT_SOURCE_DIR}/dist/ca_proxy.ini"
)

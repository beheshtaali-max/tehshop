cmake_minimum_required(VERSION 3.22.1)
project(teh_openvpn3 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(OPENVPN3_ROOT "${CMAKE_CURRENT_LIST_DIR}/../external/openvpn3")

if(NOT EXISTS "${OPENVPN3_ROOT}/client/ovpncli.cpp")
    message(FATAL_ERROR "OpenVPN3 source missing")
endif()

set(CORE_DIR "${OPENVPN3_ROOT}")
set(OPENVPN_PLAT linux)

list(APPEND CMAKE_MODULE_PATH "${OPENVPN3_ROOT}/cmake")
include("${OPENVPN3_ROOT}/cmake/findcoredeps.cmake")

# Use OpenSSL targets provided by vcpkg.
function(add_ssl_library target)
    find_package(OpenSSL REQUIRED)
    target_compile_definitions(${target} PRIVATE USE_OPENSSL)
    target_link_libraries(${target} PRIVATE OpenSSL::SSL OpenSSL::Crypto)
endfunction()

add_library(openvpn3 SHARED
    "${OPENVPN3_ROOT}/client/ovpncli.cpp"
    "${CMAKE_CURRENT_LIST_DIR}/jni/openvpn3_jni.cpp"
)

target_include_directories(openvpn3 PRIVATE
    "${OPENVPN3_ROOT}"
    "${OPENVPN3_ROOT}/client"
)

target_compile_definitions(openvpn3 PRIVATE
    USE_TUN_BUILDER
    OPENVPN_PLATFORM_ANDROID
)

add_core_dependencies(openvpn3)

target_link_libraries(openvpn3 PRIVATE android log)

cmake_minimum_required(VERSION 3.22.1)
project(tailremote_linux C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(ROOT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../..")
set(MBEDTLS_SRC "${ROOT_DIR}/tailremote-android/native-deps/mbedtls-3.6.4")
set(TAILRTC_DIR "${ROOT_DIR}/tailremote-src/tailrtc")
set(ANDROID_CPP "${ROOT_DIR}/tailremote-android/app/src/main/cpp")
set(MBEDTLS_CONFIG "${ANDROID_CPP}/mbedtls_android_config.h")

set(ENABLE_TESTING OFF CACHE BOOL "" FORCE)
set(ENABLE_PROGRAMS OFF CACHE BOOL "" FORCE)
set(USE_STATIC_MBEDTLS_LIBRARY ON CACHE BOOL "" FORCE)
set(USE_SHARED_MBEDTLS_LIBRARY OFF CACHE BOOL "" FORCE)
set(MBEDTLS_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)
set(MBEDTLS_CONFIG_FILE "${MBEDTLS_CONFIG}" CACHE FILEPATH "" FORCE)

add_compile_options(-O2 -fPIC -DNDEBUG -ffunction-sections -fdata-sections)
add_compile_definitions(MBEDTLS_CONFIG_FILE="${MBEDTLS_CONFIG}")

add_subdirectory("${MBEDTLS_SRC}" "${CMAKE_CURRENT_BINARY_DIR}/mbedtls")

add_library(tailremote_linux SHARED
    "${TAILRTC_DIR}/src/slab.c"
    "${TAILRTC_DIR}/src/sdp.c"
    "${TAILRTC_DIR}/src/sdp_answer.c"
    "${TAILRTC_DIR}/src/ice_stun.c"
    "${TAILRTC_DIR}/src/dtls.c"
    "${TAILRTC_DIR}/src/srtp_wrap.c"
    "${TAILRTC_DIR}/src/rtp_rtcp.c"
    "${TAILRTC_DIR}/src/bwe.c"
    "${TAILRTC_DIR}/src/sctp.c"
    "${TAILRTC_DIR}/src/sctp_data.c"
    "${TAILRTC_DIR}/src/tailrtc.c"
    "${TAILRTC_DIR}/src/tailrtc_crypto.c"
    "${TAILRTC_DIR}/src/tailrtc_send.c"
    "${TAILRTC_DIR}/src/tailrtc_transport.c"
    "${TAILRTC_DIR}/src/tailrtc_media.c"
    "${ANDROID_CPP}/tailrtc_sdp_offer.c"
    "${ANDROID_CPP}/tailrtc_stun_gather.c"
    "${ANDROID_CPP}/tailrtc_turn.c"
    "${ANDROID_CPP}/tailrtc_rtp_depack.c"
    "${ANDROID_CPP}/tailrtc_android_client.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/tailremote_linux_bridge.c"
)

target_include_directories(tailremote_linux PUBLIC
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${TAILRTC_DIR}/include"
    "${TAILRTC_DIR}/src"
    "${MBEDTLS_SRC}/include"
    "${ANDROID_CPP}"
)

target_link_libraries(tailremote_linux PRIVATE
    mbedtls
    mbedx509
    mbedcrypto
    curl
    crypto
    z
    pthread
    m
)

target_link_options(tailremote_linux PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-s
)

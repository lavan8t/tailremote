cmake_minimum_required(VERSION 3.22.1)
project(tailrtc_android C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(MBEDTLS_SRC "${CMAKE_CURRENT_SOURCE_DIR}/../../../../native-deps/mbedtls-3.6.4")
set(TAILRTC_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tailremote-src/tailrtc")
set(MBEDTLS_CONFIG "${CMAKE_CURRENT_SOURCE_DIR}/mbedtls_android_config.h")

# Minimal static Mbed TLS 3.6.4
set(ENABLE_TESTING OFF CACHE BOOL "" FORCE)
set(ENABLE_PROGRAMS OFF CACHE BOOL "" FORCE)
set(USE_STATIC_MBEDTLS_LIBRARY ON CACHE BOOL "" FORCE)
set(USE_SHARED_MBEDTLS_LIBRARY OFF CACHE BOOL "" FORCE)
set(MBEDTLS_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)
set(MBEDTLS_CONFIG_FILE "${MBEDTLS_CONFIG}" CACHE FILEPATH "" FORCE)

# Size-optimized flags matching TailRemote's native build philosophy
add_compile_options(
    -Oz
    -ffunction-sections
    -fdata-sections
    -fvisibility=hidden
    -fno-unwind-tables
    -fno-asynchronous-unwind-tables
    -fomit-frame-pointer
    -fno-ident
    -fmerge-all-constants
    -DNDEBUG
)

add_subdirectory("${MBEDTLS_SRC}" "${CMAKE_CURRENT_BINARY_DIR}/mbedtls")

set(TAILRTC_SOURCES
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
    "${CMAKE_CURRENT_SOURCE_DIR}/tailrtc_sdp_offer.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/tailrtc_stun_gather.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/tailrtc_turn.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/tailrtc_rtp_depack.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/tailrtc_android_client.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/tailrtc_jni.c"
)

add_library(tailrtc_android SHARED ${TAILRTC_SOURCES})

# Hot per-packet RTP/SRTP/depack/IO loops: optimize for speed (-O2) while cold TLS/SDP stays -Oz.
set_source_files_properties(
    "${TAILRTC_DIR}/src/srtp_wrap.c"
    "${TAILRTC_DIR}/src/rtp_rtcp.c"
    "${TAILRTC_DIR}/src/bwe.c"
    "${TAILRTC_DIR}/src/tailrtc_send.c"
    "${TAILRTC_DIR}/src/tailrtc_transport.c"
    "${TAILRTC_DIR}/src/tailrtc_media.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/tailrtc_rtp_depack.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/tailrtc_android_client.c"
    PROPERTIES COMPILE_OPTIONS "-O2"
)

target_include_directories(tailrtc_android PRIVATE
    "${TAILRTC_DIR}/include"
    "${TAILRTC_DIR}/src"
    "${MBEDTLS_SRC}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

target_link_libraries(tailrtc_android PRIVATE
    mbedtls
    mbedx509
    mbedcrypto
    m
    log
)

target_link_options(tailrtc_android PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,max-page-size=16384
)

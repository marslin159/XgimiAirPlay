cmake_minimum_required(VERSION 3.22.1)
project(xgimi_airplay C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 14)

set(THIRD_PARTY_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party")
set(UXPLAY_DIR "${THIRD_PARTY_DIR}/UxPlay")
set(LIBPLIST_DIR "${THIRD_PARTY_DIR}/libplist")
set(OPENSSL_ABI_DIR "${THIRD_PARTY_DIR}/openssl-android/${ANDROID_ABI}")

if(NOT EXISTS "${UXPLAY_DIR}/lib/raop.c")
    message(FATAL_ERROR
        "UxPlay native sources not found at ${UXPLAY_DIR}.\n"
        "Run './scripts/setup_native_deps.sh' first.")
endif()

if(NOT EXISTS "${OPENSSL_ABI_DIR}/lib/libcrypto.a")
    message(FATAL_ERROR
        "Prebuilt OpenSSL for ${ANDROID_ABI} not found at ${OPENSSL_ABI_DIR}.\n"
        "Run './scripts/setup_native_deps.sh' first.")
endif()

# ---- 1. libplist (Apple binary/XML plist parser, C sources only) ----
set(LIBPLIST_SOURCES
    "${LIBPLIST_DIR}/src/base64.c"
    "${LIBPLIST_DIR}/src/bplist.c"
    "${LIBPLIST_DIR}/src/bytearray.c"
    "${LIBPLIST_DIR}/src/common.c"
    "${LIBPLIST_DIR}/src/hashtable.c"
    "${LIBPLIST_DIR}/src/jplist.c"
    "${LIBPLIST_DIR}/src/jsmn.c"
    "${LIBPLIST_DIR}/src/oplist.c"
    "${LIBPLIST_DIR}/src/out-default.c"
    "${LIBPLIST_DIR}/src/out-limd.c"
    "${LIBPLIST_DIR}/src/out-plutil.c"
    "${LIBPLIST_DIR}/src/plist.c"
    "${LIBPLIST_DIR}/src/ptrarray.c"
    "${LIBPLIST_DIR}/src/time64.c"
    "${LIBPLIST_DIR}/src/xplist.c"
    "${LIBPLIST_DIR}/libcnary/node.c"
    "${LIBPLIST_DIR}/libcnary/node_list.c"
)

add_library(plist_static STATIC ${LIBPLIST_SOURCES})
target_include_directories(plist_static PUBLIC
    "${LIBPLIST_DIR}/include"
    "${LIBPLIST_DIR}/src"
    "${LIBPLIST_DIR}/libcnary/include"
)
target_compile_definitions(plist_static PRIVATE
    PACKAGE_VERSION="2.4.0"
    HAVE_STRNDUP=1
    HAVE_ENDIAN_H=1
)
target_compile_options(plist_static PRIVATE -O3 -w)

# ---- 2. OpenSSL (imported static libraries built for ANDROID_ABI) ----
add_library(openssl_crypto STATIC IMPORTED)
set_target_properties(openssl_crypto PROPERTIES
    IMPORTED_LOCATION "${OPENSSL_ABI_DIR}/lib/libcrypto.a"
    INTERFACE_INCLUDE_DIRECTORIES "${OPENSSL_ABI_DIR}/include"
)

add_library(openssl_ssl STATIC IMPORTED)
set_target_properties(openssl_ssl PROPERTIES
    IMPORTED_LOCATION "${OPENSSL_ABI_DIR}/lib/libssl.a"
    INTERFACE_INCLUDE_DIRECTORIES "${OPENSSL_ABI_DIR}/include"
)

# ---- 3. UxPlay AirPlay/RAOP/FairPlay protocol library ----
file(GLOB UXPLAY_CORE_SOURCES "${UXPLAY_DIR}/lib/*.c")
file(GLOB UXPLAY_PLAYFAIR_SOURCES "${UXPLAY_DIR}/lib/playfair/*.c")
file(GLOB UXPLAY_FAIRPLAY_V2_SOURCES "${UXPLAY_DIR}/lib/fairplay_v2/*.c")
file(GLOB UXPLAY_LLHTTP_SOURCES "${UXPLAY_DIR}/lib/llhttp/*.c")

add_library(xgimi_airplay SHARED
    ${UXPLAY_CORE_SOURCES}
    ${UXPLAY_PLAYFAIR_SOURCES}
    ${UXPLAY_FAIRPLAY_V2_SOURCES}
    ${UXPLAY_LLHTTP_SOURCES}
    "${CMAKE_CURRENT_SOURCE_DIR}/android_dnssd_shim.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/airplay_jni.c"
)

target_include_directories(xgimi_airplay PRIVATE
    "${UXPLAY_DIR}/lib"
    "${UXPLAY_DIR}/lib/playfair"
    "${UXPLAY_DIR}/lib/fairplay_v2"
    "${UXPLAY_DIR}/lib/llhttp"
    "${LIBPLIST_DIR}/include"
    "${OPENSSL_ABI_DIR}/include"
)

target_compile_definitions(xgimi_airplay PRIVATE
    ANDROID_UXPLAY=1
    _GNU_SOURCE=1
    STANDALONE=1
    TARGET_POSIX=1
    _LINUX=1
    NOHOLD=1
    PLIST_210=1
    PLIST_230=1
    OPENSSL_API_COMPAT=0x10101000L
)

target_compile_options(xgimi_airplay PRIVATE
    -O3
    -fPIC
    -Wno-unused-parameter
    -Wno-sign-compare
    -Wno-pointer-sign
    -Wno-deprecated-declarations
)

find_library(LOG_LIB log)

target_link_options(xgimi_airplay PRIVATE
    -Wl,-Bsymbolic
    -Wl,--exclude-libs,ALL
)

target_link_libraries(xgimi_airplay
    plist_static
    openssl_ssl
    openssl_crypto
    ${LOG_LIB}
    m
)

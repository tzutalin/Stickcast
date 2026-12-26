cmake_minimum_required(VERSION 3.22.1)
project(airplay C)

# UxPlay protocol core (vendored by scripts/fetch_uxplay.sh) built for Android.
set(UXPLAY_LIB ${CMAKE_CURRENT_SOURCE_DIR}/uxplay/lib)
set(DEPS ${CMAKE_CURRENT_SOURCE_DIR}/third_party/${ANDROID_ABI})

# Prebuilt static deps from scripts/build_deps.sh.
foreach(dep IN ITEMS crypto plist)
  if(dep STREQUAL "crypto")
    set(dep_file ${DEPS}/lib/libcrypto.a)
  else()
    set(dep_file ${DEPS}/lib/libplist-2.0.a)
  endif()
  if(NOT EXISTS ${dep_file})
    message(FATAL_ERROR "Missing ${dep_file}; run scripts/build_deps.sh first")
  endif()
  add_library(dep_${dep} STATIC IMPORTED)
  set_target_properties(dep_${dep} PROPERTIES
    IMPORTED_LOCATION ${dep_file}
    INTERFACE_INCLUDE_DIRECTORIES ${DEPS}/include)
endforeach()

# Flags shared by all UxPlay targets (mirrors upstream lib/CMakeLists.txt, Linux branch).
set(UXPLAY_DEFS
  STANDALONE __STDC_CONSTANT_MACROS __STDC_LIMIT_MACROS TARGET_POSIX _LINUX PIC
  _REENTRANT _LARGEFILE64_SOURCE _FILE_OFFSET_BITS=64
  NOHOLD PLIST_210 PLIST_230 OPENSSL_API_COMPAT=0x10101000L)
# Hardening: the vendored parser is network-exposed and release builds define NDEBUG (its assert()s vanish).
set(HARDENING_OPTS -fstack-protector-strong -D_FORTIFY_SOURCE=2)
set(UXPLAY_OPTS -O2 -fPIC -Wall ${HARDENING_OPTS})

function(uxplay_static name)
  add_library(${name} STATIC ${ARGN})
  target_compile_definitions(${name} PRIVATE ${UXPLAY_DEFS})
  target_compile_options(${name} PRIVATE ${UXPLAY_OPTS})
endfunction()

file(GLOB LLHTTP_SRC ${UXPLAY_LIB}/llhttp/*.c)
file(GLOB PLAYFAIR_SRC ${UXPLAY_LIB}/playfair/*.c)
file(GLOB FAIRPLAY_V2_SRC ${UXPLAY_LIB}/fairplay_v2/*.c)
file(GLOB MDNSD_SRC ${UXPLAY_LIB}/mdnsd/*.c)
file(GLOB AIRPLAY_SRC ${UXPLAY_LIB}/*.c)

uxplay_static(llhttp ${LLHTTP_SRC})
target_include_directories(llhttp PUBLIC ${UXPLAY_LIB}/llhttp)

uxplay_static(playfair ${PLAYFAIR_SRC})
target_include_directories(playfair PUBLIC ${UXPLAY_LIB}/playfair)

uxplay_static(fairplay_v2 ${FAIRPLAY_V2_SRC})
target_include_directories(fairplay_v2 PUBLIC ${UXPLAY_LIB}/fairplay_v2)
target_link_libraries(fairplay_v2 PUBLIC dep_crypto)

# Internal mDNS responder backend (upstream USE_MDNS path; no EXTERNAL_DNS_SD).
uxplay_static(mdnsd ${MDNSD_SRC})
target_include_directories(mdnsd PUBLIC ${UXPLAY_LIB}/mdnsd)
target_link_libraries(mdnsd PUBLIC dep_plist)

uxplay_static(uxairplay ${AIRPLAY_SRC})
set_target_properties(uxairplay PROPERTIES OUTPUT_NAME airplay_core)
target_include_directories(uxairplay PUBLIC ${UXPLAY_LIB})
target_link_libraries(uxairplay PUBLIC playfair fairplay_v2 mdnsd llhttp dep_plist dep_crypto)

# JNI shared library: libairplay.so. The bridge is built with hidden visibility and
# the version script exports only JNI_OnLoad and Java_*; everything else (UxPlay,
# OpenSSL, libplist) stays local so --gc-sections can drop what the bridge doesn't reach.
add_library(airplay SHARED bridge/airplay_jni.c)
target_compile_definitions(airplay PRIVATE ${UXPLAY_DEFS})
target_compile_options(airplay PRIVATE -O2 -fPIC -Wall -Wextra -fvisibility=hidden ${HARDENING_OPTS})
target_link_libraries(airplay PRIVATE uxairplay log)
target_link_options(airplay PRIVATE
  -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/bridge/exports.map
  -Wl,--gc-sections)
set_target_properties(airplay PROPERTIES
  LINK_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/bridge/exports.map)

# libopus and its JNI layer. With the NDK this is the app's library; without it (gradlew :link:opusHost) the same sources for
# the JVM of this Mac, for tests, and with -DSIMBRIDGE_FUZZ=ON the fuzzer.
cmake_minimum_required(VERSION 3.22)
project(simbridge_opus C)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_EXTENSIONS ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)

file(STRINGS ${CMAKE_CURRENT_SOURCE_DIR}/FILES opus_files)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/FILES)
list(FILTER opus_files INCLUDE REGEX "\\.c$")
list(TRANSFORM opus_files PREPEND ${CMAKE_CURRENT_SOURCE_DIR}/opus/)
add_library(sb_opus STATIC ${opus_files} sb_opus.c)
set_target_properties(sb_opus PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_compile_definitions(sb_opus PRIVATE HAVE_CONFIG_H)
# The same in debug builds: unoptimized C would cost battery for nothing.
target_compile_options(sb_opus PRIVATE -O2 -fstack-protector-strong -ffunction-sections -fdata-sections)
target_include_directories(sb_opus PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} PRIVATE
    opus/include opus/celt opus/silk opus/silk/fixed opus/src)
set_source_files_properties(sb_opus.c PROPERTIES COMPILE_OPTIONS "-Wall;-Wextra;-Werror")

if(SIMBRIDGE_FUZZ)
    set(sanitize -fsanitize=address,undefined -fno-sanitize-recover=all -g)
    target_compile_options(sb_opus PRIVATE ${sanitize})
    add_executable(sb_opus_fuzz ${CMAKE_CURRENT_SOURCE_DIR}/../../test/cpp/sb_opus_fuzz.c)
    target_compile_options(sb_opus_fuzz PRIVATE ${sanitize} -Wall -Wextra)
    target_link_options(sb_opus_fuzz PRIVATE ${sanitize})
    target_link_libraries(sb_opus_fuzz PRIVATE sb_opus m)
    return()
endif()

add_library(simbridge_opus SHARED sb_opus_jni.c)
target_compile_options(simbridge_opus PRIVATE -O2 -Wall -Wextra -Werror)
target_link_libraries(simbridge_opus PRIVATE sb_opus m)
if(ANDROID)
    target_link_options(simbridge_opus PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
else()
    target_include_directories(simbridge_opus PRIVATE "$ENV{JAVA_HOME}/include" "$ENV{JAVA_HOME}/include/darwin" "$ENV{JAVA_HOME}/include/linux")
endif()

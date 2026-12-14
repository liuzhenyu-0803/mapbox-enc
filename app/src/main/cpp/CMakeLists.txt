# 构建供 Mapbox OpenGL ES 回调加载的 Android JNI 海图层。
cmake_minimum_required(VERSION 3.22)
project(mapbox_enc LANGUAGES C CXX)

if(NOT ANDROID)
    message(FATAL_ERROR "请通过 Android NDK 构建 enc_android")
endif()
if(NOT IS_DIRECTORY "${ENC_SDK_ROOT}/sdk")
    message(FATAL_ERROR "请将 ENC_SDK_ROOT 指向现有 enc SDK 仓库")
endif()
if(NOT IS_DIRECTORY "${GDAL_DIR}")
    message(FATAL_ERROR "请将 GDAL_DIR 指向 Android arm64 GDAL 的 CMake 配置目录")
endif()

# 静态 GDAL 的 CMake 导出还需要同一前缀中的 GEOS、PROJ 和 PNG。
get_filename_component(enc_dependency_prefix "${GDAL_DIR}/../../.." ABSOLUTE)
list(PREPEND CMAKE_PREFIX_PATH "${enc_dependency_prefix}")
list(PREPEND CMAKE_FIND_ROOT_PATH "${enc_dependency_prefix}")
find_package(GDAL 3.10 CONFIG REQUIRED)
set(ENC_BUILD_PC OFF CACHE BOOL "不构建 Qt 宿主" FORCE)
add_subdirectory("${ENC_SDK_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/enc-sdk")

add_library(enc_android SHARED native_enc.cpp enc_surface.cpp android_glyphs.cpp)
target_include_directories(enc_android PRIVATE "${ENC_SDK_ROOT}/sdk/gl")
target_compile_features(enc_android PRIVATE cxx_std_17)
set_target_properties(enc_android PROPERTIES
    CXX_EXTENSIONS OFF
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
)
target_compile_options(enc_android PRIVATE -Wall -Wextra)
# NDK r27 用显式链接选项保证 JNI 共享库的 ELF 段兼容 16 KB 页。
target_link_options(enc_android PRIVATE "LINKER:-z,max-page-size=16384" "LINKER:--exclude-libs,ALL")
target_link_libraries(enc_android PRIVATE enc_gl GDAL::GDAL EGL GLESv3 jnigraphics dl log)

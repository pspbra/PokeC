cmake_minimum_required(VERSION 3.22.1)
project(pokec_core LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)

# OpenCV Android SDK：仓库内只保留 arm64-v8a 的头文件与静态库。
# 目录结构：Android/third_party/opencv/sdk/native/{jni,staticlibs,3rdparty}
set(POKEC_OPENCV_JNI "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/opencv/sdk/native/jni")
if(NOT EXISTS "${POKEC_OPENCV_JNI}/OpenCVConfig.cmake")
    message(FATAL_ERROR "OpenCV Android SDK 不存在：${POKEC_OPENCV_JNI}（见 README「OpenCV SDK」）")
endif()

# OpenCV 的 imported target 只声明了 Release 配置；AGP 的 Debug / RelWithDebInfo
# 构建需要映射到 Release，否则会报找不到 IMPORTED_LOCATION。
set(CMAKE_MAP_IMPORTED_CONFIG_DEBUG Release)
set(CMAKE_MAP_IMPORTED_CONFIG_RELWITHDEBINFO Release)
set(CMAKE_MAP_IMPORTED_CONFIG_MINSIZEREL Release)

set(OpenCV_CONFIG_SUBDIR "/abi-arm64-v8a")
set(OpenCV_DIR "${POKEC_OPENCV_JNI}")
find_package(OpenCV REQUIRED COMPONENTS core imgproc imgcodecs photo)

add_library(pokec_core SHARED
    jni_bridge.cpp
    vision/sprite_db.cpp
    vision/vision_engine.cpp
)

target_include_directories(pokec_core PRIVATE
    ${CMAKE_CURRENT_LIST_DIR}
    ${OpenCV_INCLUDE_DIRS}
)

target_compile_options(pokec_core PRIVATE
    -O2
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
)

target_link_options(pokec_core PRIVATE
    -Wl,--gc-sections
    # Android 15+ 的 16 KB page size 兼容
    -Wl,-z,max-page-size=16384
)

find_library(LOG_LIBRARY log)
target_link_libraries(pokec_core PRIVATE
    ${OpenCV_LIBS}
    ${LOG_LIBRARY}
    android
)

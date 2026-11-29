# OpenCV 4.12.0 Android SDK（arm64-v8a 子集）

本目录只保留 `LICENSE`；SDK 本体不入库，按下述结构手动放置后即可构建 `libpokec_core.so`：

```text
sdk/native/jni/include/                 OpenCV C++ 头文件
sdk/native/jni/OpenCVConfig.cmake       CMake 入口
sdk/native/jni/abi-arm64-v8a/           arm64-v8a 的 CMake 配置
sdk/native/staticlibs/arm64-v8a/        OpenCV 静态库
sdk/native/3rdparty/libs/arm64-v8a/     图像编解码等第三方静态库
sdk/native/libs/arm64-v8a/              libopencv_java4.so（仅为满足 CMake 校验，未链接/未打包）
```

- 来源：<https://github.com/opencv/opencv/releases/tag/4.12.0>
  文件 `opencv-4.12.0-android-sdk.zip`
- 许可证：Apache License 2.0，见 `LICENSE`
- 只支持 `arm64-v8a`；不包含 Java bindings，也不提供模拟器/x86 库。
- 由 `app/src/main/cpp/CMakeLists.txt` 通过 `find_package(OpenCV)` 引用。

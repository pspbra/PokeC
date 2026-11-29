#pragma once

// ============================================================================
// 图片读写（Android / UTF-8 路径）
//
// 桌面版为了兼容 Windows 中文路径用了 QFile + imdecode；Android 的应用私有
// 目录与精灵 ID 均为 ASCII/UTF-8，OpenCV 的 imread/imwrite 在 Linux 上直接
// 使用 UTF-8 路径，因此这里保持同名接口、内部直接调用 OpenCV。
// ============================================================================

#include "qt_compat.h"

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>

inline cv::Mat imreadUnicode(const QString& path, int flags = cv::IMREAD_COLOR)
{
    return cv::imread(path.toStdString(), flags);
}

inline bool imwriteUnicode(const QString& path, const cv::Mat& image)
{
    if (image.empty())
        return false;
    return cv::imwrite(path.toStdString(), image);
}

#pragma once

#include "qt_compat.h"

#include <vector>

#include <opencv2/core.hpp>

// ============================================================================
// 宝可梦模板图库：加载 Champions_Sprite/<索引ID>/Champions_<ID>[_s]_Sprite.png
//
// 每个模板：
//   - folderId  索引 ID（如 "0003M"），与 data.json 的 pokemon 键对应；
//   - shiny     是否为异色版（文件名带 _s）；
//   - bgr       按 alpha 紧凑裁剪后的原分辨率 BGR 图；
//   - half / quarter  1/2、1/4 分辨率版本，用于级联匹配（粗筛 → 精匹配）；
//   - mask / halfMask / quarterMask  内容掩码（alpha>16 的像素），用于掩码模板
//     匹配——只对精灵内容像素做相关，背景不参与（暗色精灵在暗背景下分数更高）。
//   - q090/q080 + 对应掩码  L1 粗筛的多尺度档位（quarter 再缩 0.90×/0.80×）：
//     渲染尺度偏离 1.0× 的精灵在固定 1.0× quarter 匹配下分数崩溃、排出
//     top-12（0861 案：1.0× 仅 24% 全库第 123 名，L2 全分辨率多尺度却 79%），
//     档位与 matchMultiScale 的粗扫序列 1.0/0.9/0.81 对齐，预存避免逐帧缩放。
//
// 启动时后台加载一次；识别仅在 Trigger 出现时进行，日常轮询不触碰模板。
// ============================================================================
struct SpriteTpl
{
    QString folderId;
    bool shiny = false;
    cv::Mat bgr;         // 紧凑裁剪原图
    cv::Mat half;        // 1/2 分辨率
    cv::Mat quarter;     // 1/4 分辨率
    cv::Mat mask;        // 内容掩码（CV_8U，与原图同尺寸）
    cv::Mat halfMask;    // 1/2 分辨率掩码
    cv::Mat quarterMask; // 1/4 分辨率掩码
    cv::Mat q090;        // quarter 再缩 0.90×（L1 多尺度档）
    cv::Mat qMask090;
    cv::Mat q080;        // quarter 再缩 0.80×（L1 多尺度档）
    cv::Mat qMask080;
    cv::Mat q088;        // quarter 再缩 0.88×（2688 卡片槽 L1 备用档）
    cv::Mat qMask088;
    cv::Mat qCard;       // quarter 再缩 0.94×（2688 卡片槽 L1 主档）
    cv::Mat qMaskCard;
    cv::Mat full090;     // L2 fixed 0.90x template
    cv::Mat fullMask090;
    cv::Mat full081;     // L2 fixed 0.81x template
    cv::Mat fullMask081;
    cv::Mat myL2076;
    cv::Mat myMask076;
    cv::Mat myL2084;
    cv::Mat myMask084;
    cv::Mat myL2092;
    cv::Mat myMask092;
    cv::Mat myL1;        // 我方 L1 固定 0.42x 模板，避免识别时重复缩放
    cv::Mat myL1Mask;    // 我方 L1 固定 0.42x 掩码
    cv::Mat myL1Gray;    // 我方 L1 灰度模板，用于快速粗匹配
};

// Android 端按需裁剪模板内存：
//   includeShiny   = false → 不加载异色版（模板数约减半）
//   prepareMySide  = true  → 生成我方槽位专用矩阵（面板支持切换队伍）
//
// 注意：prepareMySide=false 时必须调用 recognize(..., enemyOnly=true)；
// 否则我方管线会读取空的 myL1/myL2* 模板。当前 Android 使用
// includeShiny=true + prepareMySide=true（我方队伍可能是异色）。
struct SpriteLoadOptions
{
    bool includeShiny = true;
    bool prepareMySide = true;
};

class SpriteDb
{
public:
    // 加载 Champions_Sprite 下所有模板。返回 false 时 err 给出原因。
    bool load(const QString& spriteRoot, QString* err = nullptr,
              const QSet<QString>& excludedFolderIds = {},
              const SpriteLoadOptions& options = {});

    const std::vector<SpriteTpl>& templates() const { return templates_; }
    int count() const { return static_cast<int>(templates_.size()); }
    bool loaded() const { return loaded_; }

private:
    std::vector<SpriteTpl> templates_;
    bool loaded_ = false;
};

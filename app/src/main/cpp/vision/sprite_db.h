#pragma once

#include "qt_compat.h"

#include <vector>

#include <opencv2/core.hpp>

// ============================================================================
// 宝可梦模板图库：加载 Champions_Sprite/<索引ID>/Champions_<ID>[_s]_Sprite.png
//
// 每个模板：
//   - folderId  索引 ID（如 "0003M"），与 data.json 的 pokemon 键对应；
//   - imagePath 原始 PNG 路径，供 L2 精匹配按需解码原分辨率 BGR 图与掩码；
//   - shiny     是否为异色版（文件名带 _s）；
//   - quarter / quarterMask  1/4 分辨率图与内容掩码（alpha>16 的像素），用于 L1 粗筛；
//   - q090/q080 + 对应掩码  L1 粗筛的多尺度档位（quarter 再缩 0.90×/0.80×）：
//     渲染尺度偏离 1.0× 的精灵在固定 1.0× quarter 匹配下分数崩溃、排出
//     top-12（0861 案：1.0× 仅 24% 全库第 123 名，L2 全分辨率多尺度却 79%），
//     档位与 matchMultiScale 的粗扫序列 1.0/0.9/0.81 对齐，预存避免逐帧缩放。
//   - qCard/q088 + 对应掩码  2688×1216 卡片槽 L1 粗筛档；
//   - myL1 / myL1Mask / myL1Gray  我方 L1 固定 0.42× 模板，避免识别时重复缩放。
//
// 为控制安卓端常驻内存，SpriteDb 仅常驻 L1 小矩阵；L2 精匹配按需解码原图，用完即释放。
// 启动时后台加载一次；识别仅在 Trigger 出现时进行，日常轮询不触碰模板。
// ============================================================================
struct SpriteTpl
{
    QString folderId;
    QString imagePath;
    bool shiny = false;
    cv::Mat quarter;     // 1/4 分辨率
    cv::Mat quarterMask; // 1/4 分辨率掩码
    cv::Mat q090;        // quarter 再缩 0.90×（L1 多尺度档）
    cv::Mat qMask090;
    cv::Mat q080;        // quarter 再缩 0.80×（L1 多尺度档）
    cv::Mat qMask080;
    cv::Mat q088;        // quarter 再缩 0.88×（2688 卡片槽 L1 备用档）
    cv::Mat qMask088;
    cv::Mat qCard;       // quarter 再缩 0.94×（2688 卡片槽 L1 主档）
    cv::Mat qMaskCard;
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
    // 按需解码单张精灵图的紧凑裁剪 BGR 原图与 alpha 内容掩码（供 L2 精匹配使用）
    static bool loadFullSprite(const QString& path, cv::Mat& outBgr, cv::Mat& outMask);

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

#include "vision/vision_engine.h"

#include "vision/image_io.h"

#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp> // cv::inpaint：我方槽位白线修复

#include <algorithm>
#include <array>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <deque>
#include <functional>
#include <map>
#include <mutex>
#include <set>
#include <thread>
#include <vector>

namespace {

// 归一化矩形 → 像素矩形（可外扩 margin 比例）
cv::Rect normRect(double x0, double y0, double x1, double y1, const cv::Size& frame, double margin = 0.0)
{
    double w = (x1 - x0) * frame.width;
    double h = (y1 - y0) * frame.height;
    int mx = static_cast<int>(std::round(w * margin));
    int my = static_cast<int>(std::round(h * margin));
    int left = std::clamp(static_cast<int>(std::round(x0 * frame.width)) - mx, 0, frame.width - 1);
    int top = std::clamp(static_cast<int>(std::round(y0 * frame.height)) - my, 0, frame.height - 1);
    int right = std::clamp(static_cast<int>(std::round(x1 * frame.width)) + mx, left + 1, frame.width);
    int bottom = std::clamp(static_cast<int>(std::round(y1 * frame.height)) + my, top + 1, frame.height);
    return cv::Rect(left, top, right - left, bottom - top);
}

// 多尺度模板匹配（CCOEFF_NORMED），返回最佳分数。
// 先按几何步进粗扫，再对分数最高的两个尺度做 ±8% 邻域细化，
// 避免尺度网格与真实渲染尺寸错位导致分数下降。
// mask 非空时用掩码匹配（只对精灵内容像素做相关，背景不参与——
// 暗色精灵在暗背景下的分数会显著提升）。
// maxScaleCap 限制模板的最大放大倍数（默认 1.0 = 不放大；Trigger 用它把搜索
// 限制在期望渲染尺度附近，见 triggerScaleWindow）。
double matchMultiScale(const cv::Mat& image, const cv::Mat& tpl, double minScale, double step,
                       const cv::Mat& mask = {}, double maxScaleCap = 1.0)
{
    const bool masked = !mask.empty();
    auto scoreAt = [&](double s) -> double {
        int tw = std::max(8, static_cast<int>(std::lround(tpl.cols * s)));
        int th = std::max(8, static_cast<int>(std::lround(tpl.rows * s)));
        if (tw > image.cols || th > image.rows)
            return -1.0;
        cv::Mat scaled;
        cv::resize(tpl, scaled, {tw, th}, 0, 0, cv::INTER_AREA);
        cv::Mat result;
        if (masked) {
            cv::Mat scaledMask;
            cv::resize(mask, scaledMask, {tw, th}, 0, 0, cv::INTER_NEAREST);
            cv::matchTemplate(image, scaled, result, cv::TM_CCOEFF_NORMED, scaledMask);
        }
        else {
            cv::matchTemplate(image, scaled, result, cv::TM_CCOEFF_NORMED);
        }
        double maxV;
        cv::minMaxLoc(result, nullptr, &maxV);
        return maxV;
    };

    const double maxScale = std::min({1.0, maxScaleCap,
                                      static_cast<double>(image.cols) / tpl.cols,
                                      static_cast<double>(image.rows) / tpl.rows});
    if (maxScale < minScale)
        return -1.0;

    // 粗扫
    std::vector<std::pair<double, double>> coarse; // (score, scale)
    for (double s = maxScale; s >= minScale - 1e-6; s *= step) {
        double v = scoreAt(s);
        if (v >= 0.0)
            coarse.emplace_back(v, s);
    }
    if (coarse.empty())
        return -1.0;
    std::sort(coarse.begin(), coarse.end(), [](const auto& a, const auto& b) { return a.first > b.first; });

    // 细化：仅对最佳尺度在 ±8% 内以 0.02 步进搜索（第二名尺度细化收益极小，
    // 掩码匹配耗时高，省去以控制识别延迟）
    double best = coarse[0].first;
    {
        const double s0 = coarse[0].second;
        for (int i = -4; i <= 4; ++i) {
            const double s = s0 * (1.0 + 0.02 * i);
            if (s < minScale || s > maxScale + 1e-6)
                continue;
            best = std::max(best, scoreAt(s));
        }
    }
    return best;
}

// Trigger 半分辨率级联门限（低于该值直接否决，不做全分辨率复核）
constexpr double kTriggerHalfThreshold = 0.55;

// 颜色门控的启用门槛（模板像素面积）。门控的本意是：在整块面板 ROI（420×192）
// 上做多尺度匹配之前先用颜色特征快速否决，省掉一次昂贵匹配。
// 当前模板是 38×43 的单个汉字，匹配本身就是微秒级，而门控反而会误杀合法画面——
// 背景那道移动的紫色光带扫过字面时，深色像素占比会从 0.50 掉到 0.13，远低于
// 门限 0.45（实测双打 test3/test4 正因此在旧逻辑下被否决）。
// 故按模板面积决定是否启用：大模板照旧门控，小模板跳门控、直接用 NCC 分数判别。
constexpr double kTriggerColorGateMinArea = 8000.0;

// 当前模板集合里最大的模板是否大到值得先做颜色门控
bool triggerColorGateNeeded(const std::vector<TplEntry>& tpls)
{
    double maxArea = 0.0;
    for (const TplEntry& t : tpls)
        maxArea = std::max(maxArea, static_cast<double>(t.bgr.total()));
    return maxArea >= kTriggerColorGateMinArea;
}

// Trigger 匹配的尺度窗口（相对模板原始尺寸）：
//   lo = frame.width / referenceWidth × (1 − band)
//   hi = frame.width / referenceWidth × (1 + band)
// referenceWidth 是方案参考宽度（1920 方案 1920，2688 方案 2688）。
// 归一化 ROI 随帧宽等比缩放，触发元素相对模板的渲染尺度就是帧宽与参考宽之比，
// 因此不必从 1.0 扫到 0.30（那是为精灵立绘的多档渲染尺寸准备的）。
// 注意：必须以整帧尺寸推算，不能传 crop（ROI）尺寸——窗口对半分辨率图同样适用，
// 因为图的缩放与模板的缩放是同一个 0.5 系数，scale 语义在两级一致。
// 窗口内仍保留 ±8% 的邻域细化，覆盖抗锯齿/取整带来的细微偏差。
std::pair<double, double> triggerScaleWindow(const RoiConfig& roi, const cv::Size& frameSize)
{
    const double reference = roi.referenceWidth > 1.0 ? roi.referenceWidth : 1920.0;
    const double expected = frameSize.width > 0 ? frameSize.width / reference : 1.0;
    const double lo = std::max(0.05, expected * (1.0 - roi.triggerScaleBand));
    const double hi = expected * (1.0 + roi.triggerScaleBand);
    return {lo, std::max(lo, hi)};
}

// 门控 1：颜色快速否决（深藏青占比 + 亮色占比）。
// 触发面板以深藏青色为主 + 少量亮色文字，特征明显；背景明显更亮或更花的
// 画面（如对战场景、主菜单）在这里就被刷掉，省下一次模板匹配。
// Trigger.png 参考值：深色 ~84%，亮色 ~5%；双打/单打共用同一门控。
bool triggerColorGatePass(const cv::Mat& crop)
{
    if (crop.empty() || crop.channels() != 3)
        return false;
    double dark = 0, light = 0, total = 0;
    for (int y = 0; y < crop.rows; ++y) {
        const cv::Vec3b* p = crop.ptr<cv::Vec3b>(y);
        for (int x = 0; x < crop.cols; ++x) {
            const int mx = std::max({p[x][0], p[x][1], p[x][2]});
            const int mn = std::min({p[x][0], p[x][1], p[x][2]});
            if (mx < 64)
                dark += 1.0;
            if (mn > 180)
                light += 1.0;
            total += 1.0;
        }
    }
    if (total <= 0.0)
        return false;
    const double darkFrac = dark / total;
    const double lightFrac = light / total;
    return darkFrac > 0.45 && lightFrac > 0.005 && lightFrac < 0.5;
}

} // namespace

// ---------------------------------------------------------------------------
// 2688×1216 实机方案（用户 2026-10 实机截图标定）
//
// 画面与 1920 版是同一套选人 UI，但卡片式槽位更紧凑：每格 127×114，左右两侧
// 都是完整立绘，因此不需要 1920 版对方的“只取左侧 2/3”裁切，也不需要我方
// 110×110 小方格的 inpaint/内容掩码专用管线（mySlotsDirect=true）。
//
// 坐标语义与 1920 版保持一致：左列 = 我方，右列 = 对方。
// 左列（我方）x=813，y=181/320/462/607/749/890；
// 右列（对方）x=2081，y=182/327/468/604/752/886。
RoiConfig make2688RoiConfig()
{
    RoiConfig roi;
    const double W = 2688.0;
    const double H = 1216.0;

    // Trigger：「请选出 4 只 / 3 只」文字面板。单打/双打模板都是 400×141，
    // 且实机位置完全一致，共用一个 ROI。
    roi.triggerX0 = 1031.0 / W;
    roi.triggerY0 = 222.0 / H;
    roi.triggerX1 = (1031.0 + 400.0) / W;
    roi.triggerY1 = (222.0 + 141.0) / H;

    // 模式判别：顶部「单打对战 / 双打对战」的那个字，(1366,26) 44×44。
    roi.modeX0 = 1366.0 / W;
    roi.modeY0 = 26.0 / H;
    roi.modeX1 = (1366.0 + 44.0) / W;
    roi.modeY1 = (26.0 + 44.0) / H;

    // 我方：左列卡片，从上到下 6 格（精灵位于卡片右侧，ROI 已按立绘紧裁）。
    const double myY[6] = {181.0, 320.0, 462.0, 607.0, 749.0, 890.0};
    for (int i = 0; i < 6; ++i) {
        roi.mySlotRois[static_cast<size_t>(i)] = {
            813.0 / W, myY[i] / H, (813.0 + 127.0) / W, (myY[i] + 114.0) / H};
    }

    // 对方：右列卡片，从上到下 6 格。
    const double enemyY[6] = {182.0, 327.0, 468.0, 604.0, 752.0, 886.0};
    for (int i = 0; i < 6; ++i) {
        roi.slotRois[static_cast<size_t>(i)] = {
            2081.0 / W, enemyY[i] / H, (2081.0 + 127.0) / W, (enemyY[i] + 114.0) / H};
    }

    // ROI 已紧贴立绘：不再做水平二次裁切。
    roi.slotMatchXFraction = 1.0;

    // Trigger/模式模板按 2688 原生像素裁剪，期望渲染尺度 = 1.0。
    roi.referenceWidth = 2688.0;

    // 两侧都是完整卡片立绘：对方与我方共用卡片匹配管线。
    roi.cardSlots = true;
    roi.mySlotsDirect = true;

    // 2688 实机截图的卡片立绘渲染尺度实测约 0.92-0.95×（模板为 128×128 紧凑
    // 裁剪）。127×114 的语义 ROI 会裁掉高立绘的上下边缘，因此匹配窗口四周
    // 外扩 6px（仍在卡片/卡片间隙内），L2 尺度上限放宽到 0.98。
    //   L1：预存 0.94× quarter 档（30×30）做全库粗筛（兜底 0.88×）；
    //   L2：0.94/0.86/0.78 粗扫 + 最佳档 ±8% 细化。
    roi.cardMatchPadding = 6;
    roi.cardL2Coarse = {0.94, 0.86, 0.78};
    roi.cardL2RefineMin = 0.72;
    roi.cardL2RefineMax = 0.98;

    // 阈值沿用 1920 方案（0.62 / 0.05），先观察实机分数再调。
    return roi;
}

// ---------------------------------------------------------------------------
bool VisionEngine::addTriggerTemplate(const cv::Mat& bgr, const QString& name)
{
    if (bgr.empty())
        return false;
    TplEntry t;
    t.bgr = bgr.clone();
    cv::resize(t.bgr, t.half, {}, 0.5, 0.5, cv::INTER_AREA);
    t.name = name.isEmpty() ? QStringLiteral("Trigger%1").arg(static_cast<int>(triggerTpls_.size()) + 1) : name;
    triggerTpls_.push_back(std::move(t));
    // 模板集合变化：迟滞状态与命中下标作废，下一帧重新判定
    triggerActive_ = false;
    triggerHits_ = triggerMisses_ = 0;
    lastTriggerIdx_.store(-1, std::memory_order_relaxed);
    enemyTierCache_.store(-1, std::memory_order_relaxed);
    enemyTierCacheW_.store(0, std::memory_order_relaxed);
    enemyTierCacheH_.store(0, std::memory_order_relaxed);
    return true;
}

bool VisionEngine::setTriggerTemplate(const cv::Mat& bgr, const QString& name)
{
    triggerTpls_.clear();
    return addTriggerTemplate(bgr, name);
}

// 模式模板：只服务 detectBattleMode，不影响 Trigger 迟滞状态。
bool VisionEngine::addModeTemplate(const cv::Mat& bgr, const QString& name)
{
    if (bgr.empty())
        return false;
    TplEntry t;
    t.bgr = bgr.clone();
    cv::resize(t.bgr, t.half, {}, 0.5, 0.5, cv::INTER_AREA);
    t.name = name.isEmpty() ? QStringLiteral("Mode%1").arg(static_cast<int>(modeTpls_.size()) + 1) : name;
    modeTpls_.push_back(std::move(t));
    return true;
}

QString VisionEngine::triggerTemplateName(int index) const
{
    if (index < 0 || index >= static_cast<int>(triggerTpls_.size()))
        return {};
    return triggerTpls_[index].name;
}

QString VisionEngine::modeTemplateName(int index) const
{
    if (index < 0 || index >= static_cast<int>(modeTpls_.size()))
        return {};
    return modeTpls_[index].name;
}

QString VisionEngine::lastTriggerTemplateName() const
{
    return triggerTemplateName(lastTriggerIdx_.load(std::memory_order_relaxed));
}

// 返回各模板在当前帧的全分辨率匹配分数（与模板顺序一致）。
// 与 triggerMatchIndex 用同一套级联（颜色门控 → 半分辨率 → 全分辨率），
// 门控不过则全部记 0；用于自检输出与离线调参。
std::vector<double> VisionEngine::triggerScores(const cv::Mat& frameBgr) const
{
    std::vector<double> out(triggerTpls_.size(), 0.0);
    if (triggerTpls_.empty() || frameBgr.empty())
        return out;

    const cv::Rect roi = triggerRect(frameBgr.size());
    const cv::Mat crop = frameBgr(roi);
    if (triggerColorGateNeeded(triggerTpls_) && !triggerColorGatePass(crop))
        return out;

    cv::Mat half;
    cv::resize(crop, half, {}, 0.5, 0.5, cv::INTER_AREA);
    const auto [scaleLo, scaleHi] = triggerScaleWindow(roi_, frameBgr.size());
    for (size_t i = 0; i < triggerTpls_.size(); ++i) {
        const double halfScore = matchMultiScale(half, triggerTpls_[i].half, scaleLo, 0.88, {}, scaleHi);
        if (halfScore < kTriggerHalfThreshold)
            continue;
        out[i] = matchMultiScale(crop, triggerTpls_[i].bgr, scaleLo, 0.88, {}, scaleHi);
    }
    return out;
}

double VisionEngine::triggerScore(const cv::Mat& frameBgr) const
{
    const std::vector<double> scores = triggerScores(frameBgr);
    return scores.empty() ? 0.0 : *std::max_element(scores.begin(), scores.end());
}

int VisionEngine::triggerMatchIndexRoi(const cv::Mat& triggerCropBgr,
                                         const cv::Size& fullFrameSize) const
{
    if (triggerTpls_.empty() || triggerCropBgr.empty() ||
        fullFrameSize.width <= 0 || fullFrameSize.height <= 0)
        return -1;

    // ---- 门控 1：颜色快速否决（深藏青占比 + 亮色占比），失败直接跳过模板匹配 ----
    // 仅对"大片"模板启用（见 kTriggerColorGateMinArea 注释）。
    if (triggerColorGateNeeded(triggerTpls_) && !triggerColorGatePass(triggerCropBgr)) {
        lastTriggerIdx_.store(-1, std::memory_order_relaxed);
        return -1;
    }

    // ---- 门控 2 + 复核：逐个模板「半分辨率级联 → 全分辨率」，取最高分者 ----
    cv::Mat half;
    cv::resize(triggerCropBgr, half, {}, 0.5, 0.5, cv::INTER_AREA);
    const auto [scaleLo, scaleHi] = triggerScaleWindow(roi_, fullFrameSize);
    double bestPass = -1.0;   // 达到阈值的最高分
    int bestIdx = -1;
    for (size_t i = 0; i < triggerTpls_.size(); ++i) {
        const double halfScore = matchMultiScale(half, triggerTpls_[i].half, scaleLo, 0.88, {}, scaleHi);
        if (halfScore < kTriggerHalfThreshold)
            continue;
        const double fullScore = matchMultiScale(triggerCropBgr, triggerTpls_[i].bgr, scaleLo, 0.88, {}, scaleHi);
        if (fullScore >= roi_.triggerThreshold && fullScore > bestPass) {
            bestPass = fullScore;
            bestIdx = static_cast<int>(i);
        }
    }
    lastTriggerIdx_.store(bestIdx, std::memory_order_relaxed);
    return bestIdx;
}

int VisionEngine::triggerMatchIndex(const cv::Mat& frameBgr) const
{
    if (triggerTpls_.empty() || frameBgr.empty())
        return -1;

    const cv::Rect roi = triggerRect(frameBgr.size());
    return triggerMatchIndexRoi(frameBgr(roi), frameBgr.size());
}

bool VisionEngine::triggerMatchOnce(const cv::Mat& frameBgr) const
{
    return triggerMatchIndex(frameBgr) >= 0;
}

bool VisionEngine::triggerPresentOnce(const cv::Mat& frameBgr) const
{
    return triggerMatchOnce(frameBgr);
}

bool VisionEngine::updateTriggerHysteresis(bool hit)
{
    if (hit) {
        ++triggerHits_;
        triggerMisses_ = 0;
        if (triggerHits_ >= 2)
            triggerActive_ = true;
    }
    else {
        triggerHits_ = 0;
        if (++triggerMisses_ >= 3) {
            triggerActive_ = false;
            lastTriggerIdx_.store(-1, std::memory_order_relaxed);
            enemyTierCache_.store(-1, std::memory_order_relaxed);
            enemyTierCacheW_.store(0, std::memory_order_relaxed);
            enemyTierCacheH_.store(0, std::memory_order_relaxed);
        }
    }
    return triggerActive_;
}

bool VisionEngine::checkTrigger(const cv::Mat& frameBgr)
{
    const bool hit = triggerMatchIndex(frameBgr) >= 0;
    return updateTriggerHysteresis(hit);
}

bool VisionEngine::checkTriggerRoi(const cv::Mat& triggerCropBgr, const cv::Size& fullFrameSize)
{
    const bool hit = triggerMatchIndexRoi(triggerCropBgr, fullFrameSize) >= 0;
    return updateTriggerHysteresis(hit);
}

// ---------------------------------------------------------------------------
// 模式判别：Trigger 出现之后单独调用。
// 只在顶部信息条那个字的窄 ROI 内匹配两张模式模板（38×43，约 2ms），
// 与 Trigger 检测完全解耦 —— 检测用面板模板，判别用单字模板，互不干扰。
BattleModeResult VisionEngine::detectBattleMode(const cv::Mat& frameBgr) const
{
    BattleModeResult r;
    if (modeTpls_.empty() || frameBgr.empty())
        return r;

    const cv::Rect roi = modeRect(frameBgr.size());
    if (roi.width <= 0 || roi.height <= 0)
        return r;
    const cv::Mat crop = frameBgr(roi);

    // 模式模板很小，匹配本身只有微秒级，不做颜色门控（颜色特征会随背景光带剧烈波动）。
    const auto [scaleLo, scaleHi] = triggerScaleWindow(roi_, frameBgr.size());
    double best = -1.0, second = -1.0;
    int bestIdx = -1;
    for (size_t i = 0; i < modeTpls_.size(); ++i) {
        const double s = matchMultiScale(crop, modeTpls_[i].bgr, scaleLo, 0.88, {}, scaleHi);
        if (s > best) {
            second = best;
            best = s;
            bestIdx = static_cast<int>(i);
        }
        else if (s > second) {
            second = s;
        }
    }
    if (bestIdx < 0)
        return r;

    r.score = best;
    r.margin = second > 0.0 ? best - second : best;
    r.winner = modeTpls_[bestIdx].name;
    if (best < roi_.modeAcceptThreshold || r.margin < roi_.modeMinMargin)
        return r; // 不过阈值或两个模式咬得太近 -> 未判定

    // 模式取自模板名（"单打"/"双打"）；名字不认识时按顺序回退（第 2 张 = 单打）
    if (r.winner == QStringLiteral("单打"))
        r.mode = BattleMode::Single;
    else if (r.winner == QStringLiteral("双打"))
        r.mode = BattleMode::Double;
    else
        r.mode = bestIdx == 1 ? BattleMode::Single : BattleMode::Double;
    return r;
}

// ---------------------------------------------------------------------------
cv::Rect VisionEngine::slotRect(const cv::Size& frameSize, int index) const
{
    if (index < 0 || index >= static_cast<int>(roi_.slotRois.size()))
        return {};
    const SlotRoi& s = roi_.slotRois[index];
    return normRect(s.x0, s.y0, s.x1, s.y1, frameSize);
}

cv::Rect VisionEngine::mySlotRect(const cv::Size& frameSize, int index) const
{
    if (index < 0 || index >= static_cast<int>(roi_.mySlotRois.size()))
        return {};
    const SlotRoi& s = roi_.mySlotRois[index];
    return normRect(s.x0, s.y0, s.x1, s.y1, frameSize);
}

namespace {
// 六槽位 ROI 纵向拼接（槽位间留分隔线，供 UI 核对）
cv::Mat slotStripImpl(const cv::Mat& frameBgr, const std::array<SlotRoi, 6>& rois,
                      const cv::Size& frameSize, double scale)
{
    cv::Mat strip;
    if (frameBgr.empty())
        return strip;

    for (int i = 0; i < static_cast<int>(rois.size()); ++i) {
        const SlotRoi& s = rois[i];
        const cv::Rect r = normRect(s.x0, s.y0, s.x1, s.y1, frameSize);
        if (r.width <= 0 || r.height <= 0)
            continue;
        cv::Mat cell = frameBgr(r).clone();
        if (scale > 0.0 && std::abs(scale - 1.0) > 1e-6)
            cv::resize(cell, cell, {}, scale, scale, cv::INTER_AREA);

        if (strip.empty()) {
            strip = cell;
            continue;
        }
        // 槽位间 2px 分隔线（#3a4458）
        cv::Mat sep(std::max(2, cvRound(2 * scale)), cell.cols, CV_8UC3,
                    cv::Scalar(0x58, 0x44, 0x3a));
        cv::Mat joined;
        cv::vconcat(std::vector<cv::Mat>{strip, sep, cell}, joined);
        strip = joined;
    }
    return strip;
}
} // namespace

cv::Mat VisionEngine::slotStrip(const cv::Mat& frameBgr, double scale) const
{
    return slotStripImpl(frameBgr, roi_.slotRois, frameBgr.size(), scale);
}

cv::Mat VisionEngine::mySlotStrip(const cv::Mat& frameBgr, double scale) const
{
    return slotStripImpl(frameBgr, roi_.mySlotRois, frameBgr.size(), scale);
}

cv::Rect VisionEngine::triggerRect(const cv::Size& frameSize) const
{
    return normRect(roi_.triggerX0, roi_.triggerY0, roi_.triggerX1, roi_.triggerY1, frameSize, roi_.triggerMargin);
}

cv::Rect VisionEngine::modeRect(const cv::Size& frameSize) const
{
    return normRect(roi_.modeX0, roi_.modeY0, roi_.modeX1, roi_.modeY1, frameSize);
}

// ---------------------------------------------------------------------------
// 从数据目录加载 Trigger 模板（检测用）：
//   Trigger.png  → 「请选出4只」面板
//   Trigger2.png → 「请选出3只」面板
// 两张都缺失时返回 0（调用方应视 Trigger 检测不可用）。
// 只缺一张时仍可工作：两张面板模板在单打/双打画面上都会命中（实测 0.73~0.96），
// 任一命中即算 Trigger 出现；它们只回答"是否有队伍选择画面"，不区分模式。
int loadTriggerTemplateFiles(VisionEngine& engine, const QString& dataDir,
                             const QStringList& fileNames, QStringList* loadedFiles)
{
    int n = 0;
    for (const QString& fileName : fileNames) {
        const cv::Mat img = imreadUnicode(QDir(dataDir).filePath(fileName), cv::IMREAD_UNCHANGED);
        if (img.empty())
            continue;
        cv::Mat bgr;
        if (img.channels() == 4)
            cv::cvtColor(img, bgr, cv::COLOR_BGRA2BGR);
        else
            bgr = img;
        if (engine.addTriggerTemplate(bgr, fileName)) {
            ++n;
            if (loadedFiles)
                loadedFiles->push_back(fileName);
        }
    }
    return n;
}

int loadTriggerTemplates(VisionEngine& engine, const QString& dataDir, QStringList* loadedFiles)
{
    static const char* const kTriggers[] = {"Trigger.png", "Trigger2.png"};
    QStringList fileNames;
    for (const char* file : kTriggers)
        fileNames.push_back(QString::fromLatin1(file));
    return loadTriggerTemplateFiles(engine, dataDir, fileNames, loadedFiles);
}

// ---------------------------------------------------------------------------
// 从数据目录加载模式模板（判别用）：
//   ModeDouble.png → 双打（顶部信息条的「双」字）
//   ModeSingle.png → 单打（顶部信息条的「单」字）
// 只用于 detectBattleMode；两张都缺时返回 0，模式判别恒为 Unknown。
// 只装一张时也能工作（另一模式永远判不出来），但建议两张都装。
int loadModeTemplateFiles(VisionEngine& engine, const QString& dataDir,
                          const QStringList& fileNames, QStringList* loadedFiles)
{
    int n = 0;
    for (const QString& fileName : fileNames) {
        const cv::Mat img = imreadUnicode(QDir(dataDir).filePath(fileName), cv::IMREAD_UNCHANGED);
        if (img.empty())
            continue;
        cv::Mat bgr;
        if (img.channels() == 4)
            cv::cvtColor(img, bgr, cv::COLOR_BGRA2BGR);
        else
            bgr = img;
        if (engine.addModeTemplate(bgr, modeTemplateDisplayName(fileName))) {
            ++n;
            if (loadedFiles)
                loadedFiles->push_back(fileName);
        }
    }
    return n;
}

int loadModeTemplates(VisionEngine& engine, const QString& dataDir, QStringList* loadedFiles)
{
    static const char* const kModes[] = {"ModeDouble.png", "ModeSingle.png"};
    QStringList fileNames;
    for (const char* file : kModes)
        fileNames.push_back(QString::fromLatin1(file));
    return loadModeTemplateFiles(engine, dataDir, fileNames, loadedFiles);
}

// ---------------------------------------------------------------------------
namespace {

// [性能剖析] POKEC_VISION_PROFILE=1 时按阶段累计耗时（12 槽并行累加），
// recognize() 结束时一次性打到 stderr。识别期间只 fetch_add，无锁。
// POKEC_VISION_PROFILE=2（升级版）：追加我方 L1/L2 的 matchTemplate 与精修细分。
struct VisionProfile
{
    static std::atomic<long long> enemyL1, enemyL2; // 对方：quarter 粗筛 / 全分辨率精匹配
    static std::atomic<long long> myPrep, myL1, myL2; // 我方：预处理 / L1 / L2
    static std::atomic<long long> myL1Match, myL1Refine; // 我方 L1：raw 掩码匹配 / 精修打分
    static std::atomic<long long> myL2Match, myL2Refine; // 我方 L2：resize+掩码匹配 / 精修打分

    static void dump()
    {
        const int lvl = qEnvironmentVariableIntValue("POKEC_VISION_PROFILE");
        if (lvl <= 0)
            return;
        const auto ms = [](long long ns) { return ns / 1000000.0; };
        fprintf(stderr, "[VisionProfile] enemy L1 %.0fms L2 %.0fms | my prep %.0fms L1 %.0fms L2 %.0fms\n",
                ms(enemyL1.load()), ms(enemyL2.load()), ms(myPrep.load()), ms(myL1.load()), ms(myL2.load()));
        if (lvl >= 2)
            fprintf(stderr, "[VisionProfile] my L1 match %.0fms refine %.0fms | my L2 match %.0fms refine %.0fms\n",
                    ms(myL1Match.load()), ms(myL1Refine.load()),
                    ms(myL2Match.load()), ms(myL2Refine.load()));
    }
};
std::atomic<long long> VisionProfile::enemyL1 = 0;
std::atomic<long long> VisionProfile::enemyL2 = 0;
std::atomic<long long> VisionProfile::myPrep = 0;
std::atomic<long long> VisionProfile::myL1 = 0;
std::atomic<long long> VisionProfile::myL2 = 0;
std::atomic<long long> VisionProfile::myL1Match = 0;
std::atomic<long long> VisionProfile::myL1Refine = 0;
std::atomic<long long> VisionProfile::myL2Match = 0;
std::atomic<long long> VisionProfile::myL2Refine = 0;

// 细分剖析开关（POKEC_VISION_PROFILE>=2 时逐调用计时；<=1 时原子计数器
// 仍在累加——原子 fetch_add 是无争用下的廉价 RMW，但为细粒度测量更干净，
// 这里用静态标志跳过计时分支本身……计时本身不做也行，两个累加直接计时间差）
inline bool profDetail()
{
    static const bool v = qEnvironmentVariableIntValue("POKEC_VISION_PROFILE") >= 2;
    return v;
}

using Clock = std::chrono::steady_clock;
inline long long nsSince(const Clock::time_point& t0)
{
    return std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - t0).count();
}

// ---------------------------------------------------------------------------
// 固定线程池：L1 块 + L2 点任务共用（12 槽 × 数百任务），队列即天然负载均衡。
// 线程数 = 硬件逻辑核 - 4（留给主线程/采集/UI），夹在 4..32。
// 任务在池内直接写槽位结果数组（每槽每模板/每候选一个独占槽，无竞争），
// 最后一个完成者汇总——编排在 VisionEngine::recognize 内、识别期间所有任务
// 全部 waitAll 后才返回，因此任务持有引用不会悬空。
// ---------------------------------------------------------------------------
class TaskPool
{
public:
    explicit TaskPool(int n)
    {
        workers_.reserve(n);
        for (int i = 0; i < n; ++i)
            workers_.emplace_back([this] { work(); });
    }
    ~TaskPool()
    {
        {
            std::lock_guard<std::mutex> lk(mtx_);
            stop_ = true;
        }
        cv_.notify_all();
        for (auto& w : workers_)
            w.join();
    }
    void submit(std::function<void()> f)
    {
        {
            std::lock_guard<std::mutex> lk(mtx_);
            tasks_.push_back(std::move(f));
        }
        cv_.notify_one();
    }
    // 等待队列全部排空且无正在执行的任务（调用方须保证 waitAll 期间不再提交）
    void waitAll()
    {
        std::unique_lock<std::mutex> lk(mtx_);
        cvDone_.wait(lk, [this] { return tasks_.empty() && active_ == 0; });
    }

private:
    void work()
    {
        for (;;) {
            std::function<void()> f;
            {
                std::unique_lock<std::mutex> lk(mtx_);
                cv_.wait(lk, [this] { return stop_ || !tasks_.empty(); });
                if (stop_ && tasks_.empty())
                    return;
                f = std::move(tasks_.front());
                tasks_.pop_front();
                ++active_;
            }
            f();
            {
                std::lock_guard<std::mutex> lk(mtx_);
                --active_;
            }
            cvDone_.notify_all();
        }
    }

    std::mutex mtx_;
    std::condition_variable cv_, cvDone_;
    std::deque<std::function<void()>> tasks_;
    std::vector<std::thread> workers_;
    int active_ = 0;
    bool stop_ = false;
};

inline TaskPool& globalPool()
{
    static TaskPool pool([]{
        // 并行度单一来源：池线程之外再让 OpenCV 内部线程池跑掩码匹配会严重
        // 互相争抢（实测池 20 线程 + OpenCV 内部 24 线程，单帧识别线程时间
        // 总和膨胀 ~5×、CPU 满载无谓消耗）。Trigger 复核是 420×192 小 ROI、
        // 单线程每帧毫秒级，无碍——统一 setNumThreads(1)，并行只走 TaskPool。
        cv::setNumThreads(1);
                const unsigned hw = std::thread::hardware_concurrency();
        const int detected = hw > 0 ? static_cast<int>(hw) : 8;
        // Template matching is memory-bandwidth bound. Spawning one task per
        // hardware thread made the previous implementation slower on high-core
        // machines because workers scan the same large ROI concurrently.
        // Keep a conservative default and allow benchmark/production tuning.
        const int configured = qEnvironmentVariableIntValue("POKEC_VISION_THREADS");
#ifdef __ANDROID__
        const int n = configured > 0 ? configured : std::clamp(detected, 2, 4);
#else
        const int n = configured > 0 ? configured : std::clamp(detected, 4, 24);
#endif
        return std::clamp(n, 2, 32);
    }());
    return pool;
}

// ---------------------------------------------------------------------------
// 形态归一最终判定（matchSlot / matchMySlot 共用）。
//
// 同一图鉴数字的尾缀形态：数据库有独立资料时，属性/种族值/特性三者全同才
// 归并；缺少独立资料时也归并到数字本体。分组取各形态最高 L2 分，组内 ≥2 个
// 形态分数接近最优时按系数提升分组置信度；任一资料不同的形态以自身为组。
// acceptThreshold 与 top1/top2 边距都在"本体分组间"判定——同一物种不同形态
// 分数接近（如 0925 一家鼠两形态仅差 3pp）原先被误判为 top1/top2 边距不足而
// 拒识，分组后才是真正的"跨物种置信度之比"。Mega 模板在加载时已排除。
// baseMap 为空时退化为按文件夹（folderId 即本体）逐项判定，行为与旧逻辑一致。
// ---------------------------------------------------------------------------
constexpr double kFormBoost = 0.04;       // 每多一个相似形态的置信度提升系数
constexpr double kFormSimilarAbs = 0.45;  // 计为"相似"的绝对分数下限（低于纯属巧合）
constexpr double kFormSimilarBand = 0.25; // 与组内最优分的差 ≤ 该值视为"相似"

QString normalizedFormId(const QString& folderId, const QHash<QString, QString>& baseMap)
{
    const auto exact = baseMap.constFind(folderId);
    if (exact != baseMap.constEnd())
        return exact->second;

    // 图库有尾缀形态、数据库无独立条目：按相同的数字图鉴 ID 归一本体。
    // 数据库若有独立条目，上面的精确映射会优先决定它应归并还是保持自身。
    int digits = 0;
    while (digits < folderId.size() && std::isdigit(static_cast<unsigned char>(folderId.at(digits))) != 0)
        ++digits;
    if (digits > 0 && digits < folderId.size()) {
        const auto base = baseMap.constFind(folderId.left(digits));
        if (base != baseMap.constEnd())
            return base->second;
    }
    return folderId;
}

std::pair<QString, double> rankByBase(const std::map<QString, double>& bestByFolder,
                                      const QHash<QString, QString>& baseMap,
                                      double acceptThreshold, double minMargin,
                                      std::vector<std::pair<QString, double>>* topOut)
{
    // 分组：baseId → 组内各形态最高分；相似形态计数（相对组内最优）
    std::map<QString, double> groupMax; // baseId → 组内形态最高 L2 分
    for (const auto& [folderId, score] : bestByFolder) {
        const QString baseId = normalizedFormId(folderId, baseMap);
        auto g = groupMax.find(baseId);
        if (g == groupMax.end())
            groupMax.emplace(baseId, score);
        else
            g->second = std::max(g->second, score);
    }
    std::map<QString, int> groupSimilar;
    for (const auto& [folderId, score] : bestByFolder) {
        const QString baseId = normalizedFormId(folderId, baseMap);
        const double m = groupMax.at(baseId);
        if (score >= kFormSimilarAbs && score >= m - kFormSimilarBand)
            ++groupSimilar[baseId];
    }

    // 分组最终分：最高形态分 × 提升系数（≥2 形态相似），逐组取 top 排序
    std::vector<std::pair<QString, double>> ranked; // (baseId, 最终分)
    ranked.reserve(groupMax.size());
    for (const auto& [baseId, score] : groupMax) {
        const int n = std::max(1, groupSimilar.count(baseId) ? groupSimilar.at(baseId) : 0);
        const double boosted = std::min(1.0, score * (1.0 + kFormBoost * (n - 1)));
        ranked.emplace_back(baseId, boosted);
    }
    std::sort(ranked.begin(), ranked.end(),
              [](const auto& a, const auto& b) { return a.second > b.second; });

    // 诊断出参：分组后 top ≤10 候选（不截断判定逻辑）
    if (topOut)
        for (int k = 0; k < static_cast<int>(ranked.size()) && k < 10; ++k)
            topOut->push_back(ranked[k]);

    const double best = ranked[0].second;
    if (best < acceptThreshold)
        return {QString(), best};
    // top1-top2 边距过小 → 视为不确定（错配时 top1/top2 常仅差 0.01~0.03）
    if (ranked.size() > 1 && best - ranked[1].second < minMargin)
        return {QString(), best};
    return {ranked[0].first, best};
}

// 对方槽位匹配（解耦为可并行的块函数；串联逻辑在 VisionEngine::recognize 编排）：
// L1 全量 quarter 多尺度（1.0/0.9/0.8 档）掩码匹配分「模板区间块」并行，
// 按文件夹去重取 top-12 → L2 全分辨率多尺度掩码精匹配按文件夹并行
// （同文件夹只带 L1 代表模板）。分数与串行版逐位一致（每模板/每文件夹的
// 计算步骤完全不变，只是多线程交错执行）。
// 不做颜色直方图预筛（背景污染会筛掉真值）；掩码匹配只对精灵内容像素做相关，
// 背景不参与（暗色精灵在暗背景下分数显著提升，参考截图六槽位实测 0.89-0.95）。
constexpr int kEnemyTopL2 = 12;

// L1 一块：tpls[begin,end) 每模板三档 quarter 掩码匹配取最佳，写 out[i]。
// 每模板按 1.0×/0.90×/0.80× 三档 quarter 模板各匹配一次取最佳——档位在
// SpriteDb 加载时预缩放。渲染尺度偏离 1.0× 的精灵在固定 1.0× quarter
// 匹配下分数崩溃（0861 案：1.0× 仅 24% 排全库第 123 名，L2 却 79%），
// 曾因此漏出 top-12 粗筛。单档不合适的模板按档跳过（模板大于窗口）。
void l1BlockEnemy(const cv::Mat& quarter, const std::vector<SpriteTpl>& tpls,
                  int begin, int end, double* out)
{
    const auto t0 = Clock::now();
    cv::Mat result;
    for (int i = begin; i < end; ++i) {
        const SpriteTpl& t = tpls[i];
        const cv::Mat* tierImg[3] = {&t.quarter, &t.q090, &t.q080};
        const cv::Mat* tierMask[3] = {&t.quarterMask, &t.qMask090, &t.qMask080};
        double best = -1.0;
        for (int g = 0; g < 3; ++g) {
            const cv::Mat& ti = *tierImg[g];
            if (ti.cols > quarter.cols || ti.rows > quarter.rows)
                continue;
            cv::matchTemplate(quarter, ti, result, cv::TM_CCOEFF_NORMED, *tierMask[g]);
            double maxV;
            cv::minMaxLoc(result, nullptr, &maxV);
            best = std::max(best, maxV);
        }
        out[i] = best;
    }
    VisionProfile::enemyL1 += nsSince(t0);
}

// L2 一点：某候选文件夹代表模板的全分辨率多尺度精匹配（尺度 1.0/0.9/0.81）
double scoreEnemyPrepared(const cv::Mat& crop, const cv::Mat& tpl, const cv::Mat& mask)
{
    if (tpl.empty() || tpl.cols > crop.cols || tpl.rows > crop.rows)
        return -1.0;
    cv::Mat result;
    cv::matchTemplate(crop, tpl, result, cv::TM_CCOEFF_NORMED, mask);
    double maxV;
    cv::minMaxLoc(result, nullptr, &maxV);
    return maxV;
}

// L2：按需解码原分辨率模板并在 1.0/0.90/0.81 三档粗扫 + 最佳档 ±8% 细化
double l2OneEnemy(const cv::Mat& crop, const SpriteTpl& t)
{
    const auto t0 = Clock::now();
    cv::Mat bgr, mask;
    if (!SpriteDb::loadFullSprite(t.imagePath, bgr, mask))
        return -1.0;

    auto scoreAt = [&](double s) -> double {
        const int tw = std::max(8, static_cast<int>(std::lround(bgr.cols * s)));
        const int th = std::max(8, static_cast<int>(std::lround(bgr.rows * s)));
        if (tw > crop.cols || th > crop.rows)
            return -1.0;
        cv::Mat scaled, scaledMask, result;
        cv::resize(bgr, scaled, {tw, th}, 0, 0, cv::INTER_AREA);
        cv::resize(mask, scaledMask, {tw, th}, 0, 0, cv::INTER_NEAREST);
        cv::matchTemplate(crop, scaled, result, cv::TM_CCOEFF_NORMED, scaledMask);
        double maxV;
        cv::minMaxLoc(result, nullptr, &maxV);
        return maxV;
    };

    double best = -1.0;
    double bestScale = 1.0;
    const std::pair<double, double> coarse[] = {
        {scoreEnemyPrepared(crop, bgr, mask), 1.0},
        {scoreAt(0.90), 0.90},
        {scoreAt(0.81), 0.81},
    };
    for (const auto& [score, scale] : coarse) {
        if (score > best) {
            best = score;
            bestScale = scale;
        }
    }
    for (int i = -4; i <= 4; ++i) {
        const double s = bestScale * (1.0 + 0.02 * i);
        if (s >= 0.80 && s <= 1.0)
            best = std::max(best, scoreAt(s));
    }
    VisionProfile::enemyL2 += nsSince(t0);
    return best;
}
// ---- 方案A：帧内尺度探测（槽位 0 三档全库 → 全局尺度档）----
// 同帧六个槽位的渲染尺度一致（镜头缩放全局生效），因此只需在一个槽位上
// 全库三档匹配，记录每模板的 argmax 档位，按 top-10 分数模板的多数档投票出
// 本帧的"全局尺度档"——其余 5 个槽位的 L1 只跑该档（3 档 → 1 档）。
// 投票不明显（<6/10，含分数过低/无精灵画面）时回退三档，与旧行为逐位一致。

// 探测用 L1 块：每模板三档 quarter 掩码匹配，写最佳分与 argmax 档（0=1.0×/1=0.9×/2=0.8×）
void l1BlockEnemyProbe(const cv::Mat& quarter, const std::vector<SpriteTpl>& tpls,
                       int begin, int end, double* out, int* outTier)
{
    const auto t0 = Clock::now();
    cv::Mat result;
    for (int i = begin; i < end; ++i) {
        const SpriteTpl& t = tpls[i];
        const cv::Mat* tierImg[3] = {&t.quarter, &t.q090, &t.q080};
        const cv::Mat* tierMask[3] = {&t.quarterMask, &t.qMask090, &t.qMask080};
        double best = -1.0;
        int arg = 1; // 中间档作默认值（模板全超窗时不会出现，仅防不确定）
        for (int g = 0; g < 3; ++g) {
            const cv::Mat& ti = *tierImg[g];
            if (ti.cols > quarter.cols || ti.rows > quarter.rows)
                continue;
            cv::matchTemplate(quarter, ti, result, cv::TM_CCOEFF_NORMED, *tierMask[g]);
            double maxV;
            cv::minMaxLoc(result, nullptr, &maxV);
            if (maxV > best) {
                best = maxV;
                arg = g;
            }
        }
        out[i] = best;
        outTier[i] = arg;
    }
    VisionProfile::enemyL1 += nsSince(t0);
}

// 单档 L1 块（槽位 1..5）：只跑探测得到的全局尺度档（其余两档省略）
void l1BlockEnemyTier(const cv::Mat& quarter, const std::vector<SpriteTpl>& tpls,
                      int begin, int end, int tier, double* out)
{
    const auto t0 = Clock::now();
    cv::Mat result;
    for (int i = begin; i < end; ++i) {
        const SpriteTpl& t = tpls[i];
        const cv::Mat* tierImg[3] = {&t.quarter, &t.q090, &t.q080};
        const cv::Mat* tierMask[3] = {&t.quarterMask, &t.qMask090, &t.qMask080};
        const cv::Mat& ti = *tierImg[tier];
        double best = -1.0;
        if (ti.cols <= quarter.cols && ti.rows <= quarter.rows) {
            cv::matchTemplate(quarter, ti, result, cv::TM_CCOEFF_NORMED, *tierMask[tier]);
            double maxV;
            cv::minMaxLoc(result, nullptr, &maxV);
            best = maxV;
        }
        out[i] = best;
    }
    VisionProfile::enemyL1 += nsSince(t0);
}

// ---------------------------------------------------------------------------
// 2688×1216 卡片槽管线（对方/我方共用）
//
// 卡片立绘的渲染尺度在同一帧内固定（不是 3D 场景里的镜头缩放），实测约
// 0.89×：模板 128×128、槽位 114 高，模板最多只能缩放到 114/128 ≈ 0.89。
// 因此不需要 1920 版的尺度探测：
//   L1：quarter 图（32×28）用预存的 0.88× 档（28×28）做全库粗筛；
//   L2：全分辨率粗扫 0.88/0.80/0.72，再对最佳档 ±8% 细化（上限 0.89）。
// 只对精灵内容像素做掩码相关，卡片底色不参与。
// ---------------------------------------------------------------------------
void l1BlockCard(const cv::Mat& quarter, const std::vector<SpriteTpl>& tpls,
                 int begin, int end, double* out)
{
    const auto t0 = Clock::now();
    cv::Mat result;
    for (int i = begin; i < end; ++i) {
        const SpriteTpl& t = tpls[i];
        // 主档 0.94×（外扩后的 quarter 图放得下）；异常小图回退 0.88×
        const cv::Mat* ti = &t.qCard;
        const cv::Mat* tm = &t.qMaskCard;
        if (ti->cols > quarter.cols || ti->rows > quarter.rows) {
            ti = &t.q088;
            tm = &t.qMask088;
        }
        double best = -1.0;
        if (ti->cols <= quarter.cols && ti->rows <= quarter.rows) {
            cv::matchTemplate(quarter, *ti, result, cv::TM_CCOEFF_NORMED, *tm);
            double maxV;
            cv::minMaxLoc(result, nullptr, &maxV);
            best = maxV;
        }
        out[i] = best;
    }
    VisionProfile::enemyL1 += nsSince(t0);
}

double l2OneCard(const cv::Mat& crop, const SpriteTpl& t, const RoiConfig& roi)
{
    const auto t0 = Clock::now();
    cv::Mat bgr, mask;
    if (!SpriteDb::loadFullSprite(t.imagePath, bgr, mask))
        return -1.0;

    // 卡片立绘尺度固定（同帧所有槽位一致），粗扫三档 + 最佳档 ±8% 细化。
    const auto& coarse = roi.cardL2Coarse;
    const double refineMin = roi.cardL2RefineMin;
    const double refineMax = roi.cardL2RefineMax;
    constexpr double kRefineStep = 0.02;

    auto scoreAt = [&](double s) -> double {
        const int tw = std::max(8, static_cast<int>(std::lround(bgr.cols * s)));
        const int th = std::max(8, static_cast<int>(std::lround(bgr.rows * s)));
        if (tw > crop.cols || th > crop.rows)
            return -1.0;
        cv::Mat scaled, scaledMask, result;
        cv::resize(bgr, scaled, {tw, th}, 0, 0, cv::INTER_AREA);
        cv::resize(mask, scaledMask, {tw, th}, 0, 0, cv::INTER_NEAREST);
        cv::matchTemplate(crop, scaled, result, cv::TM_CCOEFF_NORMED, scaledMask);
        double maxV;
        cv::minMaxLoc(result, nullptr, &maxV);
        return maxV;
    };

    double best = -1.0;
    double bestScale = coarse[0];
    for (double s : coarse) {
        const double v = scoreAt(s);
        if (v > best) {
            best = v;
            bestScale = s;
        }
    }
    // 最佳粗扫档 ±8%（0.02 步进），上下限由方案给定
    for (int i = -4; i <= 4; ++i) {
        const double s = bestScale * (1.0 + kRefineStep * i);
        if (s < refineMin - 1e-9 || s > refineMax + 1e-9)
            continue;
        best = std::max(best, scoreAt(s));
    }
    VisionProfile::enemyL2 += nsSince(t0);
    return best;
}

// ---------------------------------------------------------------------------
// 我方槽位专用匹配（110×110 小方格，与对方槽位 matchSlot 完全独立）。
//
// 背景：我方槽位画面是"模板立绘裁剪成瓷砖大小"的画法，精灵与白色圆角边框线
// 部分重叠，且超出瓷砖的翅膀/尾巴在画面中并不存在。普通掩码 CCOEFF 会把
// 裁掉的部件与白线都算作失配，参考截图 6 格最优分数被压到 0.20-0.76
// （同物种 6 格全部错过阈值 0.62）。专用管线（2026-09-04 离线调参，对标
// MuMu-20260902-011816-449.png，六只物种全对、0.78-0.94）：
//   1) inpaint 掉细白线（白色→粗块开运算之差）；
//   2) 内容掩码 = 与角块背景色 L2 距离 > 45（小球精灵"裁切"效应只能靠它去掉）；
//   3) L1 在 0.5× 图上用模板 0.42×（真实渲染 0.84×）做全库掩码匹配，
//      argmax 处再用 模板∩内容 交集掩码重打分（这一步把真值从 L1 34-140 名
//      提到第 0 名——纯 mask CCOEFF 对裁切画面不可分辨）；
//   4) L2 在原始尺度上精扫 0.70-1.00 + 最佳尺度 ±8% 细化，同样以交集掩码打分。
// 参数（0.42/0.84、距离 45、0.70-1.00）按 1920×1080 UI 调定，与对方无关。
// ---------------------------------------------------------------------------

// 手写掩码 CCOEFF_NORMED：掩码 = 模板∩内容的交集，只统计掩码像素。
// 与 OpenCV 4.12 的 cv::matchTemplate(TM_CCOEFF_NORMED, mask) 数学等价
// （源码 templmatch.cpp 762-908：分子 = 通道求和 CCorr(I, M·(T−T̄))，残差项
// ΣM·(T−T̄)=0 可忽略；分母 = 掩码像素上图像的方差 × 掩码像素上模板的方差；
// 均值都只对掩码内像素计算——即"掩码重归一化 CCOEFF"。早期与 Python cv2 5.0
// 的掩码实现对比出 0.45 vs 0.90 的差异纯属版本行为不同，4.12 保持一致）。
// 保留手写实现：L1/L2 需要掩码自动变化（模板∩内容），matchTemplate 的 mask
// 只能做模板原掩码；且此处多通道跨通道求和一次归一化，数值路径完全可控。
double maskedCoeffExact(const cv::Mat& win, const cv::Mat& tpl, const cv::Mat& mask,
                        const cv::Mat& content = {})
{
    std::array<double, 3> sI{}, sT{}, sII{}, sTT{}, sIT{};
    int n = 0;
    const bool intersect = !content.empty();
    for (int y = 0; y < win.rows; ++y) {
        const auto* pi = win.ptr<cv::Vec3b>(y);
        const auto* pt = tpl.ptr<cv::Vec3b>(y);
        const uchar* pm = mask.ptr<uchar>(y);
        const uchar* pc = intersect ? content.ptr<uchar>(y) : nullptr;
        for (int x = 0; x < win.cols; ++x) {
            if (!pm[x] || (intersect && !pc[x]))
                continue;
            ++n;
            for (int c = 0; c < 3; ++c) {
                const double i = pi[x][c];
                const double t = pt[x][c];
                sI[c] += i;
                sT[c] += t;
                sII[c] += i * i;
                sTT[c] += t * t;
                sIT[c] += i * t;
            }
        }
    }
    if (n < 10)
        return -1.0;
    double num = 0.0, denA = 0.0, denB = 0.0;
    for (int c = 0; c < 3; ++c) {
        num += sIT[c] - sI[c] * sT[c] / n;
        denA += sII[c] - sI[c] * sI[c] / n;
        denB += sTT[c] - sT[c] * sT[c] / n;
    }
    const double den = std::sqrt(std::max(0.0, denA)) * std::sqrt(std::max(0.0, denB));
    return den > 1e-12 ? num / den : -1.0;
}

constexpr double kMyColorDist = 45.0;   // 内容掩码：与角块背景色的 L2 距离阈值
constexpr double kMyL2Min = 0.72;       // L2 尺度带（模板相对原始图；方案B收窄：真实渲染
constexpr double kMyL2Max = 0.96;       // 0.82-0.84×，粗扫 0.72-0.96 步 0.04，两端 0.70-0.71
constexpr double kMyL2Step = 0.04;      // 与 0.97-1.00 由固定细化带 0.77-0.91 覆盖不到
constexpr double kMyL2Refine = 0.84;    // 的极端区由评估集验证后决定去留）
constexpr double kMyL2RefineStep = 0.02; // 实测真实渲染尺度 0.84（±8% 细化中心）
void prepMyCell(const cv::Mat& cropIn, cv::Mat& cleaned, cv::Mat& content)
{
    // 细白线：近白（min>195 且 max-min<35）减去 5×5 开运算（粗白块如棉球保留）
    std::array<cv::Mat, 3> ch;
    cv::split(cropIn, ch.data());
    cv::Mat mn, mx;
    cv::min(ch[0], ch[1], mn);
    cv::min(mn, ch[2], mn);
    cv::max(ch[0], ch[1], mx);
    cv::max(mx, ch[2], mx);
    cv::Mat white = (mn > 195) & ((mx - mn) < 35);
    cv::Mat opening;
    cv::morphologyEx(white, opening, cv::MORPH_OPEN, cv::getStructuringElement(cv::MORPH_RECT, {5, 5}));
    cv::Mat line;
    cv::subtract(white, opening, line);
    cv::inpaint(cropIn, line, cleaned, 3.0, cv::INPAINT_TELEA);

    // 背景色：四角 8×8 块中位数（避开精灵与边框线，内缩 9px）
    std::vector<cv::Vec3b> cornerPx;
    cornerPx.reserve(4 * 64);
    const int cs = 8;
    const int off = 9;
    for (int cy : {off, cleaned.rows - off - cs}) {
        for (int cx : {off, cleaned.cols - off - cs}) {
            cv::Rect r{std::clamp(cx, 0, cleaned.cols - cs), std::clamp(cy, 0, cleaned.rows - cs), cs, cs};
            for (int y = r.y; y < r.y + r.height; ++y)
                for (int x = r.x; x < r.x + r.width; ++x)
                    cornerPx.push_back(cleaned.at<cv::Vec3b>(y, x));
        }
    }
    std::array<int, 3> med{};
    for (int c = 0; c < 3; ++c) {
        std::vector<int> v;
        v.reserve(cornerPx.size());
        for (const auto& p : cornerPx)
            v.push_back(p[c]);
        std::sort(v.begin(), v.end());
        med[c] = v[v.size() / 2];
    }
    // 内容掩码：与背景色距离² > 45²，再开 3×3 去噪、闭 5×5 补洞、膨 2×2
    content.create(cropIn.size(), CV_8U);
    for (int y = 0; y < cleaned.rows; ++y) {
        const auto* p = cleaned.ptr<cv::Vec3b>(y);
        uchar* pc = content.ptr<uchar>(y);
        for (int x = 0; x < cleaned.cols; ++x) {
            double d = 0.0;
            for (int c = 0; c < 3; ++c) {
                const double v = p[x][c] - med[c];
                d += v * v;
            }
            pc[x] = d > kMyColorDist * kMyColorDist ? 255 : 0;
        }
    }
    cv::morphologyEx(content, content, cv::MORPH_OPEN, cv::getStructuringElement(cv::MORPH_RECT, {3, 3}));
    cv::morphologyEx(content, content, cv::MORPH_CLOSE, cv::getStructuringElement(cv::MORPH_RECT, {5, 5}));
    cv::dilate(content, content, cv::getStructuringElement(cv::MORPH_RECT, {2, 2}));
}

// raw 掩码 CCOEFF 图上取 top-k 位置，对每个位置做 模板∩内容 交集掩码精修，取最大。
// 只精修 raw 最大值一个位置不可靠：OpenCV 4.12（C++）与 5.0（Python 验证脚本）
// 的掩码 CCOEFF 语义有差异，raw argmax 可能落在错误位置（实测真值排到 (1,0) 而
// 正确位置在 (1,11)，两者 raw 仅差 0.01 量级）；精修分数对位置非常敏感
// （同窗口偏移 11px 从 0.88 跌到 0.03），所以对前 5 个位置都做精修取最大。
double refineTopK(const cv::Mat& img, const cv::Mat& content, const cv::Mat& tpl,
                  const cv::Mat& mask, const cv::Mat& res, int k = 5)
{
    if (res.empty())
        return -1.0;
    const int mW = mask.cols, mH = mask.rows;
    const int takeLimit = std::clamp(k, 1, 16);

    std::array<std::pair<float, cv::Point>, 16> top{};
    int take = 0;
    auto better = [](const auto& a, const auto& b) {
        if (a.first != b.first)
            return a.first > b.first;
        if (a.second.y != b.second.y)
            return a.second.y < b.second.y;
        return a.second.x < b.second.x;
    };

    for (int y = 0; y < res.rows; ++y) {
        const float* row = res.ptr<float>(y);
        for (int x = 0; x < res.cols; ++x) {
            const float score = row[x];
            if (score <= 0.0f)
                continue;
            std::pair<float, cv::Point> cur{score, cv::Point(x, y)};
            int pos = take;
            if (take < takeLimit) {
                ++take;
            }
            else {
                pos = takeLimit - 1;
                if (!better(cur, top[pos]))
                    continue;
            }
            while (pos > 0 && better(cur, top[pos - 1])) {
                top[pos] = top[pos - 1];
                --pos;
            }
            top[pos] = cur;
        }
    }

    double best = -1.0;
    for (int i = 0; i < take; ++i) {
        const cv::Point p = top[i].second;
        const cv::Rect r(p.x, p.y, mW, mH);
        best = std::max(best, maskedCoeffExact(img(r), tpl, mask, content(r)));
    }
    return best;
}

// 在（原始尺度）图上按尺度匹配并做交集掩码精修
double scoreMyScale(const cv::Mat& img, const cv::Mat& content, const cv::Mat& tplBgr,
                    const cv::Mat& tplMask, double s)
{
    const int tw = std::max(8, static_cast<int>(std::lround(tplBgr.cols * s)));
    const int th = std::max(8, static_cast<int>(std::lround(tplBgr.rows * s)));
    if (tw > img.cols || th > img.rows)
        return -1.0;
    const auto t0 = Clock::now();
    cv::Mat t, m;
    cv::resize(tplBgr, t, {tw, th}, 0, 0, cv::INTER_AREA);
    cv::resize(tplMask, m, {tw, th}, 0, 0, cv::INTER_NEAREST);
    cv::Mat res;
    cv::matchTemplate(img, t, res, cv::TM_CCOEFF_NORMED, m);
    if (res.empty())
        return -1.0;
    if (profDetail())
        VisionProfile::myL2Match += nsSince(t0);
    const auto t1 = Clock::now();
    const double r = refineTopK(img, content, t, m, res, 5);
    if (profDetail())
        VisionProfile::myL2Refine += nsSince(t1);
    return r;
}

// ---- L1 一块：tpls[begin,end) 在 0.5× 图上 + 模板 0.42×（真实渲染 0.84×）----
// 每模板先 raw 掩码匹配，再对 raw top-5 位置做 模板∩内容 交集掩码重打分，
// 写 out[i]（<0 = 该模板不适用）。
void l1BlockMy(const cv::Mat& quarterGray, const cv::Mat& quarterBgr,
               const cv::Mat& quarterContent, const std::vector<SpriteTpl>& tpls,
               int begin, int end, double* out)
{
    constexpr double kMyL1Tau = 0.42;
    const auto t0 = Clock::now();
    for (int i = begin; i < end; ++i) {
        const SpriteTpl& t = tpls[i];
        cv::Mat tq, tqGray, mq;
        if (!t.myL1.empty() && t.myL1.cols <= quarterGray.cols && t.myL1.rows <= quarterGray.rows) {
            tq = t.myL1;
            tqGray = t.myL1Gray;
            mq = t.myL1Mask;
        }
        else if (!t.myL1.empty()) {
            const int tw = std::min(t.myL1.cols, quarterGray.cols);
            const int th = std::min(t.myL1.rows, quarterGray.rows);
            cv::resize(t.myL1, tq, {tw, th}, 0, 0, cv::INTER_AREA);
            cv::cvtColor(tq, tqGray, cv::COLOR_BGR2GRAY);
            cv::resize(t.myL1Mask, mq, {tw, th}, 0, 0, cv::INTER_NEAREST);
        }
        else {
            cv::Mat bgr, mask;
            if (!SpriteDb::loadFullSprite(t.imagePath, bgr, mask)) {
                out[i] = -1.0;
                continue;
            }
            int tw = std::max(6, static_cast<int>(std::lround(bgr.cols * kMyL1Tau)));
            int th = std::max(6, static_cast<int>(std::lround(bgr.rows * kMyL1Tau)));
            tw = std::min(tw, quarterGray.cols);
            th = std::min(th, quarterGray.rows);
            cv::resize(bgr, tq, {tw, th}, 0, 0, cv::INTER_AREA);
            cv::cvtColor(tq, tqGray, cv::COLOR_BGR2GRAY);
            cv::resize(mask, mq, {tw, th}, 0, 0, cv::INTER_NEAREST);
        }
        const auto t0 = Clock::now();
        cv::Mat res;
        cv::matchTemplate(quarterGray, tqGray, res, cv::TM_CCOEFF_NORMED, mq);
        if (profDetail())
            VisionProfile::myL1Match += nsSince(t0);
        const auto t1 = Clock::now();
        double sc = refineTopK(quarterBgr, quarterContent, tq, mq, res, 5);
        if (profDetail())
            VisionProfile::myL1Refine += nsSince(t1);
        out[i] = sc > 0.0 ? sc : -1.0;
    }
    VisionProfile::myL1 += nsSince(t0);
}

// ---- L2 一点：某候选文件夹代表模板的原始尺度带精扫 + 最佳尺度 ±8% 细化 ----
// （0.70-1.00 步 0.03 + 0.78-0.90 步 0.02，交集掩码打分）
double l2OneMy(const cv::Mat& cleaned, const cv::Mat& content, const SpriteTpl& t)
{
    const auto t0 = Clock::now();
    cv::Mat bgr, mask;
    if (!SpriteDb::loadFullSprite(t.imagePath, bgr, mask))
        return -1.0;

    double best = -1.0;
    double bestScale = kMyL2Refine;
    for (const double scale : {0.76, 0.84, 0.92}) {
        const double v = scoreMyScale(cleaned, content, bgr, mask, scale);
        if (v > best) {
            best = v;
            bestScale = scale;
        }
    }
    if (best >= 0.45) {
        for (int i = -3; i <= 3; ++i) {
            const double s = std::clamp(bestScale * (1.0 + kMyL2RefineStep * i), kMyL2Min, kMyL2Max);
            best = std::max(best, scoreMyScale(cleaned, content, bgr, mask, s));
        }
    }
    else {
        for (double s = kMyL2Min; s <= kMyL2Max + 1e-9; s += kMyL2Step)
            best = std::max(best, scoreMyScale(cleaned, content, bgr, mask, s));
        if (best >= 0.0) {
            for (int i = -4; i <= 4; ++i)
                best = std::max(best, scoreMyScale(cleaned, content, bgr, mask,
                                                   kMyL2Refine * (1.0 + kMyL2RefineStep * i)));
        }
    }
    VisionProfile::myL2 += nsSince(t0);
    return best;
}

constexpr int kMyTopL2 = 24; // 我方 L2 候选：L1 top-24 模板

// ---------------------------------------------------------------------------
// 槽位并行装配（recognize 的编排单元）。
//
// 每槽：L1 按模板区间分成 nBlocks 块提交 → 最后一个完成的 L1 块在其任务线程上
// 聚合全体 L1 分并构建 L2 候选（enemy：按文件夹去重 top-12，旧 matchSlot 语义；
// my：模板级 top-24）→ 逐候选提交 L2 → 最后一个完成的 L2 任务在其任务线程上
// 按文件夹 max 合并 → rankByBase 判定，结果写 j.result（主线程 waitAll 后读取，
// 阶段边界均有原子计数 RMW + 池锁的 happens-before 传递，无数据竞争）。
// 与旧串行版逐位一致：每模板/候选的计算序列完全相同，仅多线程交错执行。
// ---------------------------------------------------------------------------
struct SlotWork
{
    cv::Mat l1Img;          // L1 输入图（enemy: quarter 0.25×；my: 0.5×）
    cv::Mat l1Gray;
    cv::Mat l2Img;          // L2 输入图（enemy: crop；my: cleaned 原尺度）
    cv::Mat content;        // my 专用内容掩码（原尺度，enemy: 空）
    cv::Mat contentQ;       // my 内容掩码 quarter（0.5×，供 L1 用）
    std::vector<double> l1; // 每模板 L1 分（块函数按下标写，独占无争）
    std::vector<int> l1Tier; // 每模板 L1 argmax 档（仅槽位 0 探测用）
    std::vector<int> pick;  // L2 候选模板下标（末 L1 线程构建）
    std::vector<double> l2; // 每候选 L2 分（每任务独占下标）
    std::atomic<int> l1Left{0};
    std::atomic<int> l2Left{0};
    std::pair<QString, double> result{QString(), 0.0}; // 本槽判定结果
};

template <typename L1Fn, typename L2Fn>
void runSlot(TaskPool& pool, SlotWork& j, const std::vector<SpriteTpl>& tpls,
             const QHash<QString, QString>& baseMap, double accept, double margin,
             int nBlocks, int maxPicks, bool dedupFolder, bool l1Precomputed,
             L1Fn l1Fn, L2Fn l2Fn, std::vector<std::pair<QString, double>>* dbg)
{
    const int n = static_cast<int>(j.l1.size());
    if (n == 0 || j.l1Img.empty() || j.l2Img.empty()) {
        j.result = {QString(), 0.0};
        return;
    }

    // ---- L1 → L2 转交流程（末 L1 块任务 / 预计算路径共用）----
    // 注意捕获方式：任务在 runSlot 返回后才执行，值参数（accept/margin/l2Fn 等）
    // 必须在定义处按值捕获；引用只许指向 recognize 作用域内的长命对象
    // （j/pool/tpls/baseMap/dbg）。
    auto finishL1 = [&j, &pool, &tpls, &baseMap, accept, margin, maxPicks, dedupFolder,
                     l2Fn, dbg] {
        const int n = static_cast<int>(j.l1.size());
        // L2 only consumes a small candidate prefix. Keep the old deterministic
        // ordering while avoiding a full sort of every template index.
        const auto better = [&j](int a, int b) {
            if (j.l1[a] != j.l1[b])
                return j.l1[a] > j.l1[b];
            return a < b;
        };
        std::vector<int> order;
        order.reserve(static_cast<size_t>(std::min(maxPicks, n)));
        const auto insertTop = [&order, maxPicks, &better](int index) {
            const auto pos = std::lower_bound(order.begin(), order.end(), index,
                                              [&better](int a, int b) { return better(a, b); });
            if (pos == order.end() && static_cast<int>(order.size()) >= maxPicks)
                return;
            order.insert(pos, index);
            if (static_cast<int>(order.size()) > maxPicks)
                order.pop_back();
        };
        if (dedupFolder) {
            // First retain the best L1 template for each folder. This is
            // equivalent to sorting all templates and skipping duplicate folders.
            QHash<QString, int> bestByFolder;
            for (int i = 0; i < n; ++i) {
                if (j.l1[i] < 0.0)
                    continue;
                const auto it = bestByFolder.constFind(tpls[i].folderId);
                if (it == bestByFolder.constEnd() || better(i, it->second))
                    bestByFolder.insert(tpls[i].folderId, i);
            }
            for (auto it = bestByFolder.cbegin(); it != bestByFolder.cend(); ++it)
                insertTop(it->second);
        } else {
            // My-side matching keeps template-level top-k candidates.
            for (int i = 0; i < n; ++i) {
                if (j.l1[i] > 0.0)
                    insertTop(i);
            }
        }
        const QString traceId = qEnvironmentVariable("POKEC_VISION_TRACE_ID");
        if (!traceId.isEmpty() && !dedupFolder) {
            for (int i = 0; i < n; ++i) {
                if (tpls[i].folderId != traceId) continue;
                int rank = 1;
                for (int q = 0; q < n; ++q) if (better(q, i)) ++rank;
                fprintf(stderr, "[VisionTrace] %s shiny=%d L1=%.4f rank=%d L2=%.4f\n",
                    traceId.constData(), tpls[i].shiny, j.l1[i], rank, l2Fn(tpls[i]));
            }
        }
        j.pick = std::move(order);
        if (j.pick.empty()) {
            j.result = {QString(), 0.0};
            return;
        }
        j.l2.assign(j.pick.size(), -1.0);
        j.l2Left.store(static_cast<int>(j.pick.size()));
        for (int k = 0; k < static_cast<int>(j.pick.size()); ++k) {
            pool.submit([&j, &pool, &tpls, &baseMap, accept, margin, k, l2Fn, dbg] {
                const SpriteTpl& t = tpls[j.pick[k]];
                j.l2[k] = l2Fn(t);
                if (j.l2Left.fetch_sub(1) != 1)
                    return;
                // ---- 本槽最后一个 L2 任务：按文件夹取 max 合并后判定 ----
                std::map<QString, double> bestByFolder;
                for (int q = 0; q < static_cast<int>(j.pick.size()); ++q) {
                    const QString& folderId = tpls[j.pick[q]].folderId;
                    auto it = bestByFolder.find(folderId);
                    if (it == bestByFolder.end())
                        bestByFolder.emplace(folderId, j.l2[q]);
                    else
                        it->second = std::max(it->second, j.l2[q]);
                }
                j.result = bestByFolder.empty()
                               ? std::pair<QString, double>{QString(), 0.0}
                               : rankByBase(bestByFolder, baseMap, accept, margin, dbg);
            });
        }
    };

    if (l1Precomputed) {
        // 探测槽（方案A 槽位 0）：L1 已由 l1BlockEnemyProbe 填好，直接转交 L2
        finishL1();
        return;
    }
    const int bs = (n + nBlocks - 1) / nBlocks;
    const int nb = (n + bs - 1) / bs;
    j.l1Left.store(nb);
    for (int b = 0; b < nb; ++b) {
        const int begin = b * bs;
        const int end = std::min(n, begin + bs);
        pool.submit([&j, &pool, &tpls, &baseMap, accept, margin, maxPicks, dedupFolder,
                     l1Fn, l2Fn, begin, end, dbg, finishL1] {
            l1Fn(begin, end);
            if (j.l1Left.fetch_sub(1) != 1)
                return;
            finishL1();
        });
    }
}

} // namespace

TeamResult VisionEngine::recognize(const cv::Mat& frameBgr, TeamDebug* debug,
                                   const TeamResult* prev, const RecogSkip* skip,
                                   bool enemyOnly) const
{
    TeamResult out;
    // 持有 shared_ptr 副本：识别期间图库热重载也不会悬空
    std::shared_ptr<const SpriteDb> db = spriteDb_;
    if (frameBgr.empty() || !db || db->templates().empty()) {
        out.valid = false;
        out.myValid = false;
        return out;
    }

    // 模式判别（Trigger 出现后的独立一步）：与槽位识别共用同一帧，开销 ~2ms。
    // 提前算好，任何提前返回的分支也带着模式信息。
    {
        const BattleModeResult mr = detectBattleMode(frameBgr);
        out.mode = mr.mode;
        out.modeScore = mr.score;
        out.modeMargin = mr.margin;
    }

    const std::vector<SpriteTpl>& tpls = db->templates();
    TaskPool& pool = globalPool();
    const auto tPrep0 = Clock::now();

    // 12 个槽位（对方 6 + 我方 6）的装配状态；L1 块/L2 候选任务全部进同一池。
    // L1 分块数：按 pool 规模取 32（每块约 23 个模板，块小而多便于负载均衡）。
    constexpr int kL1Blocks = 16;
    std::array<SlotWork, 6> enemyJob, myJob;

    // ---- 对方槽位：准备裁剪/quarter 图与 L1 数组 ----
    for (int i = 0; i < roi_.slotCount; ++i) {
        cv::Rect slot = slotRect(frameBgr.size(), i); // 每个槽位独立实测 ROI
        // 精灵位于槽位左侧约 2/3，右侧为等级/文字 UI（与模板产生稳定误匹配），
        // 匹配区域限定到左侧子区域
        slot.width = std::max(1, cvRound(slot.width * roi_.slotMatchXFraction));
        // 卡片槽：匹配窗口外扩，避免高立绘被 127×114 的语义 ROI 裁掉一截
        if (roi_.cardSlots && roi_.cardMatchPadding > 0) {
            const int p = roi_.cardMatchPadding;
            slot.x -= p;
            slot.y -= p;
            slot.width += 2 * p;
            slot.height += 2 * p;
            slot &= cv::Rect(0, 0, frameBgr.cols, frameBgr.rows);
        }
        SlotWork& j = enemyJob[i];
        j.l2Img = frameBgr(slot).clone(); // 拷贝：任务期间帧缓冲可能被采集线程复用
        cv::resize(j.l2Img, j.l1Img, {}, 0.25, 0.25, cv::INTER_AREA);
        j.l1.assign(static_cast<int>(tpls.size()), 0.0);
        j.l1Tier.assign(static_cast<int>(tpls.size()), 1);
    }

    // ---- 方案A：帧内尺度探测（槽位 0 三档全库 → 全局尺度档）----
    // 同一帧六槽渲染尺度一致（镜头缩放全局生效）：槽位 0 全库三档 L1，按每
    // 模板 argmax 档投票出本帧全局尺度档；槽位 0 的 L1 结果随即复用于槽位 0
    // （probe 即其 L1），其余 5 槽只跑该档（3 档 → 1 档，L1 主耗时约降 2/3）。
    // 探测无信号（低分/投票不明显）时回退三档，与旧行为逐位一致。
    const auto tProbe = Clock::now();
    const bool cardSlots = roi_.cardSlots;
    int tierForAll = -1; // -1 = 三档回退
    // 卡片槽位（2688 实机）渲染尺度固定，不需要帧内尺度探测：所有槽位统一走
    // 预存的 0.94× 粗筛档 + 卡片 L2 尺度带。
    bool needEnemyProbe = !cardSlots;
    if (prev && skip) {
        const int cw = frameBgr.cols;
        const int ch = frameBgr.rows;
        if (enemyTierCacheW_.load(std::memory_order_relaxed) == cw &&
            enemyTierCacheH_.load(std::memory_order_relaxed) == ch) {
            // 相机缩放在同一分辨率下对整帧一致；即使只有部分槽位变化，也可复用尺度档。
            tierForAll = enemyTierCache_.load(std::memory_order_relaxed);
            needEnemyProbe = false;
        }
    }
    if (needEnemyProbe) {
        SlotWork& j0 = enemyJob[0];
        const int n = static_cast<int>(tpls.size());
        const int bs = (n + kL1Blocks - 1) / kL1Blocks;
        for (int b = 0; b * bs < n; ++b) {
            const int begin = b * bs;
            const int end = std::min(n, begin + bs);
            pool.submit([&j0, &tpls, begin, end] {
                l1BlockEnemyProbe(j0.l1Img, tpls, begin, end, j0.l1.data(), j0.l1Tier.data());
            });
        }
        pool.waitAll();

        std::vector<std::pair<double, int>> top; // (score, tier)
        top.reserve(n);
        for (int i = 0; i < n; ++i)
            top.emplace_back(j0.l1[i], j0.l1Tier[i]);
        std::sort(top.begin(), top.end(), [](const auto& a, const auto& b) {
            if (a.first != b.first)
                return a.first > b.first;
            return a.second < b.second;
        });
        int cnt[3] = {0, 0, 0};
        double topMin = 0.0, topMax = 0.0;
        const int topK = std::min(10, static_cast<int>(top.size()));
        for (int k = 0; k < topK; ++k) {
            ++cnt[std::clamp(top[k].second, 0, 2)];
            if (k == 0)
                topMax = top[k].first;
            topMin = top[k].first;
        }
        int mode = 0;
        if (cnt[1] > cnt[mode])
            mode = 1;
        if (cnt[2] > cnt[mode])
            mode = 2;
        if (cnt[mode] >= 6 && topMax >= 0.30)
            tierForAll = mode; // 多数档 + 画面确有精灵 → 单档加速；否则三档保全
        if (profDetail())
            fprintf(stderr, "[Vision] scale-tier probe top(%.2f..%.2f) cnt[1.0/0.9/0.8]=%d/%d/%d → %s\n",
                    topMax, topMin, cnt[0], cnt[1], cnt[2],
                    tierForAll < 0 ? "fallback-3tier" : tierForAll == 0 ? "tier-1.0" : tierForAll == 1 ? "tier-0.9" : "tier-0.8");
    }
    if (needEnemyProbe) {
        enemyTierCache_.store(tierForAll, std::memory_order_relaxed);
        enemyTierCacheW_.store(frameBgr.cols, std::memory_order_relaxed);
        enemyTierCacheH_.store(frameBgr.rows, std::memory_order_relaxed);
    }
    VisionProfile::enemyL1 += nsSince(tProbe);

    // ---- 对方槽位装配：槽位 0 复用探测 L1；槽位 1..5 单档（或三档回退）----
    for (int i = 0; i < roi_.slotCount; ++i) {
        SlotWork& j = enemyJob[i];
        if (prev && skip && skip->enemy[i]) {
            out.ids[i] = prev->ids[i];
            out.confidence[i] = prev->confidence[i];
            continue; // 方案C：画面未变且上次已识别成功 → 沿用，不再重算
        }
        if (cardSlots) {
            // 2688 卡片槽：固定 0.88× 粗筛 + 卡片尺度带精匹配
            runSlot(pool, j, tpls, formBaseIds_, roi_.acceptThreshold, roi_.minTopMargin,
                    kL1Blocks, kEnemyTopL2, /*dedupFolder=*/true, /*l1Precomputed=*/false,
                    [&j, &tpls](int b, int e) {
                        l1BlockCard(j.l1Img, tpls, b, e, j.l1.data());
                    },
                    [&j, this](const SpriteTpl& t) { return l2OneCard(j.l2Img, t, roi_); },
                    debug ? &debug->enemy[i] : nullptr);
        }
        else {
            runSlot(pool, j, tpls, formBaseIds_, roi_.acceptThreshold, roi_.minTopMargin,
                    kL1Blocks, kEnemyTopL2, /*dedupFolder=*/true, /*l1Precomputed=*/i == 0 && needEnemyProbe,
                    [&j, &tpls, tierForAll](int b, int e) {
                        if (tierForAll >= 0)
                            l1BlockEnemyTier(j.l1Img, tpls, b, e, tierForAll, j.l1.data());
                        else
                            l1BlockEnemy(j.l1Img, tpls, b, e, j.l1.data());
                    },
                    [&j](const SpriteTpl& t) { return l2OneEnemy(j.l2Img, t); },
                    debug ? &debug->enemy[i] : nullptr);
        }
    }
    if (!enemyOnly) {
    for (int i = 0; i < roi_.slotCount; ++i) {
        SlotWork& j = myJob[i];
        if (prev && skip && skip->my[i]) {
            out.myIds[i] = prev->myIds[i];
            out.myConfidence[i] = prev->myConfidence[i];
            continue; // 方案C：画面未变且上次已识别成功 → 沿用，不再重算
        }
        if (roi_.mySlotsDirect) {
            // 2688 卡片槽：我方与对方同管线，直接整格识别（不做白线 inpaint /
            // 内容掩码 / 0.84× 尺度带）。
            cv::Rect slot = mySlotRect(frameBgr.size(), i);
            slot.width = std::max(1, cvRound(slot.width * roi_.slotMatchXFraction));
            if (roi_.cardMatchPadding > 0) {
                const int p = roi_.cardMatchPadding;
                slot.x -= p;
                slot.y -= p;
                slot.width += 2 * p;
                slot.height += 2 * p;
                slot &= cv::Rect(0, 0, frameBgr.cols, frameBgr.rows);
            }
            j.l2Img = frameBgr(slot).clone();
            cv::resize(j.l2Img, j.l1Img, {}, 0.25, 0.25, cv::INTER_AREA);
            j.l1.assign(static_cast<int>(tpls.size()), 0.0);
            runSlot(pool, j, tpls, formBaseIds_, roi_.acceptThreshold, roi_.minTopMargin,
                    kL1Blocks, kEnemyTopL2, /*dedupFolder=*/true, /*l1Precomputed=*/false,
                    [&j, &tpls](int b, int e) {
                        l1BlockCard(j.l1Img, tpls, b, e, j.l1.data());
                    },
                    [&j, this](const SpriteTpl& t) { return l2OneCard(j.l2Img, t, roi_); },
                    debug ? &debug->my[i] : nullptr);
            continue;
        }
        const cv::Rect slot = mySlotRect(frameBgr.size(), i); // 我方槽位（整格匹配）
        prepMyCell(frameBgr(slot), j.l2Img, j.content); // inpaint 白线 + 内容掩码
        cv::resize(j.l2Img, j.l1Img, {}, 0.5, 0.5, cv::INTER_AREA);
        cv::Mat l1Gray;
        cv::cvtColor(j.l1Img, l1Gray, cv::COLOR_BGR2GRAY);
        cv::resize(j.content, j.contentQ, {}, 0.5, 0.5, cv::INTER_NEAREST);
        j.l1.assign(static_cast<int>(tpls.size()), 0.0);
        runSlot(pool, j, tpls, formBaseIds_, roi_.acceptThreshold, roi_.minTopMargin,
                kL1Blocks, kMyTopL2, /*dedupFolder=*/false, /*l1Precomputed=*/false,
                [&j, &tpls, l1Gray](int b, int e) {
                    l1BlockMy(l1Gray, j.l1Img, j.contentQ, tpls, b, e, j.l1.data());
                },
                [&j](const SpriteTpl& t) { return l2OneMy(j.l2Img, j.content, t); },
                debug ? &debug->my[i] : nullptr);
    }
    }
    VisionProfile::myPrep += nsSince(tPrep0);

    // 等全部任务排空（含 L1 末块转交的 L2 任务），然后读取各槽判定结果
    // （复用槽不跑任务、job.result 恒为空——跳过分支已把 prev 写入 out，跳过）
    pool.waitAll();
    // 回读与跳过必须分两个循环：enemy[i] 被跳时不能连带跳过同下标 my[i] 的
    // 重算结果（enemy/my 独立；一个 continue 只许作用在自己的集合上）。
    for (int i = 0; i < roi_.slotCount; ++i) {
        if (prev && skip && skip->enemy[i])
            continue;
        out.ids[i] = enemyJob[i].result.first;
        out.confidence[i] = enemyJob[i].result.second;
    }
    if (!enemyOnly) {
        for (int i = 0; i < roi_.slotCount; ++i) {
            if (prev && skip && skip->my[i])
                continue;
            out.myIds[i] = myJob[i].result.first;
            out.myConfidence[i] = myJob[i].result.second;
        }
    }
    out.valid = true;
    out.myValid = !enemyOnly;
    VisionProfile::dump();
    return out;
}






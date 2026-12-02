#pragma once

#include "vision/sprite_db.h"
#include "qt_compat.h"

#include <atomic>
#include <array>
#include <memory>
#include <utility>
#include <vector>

#include <opencv2/core.hpp>

// ============================================================================
// 视觉引擎：Trigger 检测 + 对方/我方 各 6 只宝可梦识别
//
// 坐标使用归一化值（相对所属方案的参考分辨率），运行时按实际帧尺寸换算。
// 目前有 1920×1080（默认 RoiConfig）与 2688×1216（make2688RoiConfig）两套
// 方案，由 JNI 层按帧尺寸选择；2688 方案使用卡片式槽位与独立 JPG 模板。
//
// 语义约定（两套方案一致）：左列 = 我方队伍，右列 = 对方队伍。
//
// Trigger 检测（每帧、低开销）：
//   1. 颜色门控快速否决（触发图以深藏青色为主 + 少量亮色文字，特征明显）；
//   2. 多尺度模板匹配确认（半分辨率级联，命中率高时升全分辨率复核）；
//   3. 迟滞去抖：连续 2 帧命中才算出现，连续 3 帧未命中才算消失。
//   模板可以有多张（双打「请选出4只」Trigger.png + 单打「请选出3只」
//   Trigger2.png）：任一模板命中即视为 Trigger 出现。这两张只是"画面出现了"
//   的检测器，**不表示对战模式**（两张都会在单打/双打画面上命中）。
//
// 模式判别（Trigger 出现后单独一步，detectBattleMode）：
//   另有一套小模板专门认模式 —— 顶部战斗信息条里「单打对战 / 双打对战」的那个字
//   （ModeSingle.png = 「单」，ModeDouble.png = 「双」，均为 38×43）。
//   两者自身分 0.996~1.000、交叉分 0.726~0.735，取分高者即模式，领先量不足
//   或都不过阈值则判为 Unknown（宁可不报，不谎报）。
//
// 队伍识别（Trigger 出现后、按需执行，级联模板匹配）：
//   全量 quarter 多尺度掩码匹配（1.0/0.9/0.8 档模板预存，按文件夹去重取
//   top-12）→ 全分辨率多尺度掩码精匹配（1.0/0.9/0.81），六个槽位并行执行。
//   掩码 = 模板 alpha 内容像素，只对精灵内容做相关（暗色精灵在暗背景下
//   分数显著提升）。
//   槽位匹配区域限定在左侧 slotMatchXFraction（精灵区），结果按
//   acceptThreshold + top1/top2 边距（minTopMargin）判定，边距不足
//   或分数不足一律输出“未识别”，避免误报。
//   形态归一（setFormBaseIds）：属性、种族值、特性均相同或数据库没有独立
//   资料的尾缀形态视为本体；任一资料不同则保留独立 ID。Mega 模板不加载。
//   阈值与边距在归一分组间判定，同组形态分数接近不再误判为不确定。
//   同一帧同时识别对方队伍（右侧 slotRois）与我方队伍（左侧 mySlotRois）。
//   1920 方案的我方是 110×110 小方格，用独立的 matchMySlot 专用管线——白线
//   inpaint/内容交集掩码，尺寸为模板的 0.84×；对方管线完全不动。
//   2688 方案两侧都是完整卡片立绘（cardSlots=true），我方也直接走卡片管线
//   （mySlotsDirect=true），不需要二次切割/白线修复。
// ============================================================================

// 单个槽位的归一化 ROI（相对所属方案的参考分辨率）
struct SlotRoi
{
    double x0 = 0.0;
    double y0 = 0.0;
    double x1 = 0.0;
    double y1 = 0.0;
};

// 归一化 ROI 配置（相对所属方案的参考分辨率）
// 运行时按实际帧尺寸等比换算（normRect），任意分辨率/窗口大小下 ROI 跟随缩放。
//
// 目前有两套方案（由 make2688RoiConfig 与默认值区分）：
//   1920×1080：原有方案，trigger/精灵/我方专用管线全部保持原标定值；
//   2688×1216：实机截图方案（卡片式槽位，左右两侧均为完整立绘）。
// 帧尺寸与方案不匹配时由 JNI 层决定是否缩放回 1920 参考系（见 jni_bridge.cpp）。
struct RoiConfig
{
    // Trigger 出现区域（模板 388×159，整图扫描实测位于 (646,169)-(1034,328)，
    // ROI 取该范围四周各留约 16px 余量）。
    // 双打（Trigger.png「请选出4只」）与单打（Trigger2.png「请选出3只」）的触发
    // 面板在画面中的位置完全一致，共用同一 ROI。这两个模板只负责"是否有队伍
    // 选择画面"，不区分模式。
    double triggerX0 = 630.0 / 1920.0;
    double triggerY0 = 153.0 / 1080.0;
    double triggerX1 = 1050.0 / 1920.0;
    double triggerY1 = 345.0 / 1080.0;

    // 模式判别区域：顶部战斗信息条里「单打对战 / 双打对战」的那个字。
    // 1920×1080 实测该字位于 (979,20)-(1017,63)，38×43；模式模板即按该矩形裁剪，
    // 这里四周各留 4px 余量，给不同分辨率下的取整/轻微漂移一点平移容差
    // （代价只是匹配位置从 1 个变成 9×9 个，仍然微秒级）。
    double modeX0 = 975.0 / 1920.0;
    double modeY0 = 16.0 / 1080.0;
    double modeX1 = 1021.0 / 1920.0;
    double modeY1 = 67.0 / 1080.0;

    // 模式模板接受阈值（自身分实测 0.996~1.000，另一模式的字只有 0.726~0.735，
    // 0.80 留出充足余量）与两模板的最小分差
    double modeAcceptThreshold = 0.80;
    double modeMinMargin = 0.05;

    // 六个槽位的独立 ROI（用户实测，1920×1080 下每格约 324×135；
    // 槽位间有小范围重叠/错位，因此不复用等分方案）
    // 注意：不能命名为 slots——Qt 的 slots 是空宏，会被预处理器吞掉。
    std::array<SlotRoi, 6> slotRois = {{
        {1544.0 / 1920.0, 143.0 / 1080.0, 1868.0 / 1920.0, 278.0 / 1080.0},
        {1544.0 / 1920.0, 269.0 / 1080.0, 1868.0 / 1920.0, 404.0 / 1080.0},
        {1544.0 / 1920.0, 393.0 / 1080.0, 1868.0 / 1920.0, 528.0 / 1080.0},
        {1544.0 / 1920.0, 521.0 / 1080.0, 1868.0 / 1920.0, 656.0 / 1080.0},
        {1544.0 / 1920.0, 648.0 / 1080.0, 1868.0 / 1920.0, 783.0 / 1080.0},
        {1547.0 / 1920.0, 773.0 / 1080.0, 1871.0 / 1920.0, 908.0 / 1080.0},
    }};

    // 我方队伍的六个槽位 ROI，与 Windows 版完全一致（1920×1080 基准：
    // 左上角 x=493，y 依次为 164/283/410/536/663/788，均为 110×110）。
    // Android 的截图/实时帧都会先归一到 1920×1080，因此直接复用 Windows
    // 标定值；不要再按某张真机截图单独偏移，否则双打测试 PNG 会错位。
    std::array<SlotRoi, 6> mySlotRois = {{
        {493.0 / 1920.0, 164.0 / 1080.0, 603.0 / 1920.0, 274.0 / 1080.0},
        {493.0 / 1920.0, 283.0 / 1080.0, 603.0 / 1920.0, 393.0 / 1080.0},
        {493.0 / 1920.0, 410.0 / 1080.0, 603.0 / 1920.0, 520.0 / 1080.0},
        {493.0 / 1920.0, 536.0 / 1080.0, 603.0 / 1920.0, 646.0 / 1080.0},
        {493.0 / 1920.0, 663.0 / 1080.0, 603.0 / 1920.0, 773.0 / 1080.0},
        {493.0 / 1920.0, 788.0 / 1080.0, 603.0 / 1920.0, 898.0 / 1080.0},
    }};
    int slotCount = 6;

    // 槽位内实际参与匹配的水平范围比例（用户确认精灵位于槽位左侧约 2/3，
    // 右侧为等级/文字等 UI 元素，会与模板产生稳定误匹配，予以排除）
    double slotMatchXFraction = 2.0 / 3.0;

    // Trigger 模板匹配阈值（全分辨率复核用；半分辨率门限 0.55）
    // 游戏内元素约为原图 0.45 倍缩放，匹配分数在 0.6~0.8 区间，
    // 配合颜色门控 + 连续多帧确认，0.62 可兼顾检出率与误报率。
    double triggerThreshold = 0.62;
    // 槽位识别接受阈值（低于该值视为未识别；错配分数集中在 0.55~0.65，
    // 上调至 0.62 压掉大部分误报）
    double acceptThreshold = 0.62;
    // top1 与 top2 分数边距低于该值时视为“不确定”，输出未识别而非硬报
    // （实测错配时 top1/top2 常仅差 0.01~0.03，真值通常领先 0.05 以上）
    double minTopMargin = 0.05;
    // 触发区域外扩比例（坐标已实测精确，0 = 搜索窗口与 ROI 完全一致；
    // 若窗口缩放后元素位置有漂移，可调回小值如 0.10 增加容差）
    double triggerMargin = 0.0;

    // Trigger / 模式模板匹配的尺度搜索带（相对期望渲染尺度）。
    // ROI 是归一化的、随帧宽等比缩放，因此元素相对模板的渲染尺度
    // ≈ frame.width / referenceWidth（参考分辨率下恒为 1.0）。只在期望尺度
    // ±该比例内搜索即可，不必像精灵匹配那样从 1.0 一路扫到 0.30。
    // 参考分辨率不是 16:9 时才需要放大该值。
    double triggerScaleBand = 0.12;

    // 模板尺度参考宽度：1920 方案 = 1920，2688 方案 = 2688。
    // trigger/mode 模板是按各自方案的参考分辨率裁的，不能一律按 1920 换算。
    double referenceWidth = 1920.0;

    // true = 槽位画面是“完整卡片立绘”（2688 实机），对方/我方都直接整格匹配；
    // false = 1920 方案（对方 2/3 裁切 + 我方 110×110 小方格专用管线）。
    // 为 true 时 slotMatchXFraction 仍生效（2688 方案设为 1.0）。
    bool cardSlots = false;

    // true = 我方槽位走“直接识别”管线（与对方相同的卡片匹配），
    // 不做 1920 方案的 inpaint 白线/内容掩码/0.84× 尺度带。
    bool mySlotsDirect = false;

    // 卡片槽匹配窗口外扩像素（仅 cardSlots=true 生效）。2688 的 127×114 ROI 是
    // 紧贴立绘的语义框；高立绘（模板 128 高）在 0.89× 时刚好放得下，实际渲染
    // 约 0.92-0.95×，需要在匹配窗口上下左右各外扩几个像素，否则立绘被 ROI
    // 裁掉一截、分数被压低。ROI 坐标本身（调试/拼接图）不变。
    int cardMatchPadding = 0;

    // 卡片槽 L2 粗扫尺度与细化带（仅 cardSlots=true 生效）。
    std::array<double, 3> cardL2Coarse = {0.88, 0.80, 0.72};
    double cardL2RefineMin = 0.70;
    double cardL2RefineMax = 0.89;
};

// 单个模板条目（含半分辨率副本与显示名），Trigger 检测与模式判别共用
struct TplEntry
{
    cv::Mat bgr;   // 原分辨率模板（BGR）
    cv::Mat half;  // 0.5× 副本（半分辨率级联用）
    QString name;  // 显示名（如「双打」/「单打」），供日志与 UI 标注
};

// 对战模式（enum + 显示名）在 data/battle_mode.h，数据层与视觉层共用
#include "data/battle_mode.h"

// 模式模板文件名 → 对战模式显示名。ModeDouble(.png/.jpg) = 双打（「双」字），
// ModeSingle(.png/.jpg) = 单打（「单」字）；其他文件名原样返回。
// 按前 10 个字符比较，兼容 2688 方案的 JPG 模板。
inline QString modeTemplateDisplayName(const QString& fileName)
{
    if (fileName.left(10).compare(QStringLiteral("ModeSingle"), Qt::CaseInsensitive) == 0)
        return QStringLiteral("单打");
    if (fileName.left(10).compare(QStringLiteral("ModeDouble"), Qt::CaseInsensitive) == 0)
        return QStringLiteral("双打");
    return fileName;
}

// 模式判别的结果（detectBattleMode 返回）
struct BattleModeResult
{
    BattleMode mode = BattleMode::Unknown;
    double score = 0.0;   // 胜出模板的匹配分
    double margin = 0.0;  // 与另一个模式模板的分差
    QString winner;       // 胜出模板的显示名（未判定时为空）
};

struct TeamResult
{
    std::array<QString, 6> ids{};        // 对方队伍：Champions_Sprite 索引 ID；空串 = 未识别
    std::array<double, 6> confidence{};  // 对方对应匹配分数
    std::array<QString, 6> myIds{};      // 我方队伍（同一帧同时识别）
    std::array<double, 6> myConfidence{};  // 我方对应匹配分数
    // 对战模式（Trigger 出现后由 detectBattleMode 单独判定）；
    // modeScore/modeMargin 为判别依据，供 UI 与自检展示
    BattleMode mode = BattleMode::Unknown;
    double modeScore = 0.0;
    double modeMargin = 0.0;
    bool valid = false;                  // 对方是否完成过一次识别
    bool myValid = false;                // 我方是否完成过一次识别
};
// 诊断出参（--test-vision-eval / 失败存档用）：每槽按文件夹合并后的 top 候选，
// 分数降序（≤10 项）。recognize() 传入非空指针才填充；生产调用（UI/采集线程）
// 传默认空，零额外开销。
struct TeamDebug
{
    std::array<std::vector<std::pair<QString, double>>, 6> enemy;
    std::array<std::vector<std::pair<QString, double>>, 6> my;
};

// 槽位跳过表（方案C：重试时逐槽复用）：skip[i] = true 表示该槽位画面未变且
// 上次已识别成功，recognize() 直接沿用 prev 的结果、不再重算该槽（其余槽位
// 照常 L1/L2）。首次识别（无 prev 参照）不传 skip。
struct RecogSkip
{
    std::array<bool, 6> enemy{};
    std::array<bool, 6> my{};
};

class VisionEngine
{
public:
    VisionEngine() = default;

    // 清空已有模板并设置唯一的 Trigger 模板（BGR）。必须在 checkTrigger 前调用。
    bool setTriggerTemplate(const cv::Mat& bgr, const QString& name = QString());

    // 追加一个 Trigger 模板（BGR）。可多次调用（双打 + 单打各一张），
    // 任一模板命中即视为 Trigger 出现。返回是否成功追加。
    bool addTriggerTemplate(const cv::Mat& bgr, const QString& name = QString());

    // 已加载的模板数量 / 第 index 个模板的显示名
    int triggerTemplateCount() const { return static_cast<int>(triggerTpls_.size()); }
    QString triggerTemplateName(int index) const;

    // 最近一次单帧匹配命中的模板下标（-1 = 未命中/无模板）与显示名。
    // checkTrigger / triggerPresentOnce / triggerScore 之后有效。
    int lastTriggerTemplateIndex() const { return lastTriggerIdx_.load(std::memory_order_relaxed); }
    QString lastTriggerTemplateName() const;

    // ---- 模式模板（单打/双打判别专用，Trigger 出现后单独调用）----
    // 追加一个模式模板（BGR，如 ModeDouble.png / ModeSingle.png）。
    bool addModeTemplate(const cv::Mat& bgr, const QString& name = QString());
    int modeTemplateCount() const { return static_cast<int>(modeTpls_.size()); }
    QString modeTemplateName(int index) const;

    // Trigger 出现后调用：判断当前画面是单打还是双打。
    // 只匹配模式模板所在的窄 ROI（顶部信息条那个字），开销 ~2ms。
    // 胜出模板需同时满足「分数 ≥ modeAcceptThreshold」与
    // 「领先另一模式模板 ≥ modeMinMargin」，否则返回 Unknown（宁可不报）。
    BattleModeResult detectBattleMode(const cv::Mat& frameBgr) const;

    // 模式判别区域在给定帧内的像素矩形（供 UI 预览/自检）
    cv::Rect modeRect(const cv::Size& frameSize) const;

    // 设置精灵图库（识别所需）。未设置时 recognize 返回无效结果。
    // 使用 shared_ptr 支持运行中原子替换（更新数据后热重载，无需停止采集）。
    void setSpriteDb(std::shared_ptr<const SpriteDb> db)
    {
        spriteDb_ = std::move(db);
        // The cached enemy L1 scale tier is derived from the active template
        // database. Invalidate it when hot-reloading sprites so the next frame
        // probes the new templates instead of reusing an incompatible tier.
        enemyTierCache_.store(-1, std::memory_order_relaxed);
        enemyTierCacheW_.store(0, std::memory_order_relaxed);
        enemyTierCacheH_.store(0, std::memory_order_relaxed);
    }

    // 设置形态→本体映射（PokeDex::baseIdMap() 的结果）：属性、六维种族值、
    // 特性集合均同本体的形态视为本体；数据库无独立条目的尾缀形态也按数字
    // 图鉴 ID 归一本体。任一资料不同的形态（地区形态、鬃岩狼人各形态等）以
    // 自身为判定基准、按 top1/top2 边距独立判定。≥2 个同组形态分数接近时按
    // 系数提升置信度。Mega 模板应在 SpriteDb 加载时排除。
    void setFormBaseIds(QHash<QString, QString> map) { formBaseIds_ = std::move(map); }

    // 每帧调用：返回 Trigger 当前是否处于“出现”状态（带迟滞去抖）。
    bool checkTrigger(const cv::Mat& frameBgr);

    // 仅传入已裁剪的 Trigger ROI 区域与完整参考帧尺寸（带迟滞去抖），
    // 避免日常轮询对整帧做色彩空间转换和缩放。
    bool checkTriggerRoi(const cv::Mat& triggerCropBgr, const cv::Size& fullFrameSize);

    // 一次性 Trigger 判断（颜色门控 + 级联模板匹配，无迟滞）。
    // 用于手动加载的单张截图检查。
    bool triggerPresentOnce(const cv::Mat& frameBgr) const;

    // 调试/测试用：返回当前帧 Trigger 匹配分数（0~1，越低越不像）。
    // 多模板时取各模板的最高分。
    double triggerScore(const cv::Mat& frameBgr) const;

    // 调试/测试用：返回各模板在当前帧的匹配分数（下标与模板顺序一致）。
    std::vector<double> triggerScores(const cv::Mat& frameBgr) const;

    // Trigger 出现后调用：同时识别对方与我方各 6 只宝可梦（建议在工作线程执行）。
    // 同时做一次模式判别，结果就地写入 TeamResult::mode/modeScore/modeMargin。
    // debug 非空时额外返回各槽位 top 候选（诊断/回归用）。
    // skip 非空时跳过其标记的槽位（不重算，直接沿用 prev 的 id/置信度）；
    // prev 必须与 skip 同时提供并指向上次识别结果（重试复用，方案C）。
    // enemyOnly = true 时只识别对方 6 槽，跳过左侧我方管线（省 CPU 的降级路径；
    // 安卓实时/截图识别默认传 false，同时识别双方以支持面板切换队伍）。
    TeamResult recognize(const cv::Mat& frameBgr, TeamDebug* debug = nullptr,
                         const TeamResult* prev = nullptr, const RecogSkip* skip = nullptr,
                         bool enemyOnly = false) const;

    const RoiConfig& roi() const { return roi_; }
    RoiConfig& roi() { return roi_; }

    // 第 index 个槽位在给定帧内的像素矩形（识别与 UI 预览共用）
    cv::Rect slotRect(const cv::Size& frameSize, int index) const;
    // 我方第 index 个槽位在给定帧内的像素矩形
    cv::Rect mySlotRect(const cv::Size& frameSize, int index) const;
    // 六个槽位 ROI 的纵向拼接图（槽位间留分隔线，供 UI 核对），scale 为缩放比例
    cv::Mat slotStrip(const cv::Mat& frameBgr, double scale = 1.0) const;
    // 我方六槽位 ROI 的纵向拼接图（供 UI 核对）
    cv::Mat mySlotStrip(const cv::Mat& frameBgr, double scale = 1.0) const;
    // Trigger 搜索区域在给定帧内的像素矩形（供 UI 预览）
    cv::Rect triggerRect(const cv::Size& frameSize) const;

private:
    // 单帧 Trigger 匹配（颜色门控 + 半分辨率级联 + 全分辨率复核），无迟滞。
    // 返回命中的模板下标（取全分辨率分数最高者），-1 = 未命中。
    int triggerMatchIndexRoi(const cv::Mat& triggerCropBgr, const cv::Size& fullFrameSize) const;
    int triggerMatchIndex(const cv::Mat& frameBgr) const;
    bool triggerMatchOnce(const cv::Mat& frameBgr) const;
    bool updateTriggerHysteresis(bool hit);

    bool triggerActive_ = false;
    int triggerHits_ = 0;   // 连续命中计数（>0 表示处于出现状态）
    int triggerMisses_ = 0; // 连续未命中计数

    // Trigger 模板集合（Trigger.png + Trigger2.png；任一命中即算出现）
    std::vector<TplEntry> triggerTpls_;
    // 最近一次单帧匹配命中的模板下标（checkTrigger 内更新，UI 线程读取）
    mutable std::atomic<int> lastTriggerIdx_{-1};

    // 模式模板集合（ModeDouble.png + ModeSingle.png，只用于 detectBattleMode）
    std::vector<TplEntry> modeTpls_;

    mutable std::atomic<int> enemyTierCache_{-1};
    mutable std::atomic<int> enemyTierCacheW_{0};
    mutable std::atomic<int> enemyTierCacheH_{0};

    std::shared_ptr<const SpriteDb> spriteDb_;

    // 索引 ID → 本体 ID（同物种形态归一；见 setFormBaseIds）
    QHash<QString, QString> formBaseIds_;

    RoiConfig roi_;
};

// 从数据目录批量加载 Trigger 模板（检测用）：Trigger.png + Trigger2.png。
// 返回成功加载的模板数；loadedFiles 非空时按加载顺序追加文件名。
// 两张都缺 → 返回 0，Trigger 检测不可用（调用方应据此提示用户）。
int loadTriggerTemplates(VisionEngine& engine, const QString& dataDir,
                         QStringList* loadedFiles = nullptr);

// 从数据目录批量加载模式模板（判别用）：ModeDouble.png + ModeSingle.png。
// 返回成功加载的模板数；两张都缺 → 返回 0，模式判别不可用（会一直报"未判定"）。
int loadModeTemplates(VisionEngine& engine, const QString& dataDir,
                      QStringList* loadedFiles = nullptr);

// 指定文件名版本的加载器（供 2688×1216 方案使用 JPG 模板）。
//   Trigger1.jpg / Trigger2.jpg → 触发检测
//   ModeDouble.jpg / ModeSingle.jpg → 模式判别
// 文件名不存在或读取失败时跳过，返回成功加载数。
int loadTriggerTemplateFiles(VisionEngine& engine, const QString& dataDir,
                             const QStringList& fileNames,
                             QStringList* loadedFiles = nullptr);
int loadModeTemplateFiles(VisionEngine& engine, const QString& dataDir,
                          const QStringList& fileNames,
                          QStringList* loadedFiles = nullptr);

// 2688×1216 实机方案：原生像素 ROI 换算成归一化值。
//   我方（左列卡片 x=813）：y=181/320/462/607/749/890，127×114
//   对方（右列卡片 x=2081）：y=182/327/468/604/752/886，127×114
//   Trigger（请选出 N 只）：(1031,222) 400×141（单/双打共用）
//   模式判别（单/双字）：(1366,26) 44×44
// 两侧槽位都是完整立绘，我方不再做 1920 的二次切割/专用管线。
RoiConfig make2688RoiConfig();

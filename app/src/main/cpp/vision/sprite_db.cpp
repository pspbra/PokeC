#include "vision/sprite_db.h"

#include "vision/image_io.h"

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>

namespace {

// 目录名规则：4 位以上数字 + 可选字母后缀（0003、0003M、0026A、0869LC ...）
const QRegularExpression kDirRe(QStringLiteral("^\\d{4,}[A-Za-z]*$"));

// 按 alpha 通道找内容紧凑边界，并留 2px 边距
cv::Rect tightRect(const cv::Mat& bgra)
{
    cv::Mat alpha;
    cv::extractChannel(bgra, alpha, 3); // 注意：bgra.col(3) 是列不是通道
    int minX = bgra.cols, minY = bgra.rows, maxX = -1, maxY = -1;
    for (int y = 0; y < alpha.rows; ++y) {
        const uchar* p = alpha.ptr<uchar>(y);
        for (int x = 0; x < alpha.cols; ++x) {
            if (p[x] > 16) {
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
            }
        }
    }
    if (maxX < 0)
        return {};
    minX = std::max(0, minX - 2);
    minY = std::max(0, minY - 2);
    maxX = std::min(bgra.cols - 1, maxX + 2);
    maxY = std::min(bgra.rows - 1, maxY + 2);
    return cv::Rect(minX, minY, maxX - minX + 1, maxY - minY + 1);
}

bool loadOne(const QString& path, const QString& folderId, bool shiny,
             bool prepareMySide, SpriteTpl& out)
{
    cv::Mat bgra = imreadUnicode(path, cv::IMREAD_UNCHANGED);
    if (bgra.empty() || bgra.channels() != 4)
        return false;
    cv::Rect r = tightRect(bgra);
    if (r.width < 16 || r.height < 16)
        return false;
    cv::Mat bgr;
    cv::cvtColor(bgra(r), bgr, cv::COLOR_BGRA2BGR);
    out.folderId = folderId;
    out.shiny = shiny;
    out.bgr = bgr;
    cv::resize(bgr, out.half, {}, 0.5, 0.5, cv::INTER_AREA);
    cv::resize(bgr, out.quarter, {}, 0.25, 0.25, cv::INTER_AREA);

    // 内容掩码：alpha>16 的像素参与匹配，其余（透明区）不参与。
    // 各分辨率掩码尺寸必须与对应图像完全一致（matchTemplate 掩码要求同尺寸）。
    cv::Mat alpha;
    cv::extractChannel(bgra(r), alpha, 3);
    out.mask = (alpha > 16);
    cv::resize(out.mask, out.halfMask, out.half.size(), 0, 0, cv::INTER_NEAREST);
    cv::resize(out.mask, out.quarterMask, out.quarter.size(), 0, 0, cv::INTER_NEAREST);
    // L2 common coarse scales are pre-generated to avoid repeated resize per slot.
    const int w090 = std::max(8, cvRound(bgr.cols * 0.90));
    const int h090 = std::max(8, cvRound(bgr.rows * 0.90));
    cv::resize(bgr, out.full090, {w090, h090}, 0, 0, cv::INTER_AREA);
    cv::resize(out.mask, out.fullMask090, out.full090.size(), 0, 0, cv::INTER_NEAREST);
    const int w081 = std::max(8, cvRound(bgr.cols * 0.81));
    const int h081 = std::max(8, cvRound(bgr.rows * 0.81));
    cv::resize(bgr, out.full081, {w081, h081}, 0, 0, cv::INTER_AREA);
    cv::resize(out.mask, out.fullMask081, out.full081.size(), 0, 0, cv::INTER_NEAREST);
    if (prepareMySide) {
        auto myTier = [&](double scale, cv::Mat& image, cv::Mat& mask) {
            const int w = std::max(8, cvRound(bgr.cols * scale));
            const int h = std::max(8, cvRound(bgr.rows * scale));
            cv::resize(bgr, image, {w, h}, 0, 0, cv::INTER_AREA);
            cv::resize(out.mask, mask, image.size(), 0, 0, cv::INTER_NEAREST);
        };
        myTier(0.76, out.myL2076, out.myMask076);
        myTier(0.84, out.myL2084, out.myMask084);
        myTier(0.92, out.myL2092, out.myMask092);
    }

    // L1 多尺度档位：quarter 再缩 0.90×/0.80×（含掩码，INTER_NEAREST 对齐尺寸）。
    // 覆盖敌方槽内渲染尺度带 1.0→0.8×，修复"尺度稍偏即被 1.0× 粗筛漏出 top-12"。
    auto quarterTier = [](const cv::Mat& img, const cv::Mat& m, double f, cv::Mat& outI, cv::Mat& outM) {
        const int tw = std::max(8, cvRound(img.cols * f));
        const int th = std::max(8, cvRound(img.rows * f));
        cv::resize(img, outI, {tw, th}, 0, 0, cv::INTER_AREA);
        cv::resize(m, outM, {tw, th}, 0, 0, cv::INTER_NEAREST);
    };
    quarterTier(out.quarter, out.quarterMask, 0.90, out.q090, out.qMask090);
    quarterTier(out.quarter, out.quarterMask, 0.80, out.q080, out.qMask080);
    // 2688×1216 卡片槽：立绘渲染尺度约 0.93×。匹配窗口外扩 6px 后 quarter
    // 图约 35×32，0.94× 档（30×30）放得下，作为主粗筛档；0.88×（28×28）
    // 保留给不外扩的兜底路径。
    quarterTier(out.quarter, out.quarterMask, 0.94, out.qCard, out.qMaskCard);
    quarterTier(out.quarter, out.quarterMask, 0.88, out.q088, out.qMask088);

    if (prepareMySide) {
        // 我方槽位 L1 固定使用原始模板 0.42x（槽位输入为 0.5x 图）。
        // 启动加载时预生成，避免每帧 6 槽 x 全模板重复 resize。
        const int myW = std::max(6, static_cast<int>(std::lround(bgr.cols * 0.42)));
        const int myH = std::max(6, static_cast<int>(std::lround(bgr.rows * 0.42)));
        cv::resize(bgr, out.myL1, {myW, myH}, 0, 0, cv::INTER_AREA);
        cv::resize(out.mask, out.myL1Mask, out.myL1.size(), 0, 0, cv::INTER_NEAREST);
        cv::cvtColor(out.myL1, out.myL1Gray, cv::COLOR_BGR2GRAY);
    }
    return true;
}

} // namespace

bool SpriteDb::load(const QString& spriteRoot, QString* err,
                    const QSet<QString>& excludedFolderIds,
                    const SpriteLoadOptions& options)
{
    templates_.clear();
    loaded_ = false;

    QDir root(spriteRoot);
    if (!root.exists()) {
        if (err)
            *err = QStringLiteral("精灵图库目录不存在：%1").arg(spriteRoot);
        return false;
    }

    int missing = 0;
    const QFileInfoList subdirs = root.entryInfoList(QDir::Dirs | QDir::NoDotAndDotDot, QDir::Name);
    if (qEnvironmentVariableIntValue("POKEC_DEBUG_SPRITE") > 0)
        fprintf(stderr, "[SpriteDb] subdirs=%d\n", static_cast<int>(subdirs.size()));
    for (const QFileInfo& dir : subdirs) {
        const QString id = dir.fileName();
        if (!kDirRe.match(id).hasMatch())
            continue;
        if (excludedFolderIds.contains(id))
            continue;

        // 普通版：Champions_<ID>_Sprite.png；异色版：Champions_<ID>_s_Sprite.png
        const QString normal = dir.filePath() + QStringLiteral("/Champions_%1_Sprite.png").arg(id);
        const QString shiny = dir.filePath() + QStringLiteral("/Champions_%1_s_Sprite.png").arg(id);

        SpriteTpl tpl;
        if (!loadOne(normal, id, false, options.prepareMySide, tpl)) {
            if (qEnvironmentVariableIntValue("POKEC_DEBUG_SPRITE") > 0)
                fprintf(stderr, "[SpriteDb] load failed: %s\n", normal.constData());
            ++missing;
        }
        else {
            templates_.push_back(std::move(tpl));
        }
        if (options.includeShiny && QFileInfo::exists(shiny)) {
            SpriteTpl stpl;
            if (loadOne(shiny, id, true, options.prepareMySide, stpl))
                templates_.push_back(std::move(stpl));
        }
    }

    loaded_ = !templates_.empty();
    if (err && !loaded_)
        *err = QStringLiteral("精灵图库为空：%1").arg(spriteRoot);
    return loaded_;
}

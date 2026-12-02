// ============================================================================
// VisionEngine / SpriteDb 的 JNI 入口
//
// 约定：
//   - Kotlin 负责 data.json、权限、UI 与线程调度；C++ 只接收路径/像素，返回 JSON。
//   - 每个 EngineHandle 内部串行识别（mutex）；Kotlin 侧仍应使用单线程 executor。
//   - recognizeFrame 走 DirectByteBuffer（ImageReader 的 RGBA 帧），不复制整帧。
// ============================================================================

#include <jni.h>

#include <android/log.h>

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "qt_compat.h"
#include "vision/image_io.h"
#include "vision/vision_engine.h"

#include <chrono>
#include <cstdio>
#include <exception>
#include <malloc.h>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#define LOG_TAG "PokeC-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

using Clock = std::chrono::steady_clock;

constexpr int kReferenceWidth = 1920;
constexpr int kReferenceHeight = 1080;

// 两套分辨率方案各一个 VisionEngine（共享同一份 SpriteDb）：
//   1920×1080：原有方案，ROI/模板/我方专用管线完全不变；
//   2688×1216：实机截图方案，使用 JPG 模板与卡片式槽位 ROI。
// 帧到达时按尺寸选引擎；其他尺寸沿用旧的“缩放到 1920”回退路径。
struct EngineHandle
{
    VisionEngine engine1920;
    VisionEngine engine2688;
    std::mutex mutex;
    int templateCount = 0;
    int triggerCount1920 = 0;
    int modeCount1920 = 0;
    int triggerCount2688 = 0;
    int modeCount2688 = 0;
    bool ready1920 = false;
    bool ready2688 = false;
};

bool handleReady(const EngineHandle* handle)
{
    return handle != nullptr && (handle->ready1920 || handle->ready2688);
}

void purgeNativeMemory()
{
#if defined(__ANDROID__) && defined(M_PURGE)
    mallopt(M_PURGE, 0);
#endif
}

bool selectTriggerEngine(EngineHandle* handle, int width, int height,
                         VisionEngine*& outEngine, cv::Size& outTargetFrameSize,
                         bool& outNeedResize)
{
    if (width == 2688 && height == 1216 && handle->ready2688) {
        outEngine = &handle->engine2688;
        outTargetFrameSize = cv::Size(2688, 1216);
        outNeedResize = false;
        return true;
    }
    if (!handle->ready1920)
        return false;
    outEngine = &handle->engine1920;
    outTargetFrameSize = cv::Size(kReferenceWidth, kReferenceHeight);
    outNeedResize = (width != kReferenceWidth || height != kReferenceHeight);
    return true;
}

// 按帧尺寸选择引擎。需要归一化时写 resized 并置 normalized=true。
//   1920×1080 → 1920 引擎（原样）
//   2688×1216 → 2688 引擎（原样；该方案模板缺失时回退缩放）
//   其他尺寸 → 缩放到 1920×1080，走 1920 引擎（与旧版本一致）
VisionEngine* selectEngine(EngineHandle* handle, const cv::Mat& bgr,
                           cv::Mat& resized, bool& normalized)
{
    normalized = false;
    if (bgr.cols == 2688 && bgr.rows == 1216 && handle->ready2688)
        return &handle->engine2688;
    if (bgr.cols == kReferenceWidth && bgr.rows == kReferenceHeight)
        return handle->ready1920 ? &handle->engine1920 : nullptr;
    cv::resize(bgr, resized, cv::Size(kReferenceWidth, kReferenceHeight), 0, 0,
               cv::INTER_AREA);
    normalized = true;
    return handle->ready1920 ? &handle->engine1920 : nullptr;
}

std::string jstringToUtf8(JNIEnv* env, jstring value)
{
    if (value == nullptr)
        return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr)
        return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

QString jstringToQString(JNIEnv* env, jstring value)
{
    return QString(jstringToUtf8(env, value));
}

std::vector<std::string> readStringArray(JNIEnv* env, jobjectArray array)
{
    std::vector<std::string> out;
    if (array == nullptr)
        return out;
    const jsize count = env->GetArrayLength(array);
    out.reserve(static_cast<std::size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto* element = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        out.push_back(jstringToUtf8(env, element));
        env->DeleteLocalRef(element);
    }
    return out;
}

jstring toJString(JNIEnv* env, const std::string& value)
{
    return env->NewStringUTF(value.c_str());
}

std::string jsonEscape(const std::string& input)
{
    std::string out;
    out.reserve(input.size() + 8);
    for (const unsigned char c : input) {
        switch (c) {
        case '"': out += "\\\""; break;
        case '\\': out += "\\\\"; break;
        case '\b': out += "\\b"; break;
        case '\f': out += "\\f"; break;
        case '\n': out += "\\n"; break;
        case '\r': out += "\\r"; break;
        case '\t': out += "\\t"; break;
        default:
            if (c < 0x20) {
                char buffer[8];
                std::snprintf(buffer, sizeof(buffer), "\\u%04x", static_cast<unsigned int>(c));
                out += buffer;
            } else {
                out += static_cast<char>(c);
            }
        }
    }
    return out;
}

std::string errorJson(const std::string& message)
{
    return "{\"ok\":false,\"error\":\"" + jsonEscape(message) + "\"}";
}

const char* battleModeKey(BattleMode mode)
{
    switch (mode) {
    case BattleMode::Single: return "single";
    case BattleMode::Double: return "double";
    default: return "unknown";
    }
}

std::string teamResultJson(const TeamResult& result, bool trigger, long long elapsedMs,
                           bool enemyOnly, int frameWidth = 0, int frameHeight = 0,
                           bool normalized = false)
{
    std::ostringstream out;
    out << "{\"ok\":true"
        << ",\"trigger\":" << (trigger ? "true" : "false")
        << ",\"mode\":\"" << battleModeKey(result.mode) << "\""
        << ",\"modeScore\":" << result.modeScore
        << ",\"modeMargin\":" << result.modeMargin
        << ",\"valid\":" << (result.valid ? "true" : "false")
        << ",\"myValid\":" << (result.myValid ? "true" : "false")
        << ",\"enemyOnly\":" << (enemyOnly ? "true" : "false")
        << ",\"elapsedMs\":" << elapsedMs;

    if (frameWidth > 0 && frameHeight > 0) {
        out << ",\"frameWidth\":" << frameWidth
            << ",\"frameHeight\":" << frameHeight
            << ",\"normalized\":" << (normalized ? "true" : "false");
    }

    out << ",\"enemy\":[";
    for (int i = 0; i < 6; ++i) {
        if (i != 0)
            out << ',';
        out << "{\"slot\":" << i
            << ",\"id\":\"" << jsonEscape(result.ids[i].toStdString()) << "\""
            << ",\"score\":" << result.confidence[i] << '}';
    }
    out << "],\"my\":[";
    for (int i = 0; i < 6; ++i) {
        if (i != 0)
            out << ',';
        out << "{\"slot\":" << i
            << ",\"id\":\"" << jsonEscape(result.myIds[i].toStdString()) << "\""
            << ",\"score\":" << result.myConfidence[i] << '}';
    }
    out << "]}";
    return out.str();
}

EngineHandle* handleFrom(jlong handle)
{
    return reinterpret_cast<EngineHandle*>(handle);
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_pokec_overlay_vision_NativeVision_nativeVersion(JNIEnv* env, jobject /*thiz*/)
{
    return toJString(env, "pokec-core/0.1.0 (OpenCV 4.12, arm64-v8a)");
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_pokec_overlay_vision_NativeVision_nativeCreate(
    JNIEnv* env, jobject /*thiz*/, jstring dataDir, jstring spriteRoot,
    jobjectArray baseMapEntries, jobjectArray excludedIds, jboolean loadShiny)
{
    const auto started = Clock::now();
    try {
        const QString dataDirPath = jstringToQString(env, dataDir);
        const QString spriteRootPath = jstringToQString(env, spriteRoot);
        const std::vector<std::string> baseEntries = readStringArray(env, baseMapEntries);
        const std::vector<std::string> excludedList = readStringArray(env, excludedIds);

        QHash<QString, QString> baseMap;
        baseMap.reserve(static_cast<std::size_t>(baseEntries.size()));
        for (const std::string& entry : baseEntries) {
            const std::size_t separator = entry.find('=');
            if (separator == std::string::npos || separator == 0)
                continue;
            baseMap.insert(QString(entry.substr(0, separator)),
                           QString(entry.substr(separator + 1)));
        }

        QSet<QString> excludedSet;
        for (const std::string& id : excludedList)
            excludedSet.insert(QString(id));

        auto handlePtr = std::make_unique<EngineHandle>();
        EngineHandle* handle = handlePtr.get();

        SpriteLoadOptions options;
        options.includeShiny = (loadShiny != JNI_FALSE);
        // 队伍面板支持“切换队伍：对方/我方”，必须同时准备我方槽位矩阵。
        // 内存/首次加载时间会比只识别对方高，但这是与 Windows 版对齐的必要代价。
        options.prepareMySide = true;

        SpriteDb spriteDb;
        QString error;
        if (!spriteDb.load(spriteRootPath, &error, excludedSet, options)) {
            LOGE("SpriteDb load failed: %s", error.constData());
            return 0;
        }
        handle->templateCount = spriteDb.count();
        // 两套方案共享同一份模板库（shared_ptr），内存不翻倍。
        auto sharedDb = std::make_shared<SpriteDb>(std::move(spriteDb));
        handle->engine1920.setSpriteDb(sharedDb);
        handle->engine1920.setFormBaseIds(baseMap);
        handle->engine2688.setSpriteDb(sharedDb);
        handle->engine2688.setFormBaseIds(std::move(baseMap));
        handle->engine2688.roi() = make2688RoiConfig();

        // 1920×1080：原有 PNG 模板。
        handle->triggerCount1920 = loadTriggerTemplates(handle->engine1920, dataDirPath, nullptr);
        handle->modeCount1920 = loadModeTemplates(handle->engine1920, dataDirPath, nullptr);
        handle->ready1920 = handle->triggerCount1920 > 0;

        // 2688×1216：实机截图裁剪的 JPG 模板（与 1920 模板同目录）。
        const QStringList triggerFiles2688 = {"Trigger1.jpg", "Trigger2.jpg"};
        const QStringList modeFiles2688 = {"ModeDouble.jpg", "ModeSingle.jpg"};
        handle->triggerCount2688 =
            loadTriggerTemplateFiles(handle->engine2688, dataDirPath, triggerFiles2688, nullptr);
        handle->modeCount2688 =
            loadModeTemplateFiles(handle->engine2688, dataDirPath, modeFiles2688, nullptr);
        handle->ready2688 = handle->triggerCount2688 > 0;

        if (!handleReady(handle)) {
            LOGE("No Trigger templates found in %s", dataDirPath.constData());
            return 0;
        }
        if (!handle->ready1920)
            LOGE("1920x1080 trigger templates missing (Trigger.png/Trigger2.png)");
        if (!handle->ready2688)
            LOGE("2688x1216 trigger templates missing (Trigger1.jpg/Trigger2.jpg)");
        if (handle->modeCount1920 <= 0 || handle->modeCount2688 <= 0)
            LOGI("Mode templates incomplete: 1920=%d 2688=%d",
                 handle->modeCount1920, handle->modeCount2688);

        const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                                 Clock::now() - started)
                                 .count();
        LOGI("create ok: templates=%d triggers(1920=%d,2688=%d) modes(1920=%d,2688=%d) "
             "baseMap=%zu loadMs=%lld",
             handle->templateCount, handle->triggerCount1920, handle->triggerCount2688,
             handle->modeCount1920, handle->modeCount2688,
             static_cast<std::size_t>(baseEntries.size()), static_cast<long long>(elapsed));
        purgeNativeMemory();
        return reinterpret_cast<jlong>(handlePtr.release());
    } catch (const std::exception& e) {
        LOGE("nativeCreate failed: %s", e.what());
        return 0;
    } catch (...) {
        LOGE("nativeCreate failed: unknown exception");
        return 0;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_pokec_overlay_vision_NativeVision_nativeStats(JNIEnv* env, jobject /*thiz*/, jlong handleValue)
{
    EngineHandle* handle = handleFrom(handleValue);
    if (!handleReady(handle))
        return toJString(env, errorJson("engine not initialized"));

    std::ostringstream out;
    out << "{\"ok\":true"
        << ",\"templates\":" << handle->templateCount
        << ",\"triggers\":" << (handle->triggerCount1920 + handle->triggerCount2688)
        << ",\"modes\":" << (handle->modeCount1920 + handle->modeCount2688)
        << ",\"triggers1920\":" << handle->triggerCount1920
        << ",\"triggers2688\":" << handle->triggerCount2688
        << ",\"modes1920\":" << handle->modeCount1920
        << ",\"modes2688\":" << handle->modeCount2688
        << '}';
    return toJString(env, out.str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_pokec_overlay_vision_NativeVision_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong handleValue)
{
    delete handleFrom(handleValue);
}

// 轻量 Trigger 检测：只裁剪并转换 Trigger ROI 区域，不转换/缩放整帧，也不跑槽位识别。
// 供悬浮窗周期自动检测使用；与 nativeRecognizeFrame 共用同一归一化参考系。
extern "C" JNIEXPORT jboolean JNICALL
Java_com_pokec_overlay_vision_NativeVision_nativeCheckTrigger(
    JNIEnv* env, jobject /*thiz*/, jlong handleValue, jobject buffer,
    jint rowStride, jint pixelStride, jint width, jint height)
{
    EngineHandle* handle = handleFrom(handleValue);
    if (!handleReady(handle))
        return JNI_FALSE;
    if (buffer == nullptr || width <= 0 || height <= 0 || rowStride <= 0)
        return JNI_FALSE;
    if (pixelStride != 4)
        return JNI_FALSE;

    auto* pixels = static_cast<unsigned char*>(env->GetDirectBufferAddress(buffer));
    if (pixels == nullptr)
        return JNI_FALSE;

    std::lock_guard<std::mutex> lock(handle->mutex);
    try {
        VisionEngine* engine = nullptr;
        cv::Size targetFrameSize;
        bool needResize = false;
        if (!selectTriggerEngine(handle, width, height, engine, targetFrameSize, needResize))
            return JNI_FALSE;

        const cv::Rect srcRoi =
            engine->triggerRect(cv::Size(width, height)) & cv::Rect(0, 0, width, height);
        if (srcRoi.width <= 0 || srcRoi.height <= 0)
            return JNI_FALSE;

        cv::Mat rgba(height, width, CV_8UC4, pixels, static_cast<std::size_t>(rowStride));
        cv::Mat cropBgr;
        cv::cvtColor(rgba(srcRoi), cropBgr, cv::COLOR_RGBA2BGR);
        if (needResize) {
            const cv::Size targetCropSize = engine->triggerRect(targetFrameSize).size();
            if (targetCropSize.width <= 0 || targetCropSize.height <= 0)
                return JNI_FALSE;
            cv::Mat resizedCrop;
            cv::resize(cropBgr, resizedCrop, targetCropSize, 0, 0, cv::INTER_AREA);
            return engine->checkTriggerRoi(resizedCrop, targetFrameSize) ? JNI_TRUE : JNI_FALSE;
        }
        return engine->checkTriggerRoi(cropBgr, targetFrameSize) ? JNI_TRUE : JNI_FALSE;
    } catch (const cv::Exception& e) {
        LOGE("cv::Exception in checkTrigger: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

// 轻量 Trigger ROI 检测：直接接收仅包含 Trigger ROI 区域的 RGBA DirectByteBuffer，
// 避免每 500ms 轮询时拷贝/持有整帧屏幕缓冲。
extern "C" JNIEXPORT jboolean JNICALL
Java_com_pokec_overlay_vision_NativeVision_nativeCheckTriggerRoi(
    JNIEnv* env, jobject /*thiz*/, jlong handleValue, jobject roiBuffer,
    jint rowStride, jint pixelStride, jint roiWidth, jint roiHeight,
    jint fullWidth, jint fullHeight)
{
    EngineHandle* handle = handleFrom(handleValue);
    if (!handleReady(handle))
        return JNI_FALSE;
    if (roiBuffer == nullptr || roiWidth <= 0 || roiHeight <= 0 ||
        fullWidth <= 0 || fullHeight <= 0 || pixelStride != 4 ||
        rowStride < roiWidth * pixelStride)
        return JNI_FALSE;

    auto* pixels = static_cast<unsigned char*>(env->GetDirectBufferAddress(roiBuffer));
    if (pixels == nullptr)
        return JNI_FALSE;

    std::lock_guard<std::mutex> lock(handle->mutex);
    try {
        VisionEngine* engine = nullptr;
        cv::Size targetFrameSize;
        bool needResize = false;
        if (!selectTriggerEngine(handle, fullWidth, fullHeight, engine, targetFrameSize, needResize))
            return JNI_FALSE;

        cv::Mat rgba(roiHeight, roiWidth, CV_8UC4, pixels, static_cast<std::size_t>(rowStride));
        cv::Mat cropBgr;
        cv::cvtColor(rgba, cropBgr, cv::COLOR_RGBA2BGR);
        if (needResize) {
            const cv::Size targetCropSize = engine->triggerRect(targetFrameSize).size();
            if (targetCropSize.width <= 0 || targetCropSize.height <= 0)
                return JNI_FALSE;
            cv::Mat resizedCrop;
            cv::resize(cropBgr, resizedCrop, targetCropSize, 0, 0, cv::INTER_AREA);
            return engine->checkTriggerRoi(resizedCrop, targetFrameSize) ? JNI_TRUE : JNI_FALSE;
        }
        return engine->checkTriggerRoi(cropBgr, targetFrameSize) ? JNI_TRUE : JNI_FALSE;
    } catch (const cv::Exception& e) {
        LOGE("cv::Exception in checkTriggerRoi: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_pokec_overlay_vision_NativeVision_nativeRecognizeFile(
    JNIEnv* env, jobject /*thiz*/, jlong handleValue, jstring imagePath, jboolean enemyOnly)
{
    EngineHandle* handle = handleFrom(handleValue);
    if (!handleReady(handle))
        return toJString(env, errorJson("engine not initialized"));

    std::lock_guard<std::mutex> lock(handle->mutex);
    try {
        std::string json;
        {
            const QString path = jstringToQString(env, imagePath);
            cv::Mat frame = imreadUnicode(path, cv::IMREAD_COLOR);
            if (frame.empty())
                return toJString(env, errorJson("failed to read image: " + path.toStdString()));
            const int sourceWidth = frame.cols;
            const int sourceHeight = frame.rows;

            // 1920×1080 / 2688×1216 使用各自的 ROI 方案，不做缩放；
            // 其他尺寸沿用旧行为，先归一到 1920×1080 参考系。
            cv::Mat normalizedFrame;
            bool normalized = false;
            VisionEngine* engine = selectEngine(handle, frame, normalizedFrame, normalized);
            if (engine == nullptr)
                return toJString(env, errorJson("no engine for this frame size"));
            const cv::Mat& input = normalized ? normalizedFrame : frame;

            const auto started = Clock::now();
            const bool trigger = engine->triggerPresentOnce(input);
            const TeamResult result = engine->recognize(
                input, nullptr, nullptr, nullptr, enemyOnly != JNI_FALSE);
            const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                                     Clock::now() - started)
                                     .count();
            json = teamResultJson(result, trigger, static_cast<long long>(elapsed),
                                  enemyOnly != JNI_FALSE, sourceWidth, sourceHeight,
                                  normalized);
        }
        purgeNativeMemory();
        return toJString(env, json);
    } catch (const cv::Exception& e) {
        purgeNativeMemory();
        LOGE("cv::Exception in recognizeFile: %s", e.what());
        return toJString(env, errorJson(std::string("OpenCV: ") + e.what()));
    } catch (const std::exception& e) {
        purgeNativeMemory();
        LOGE("recognizeFile failed: %s", e.what());
        return toJString(env, errorJson(e.what()));
    } catch (...) {
        purgeNativeMemory();
        return toJString(env, errorJson("unknown exception"));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_pokec_overlay_vision_NativeVision_nativeRecognizeFrame(
    JNIEnv* env, jobject /*thiz*/, jlong handleValue, jobject buffer,
    jint rowStride, jint pixelStride, jint width, jint height,
    jboolean enemyOnly, jboolean forceRecognize)
{
    EngineHandle* handle = handleFrom(handleValue);
    if (!handleReady(handle))
        return toJString(env, errorJson("engine not initialized"));
    if (buffer == nullptr || width <= 0 || height <= 0 || rowStride <= 0)
        return toJString(env, errorJson("invalid frame buffer"));
    if (pixelStride != 4)
        return toJString(env, errorJson("only RGBA_8888 is supported"));

    auto* pixels = static_cast<unsigned char*>(env->GetDirectBufferAddress(buffer));
    if (pixels == nullptr)
        return toJString(env, errorJson("frame buffer is not direct"));

    std::lock_guard<std::mutex> lock(handle->mutex);
    try {
        std::string json;
        {
            const auto started = Clock::now();
            cv::Mat rgba(height, width, CV_8UC4, pixels, static_cast<std::size_t>(rowStride));
            cv::Mat bgr;
            cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);

            cv::Mat normalizedFrame;
            bool normalized = false;
            VisionEngine* engine = selectEngine(handle, bgr, normalizedFrame, normalized);
            if (engine == nullptr)
                return toJString(env, errorJson("no engine for this frame size"));
            const cv::Mat& frame = normalized ? normalizedFrame : bgr;

            const bool trigger = engine->checkTrigger(frame);
            if (!trigger && forceRecognize == JNI_FALSE) {
                const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                                         Clock::now() - started)
                                         .count();
                TeamResult empty;
                json = teamResultJson(empty, false, static_cast<long long>(elapsed),
                                      enemyOnly != JNI_FALSE, width, height, normalized);
            } else {
                const TeamResult result = engine->recognize(
                    frame, nullptr, nullptr, nullptr, enemyOnly != JNI_FALSE);
                const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                                         Clock::now() - started)
                                         .count();
                json = teamResultJson(result, trigger, static_cast<long long>(elapsed),
                                      enemyOnly != JNI_FALSE, width, height, normalized);
            }
        }
        purgeNativeMemory();
        return toJString(env, json);
    } catch (const cv::Exception& e) {
        purgeNativeMemory();
        LOGE("cv::Exception in recognizeFrame: %s", e.what());
        return toJString(env, errorJson(std::string("OpenCV: ") + e.what()));
    } catch (const std::exception& e) {
        purgeNativeMemory();
        LOGE("recognizeFrame failed: %s", e.what());
        return toJString(env, errorJson(e.what()));
    } catch (...) {
        purgeNativeMemory();
        return toJString(env, errorJson("unknown exception"));
    }
}

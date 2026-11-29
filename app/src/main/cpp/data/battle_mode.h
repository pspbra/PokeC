#pragma once

// ============================================================================
// 对战模式（单打 / 双打）
//
// 放在 data/ 下是因为数据层（pokedex）与视觉层（vision_engine）都要用：
// data.json 按模式分别存使用率，识别后 UI 按模式取对应那份。
// 视觉层由模式模板判定出这个值，数据层用它挑数据集，UI 用它显示。
// ============================================================================

#include "qt_compat.h"

enum class BattleMode
{
    Unknown = 0,  // 未判定（模式模板都没到阈值，或两张咬得太近）
    Single,       // 单打
    Double,       // 双打
};

inline QString battleModeDisplayName(BattleMode m)
{
    switch (m) {
    case BattleMode::Single:
        return QStringLiteral("单打");
    case BattleMode::Double:
        return QStringLiteral("双打");
    default:
        return QStringLiteral("未判定");
    }
}

// 模式 → pokechamdb 的 format 参数 / data.json 里的 usage 键
inline QString battleModeFormatKey(BattleMode m)
{
    switch (m) {
    case BattleMode::Single:
        return QStringLiteral("single");
    case BattleMode::Double:
        return QStringLiteral("double");
    default:
        return {};
    }
}

// format 参数 → 模式（不认识时返回 Unknown）
inline BattleMode battleModeFromFormatKey(const QString& key)
{
    if (key == QStringLiteral("single"))
        return BattleMode::Single;
    if (key == QStringLiteral("double"))
        return BattleMode::Double;
    return BattleMode::Unknown;
}

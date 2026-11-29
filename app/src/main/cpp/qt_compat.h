#pragma once

// ============================================================================
// 最小 Qt 兼容层（仅用于从 windows/src/vision 迁移过来的识别核心）
//
// 目的：让原算法文件尽量少改地跑在 NDK 上；这里只实现识别核心实际用到的
// QString/QHash/QSet/QDir/QFileInfo/QRegularExpression 子集，**不是** Qt 的
// 完整实现，也不应被新的 Android 代码使用。
//
// Phase 1 验证通过后，可逐步把这些类型替换为 std::string / std::filesystem。
// ============================================================================

#include <algorithm>
#include <cctype>
#include <cstdlib>
#include <filesystem>
#include <functional>
#include <regex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

namespace Qt {
enum CaseSensitivity
{
    CaseSensitive = 0,
    CaseInsensitive = 1,
};
}

class QString
{
public:
    QString() = default;
    QString(const char* s) : value_(s ? s : "") {}
    QString(const std::string& s) : value_(s) {}
    QString(std::string&& s) : value_(std::move(s)) {}

    static QString fromLatin1(const char* s) { return QString(s); }

    bool isEmpty() const { return value_.empty(); }
    int size() const { return static_cast<int>(value_.size()); }

    char at(int index) const
    {
        return (index >= 0 && index < size()) ? value_[static_cast<std::size_t>(index)] : '\0';
    }

    QString left(int count) const
    {
        if (count <= 0)
            return {};
        return QString(value_.substr(0, static_cast<std::size_t>(count)));
    }

    std::string toStdString() const { return value_; }
    const std::string& stdString() const { return value_; }
    const char* constData() const { return value_.c_str(); }

    QString toLower() const
    {
        std::string out = value_;
        std::transform(out.begin(), out.end(), out.begin(), [](unsigned char c) {
            return static_cast<char>(std::tolower(c));
        });
        return QString(std::move(out));
    }

    QString trimmed() const
    {
        std::size_t begin = 0;
        while (begin < value_.size() && std::isspace(static_cast<unsigned char>(value_[begin])))
            ++begin;
        std::size_t end = value_.size();
        while (end > begin && std::isspace(static_cast<unsigned char>(value_[end - 1])))
            --end;
        return QString(value_.substr(begin, end - begin));
    }

    QString arg(const QString& replacement) const
    {
        std::string out = value_;
        const std::size_t pos = out.find("%1");
        if (pos != std::string::npos)
            out.replace(pos, 2, replacement.value_);
        return QString(std::move(out));
    }

    QString arg(int value) const { return arg(QString(std::to_string(value))); }

    int compare(const QString& other, Qt::CaseSensitivity cs = Qt::CaseSensitive) const
    {
        if (cs == Qt::CaseInsensitive)
            return toLower().value_.compare(other.toLower().value_);
        return value_.compare(other.value_);
    }

    bool operator==(const QString& other) const { return value_ == other.value_; }
    bool operator!=(const QString& other) const { return value_ != other.value_; }
    bool operator<(const QString& other) const { return value_ < other.value_; }

    friend QString operator+(const QString& a, const QString& b)
    {
        return QString(a.value_ + b.value_);
    }

private:
    std::string value_;
};

namespace std {
template <>
struct hash<QString>
{
    std::size_t operator()(const QString& value) const noexcept
    {
        return std::hash<std::string>{}(value.toStdString());
    }
};
} // namespace std

using QStringList = std::vector<QString>;

template <typename T>
using QSet = std::unordered_set<T>;

template <typename K, typename V>
class QHash
{
public:
    using Map = std::unordered_map<K, V>;
    using iterator = typename Map::iterator;
    using const_iterator = typename Map::const_iterator;

    const_iterator constFind(const K& key) const { return map_.find(key); }
    const_iterator constEnd() const { return map_.end(); }
    iterator find(const K& key) { return map_.find(key); }
    iterator end() { return map_.end(); }
    const_iterator begin() const { return map_.cbegin(); }
    const_iterator end() const { return map_.cend(); }
    const_iterator cbegin() const { return map_.cbegin(); }
    const_iterator cend() const { return map_.cend(); }

    V& operator[](const K& key) { return map_[key]; }
    void insert(const K& key, const V& value) { map_[key] = value; }
    bool contains(const K& key) const { return map_.find(key) != map_.end(); }
    bool isEmpty() const { return map_.empty(); }
    int size() const { return static_cast<int>(map_.size()); }
    void reserve(std::size_t count) { map_.reserve(count); }

private:
    Map map_;
};

class QFileInfo
{
public:
    QFileInfo() = default;
    explicit QFileInfo(const QString& path) : path_(path.toStdString()) {}

    QString fileName() const { return QString(path_.filename().string()); }
    QString filePath() const { return QString(path_.string()); }
    bool exists() const { return std::filesystem::exists(path_); }

    static bool exists(const QString& path)
    {
        return std::filesystem::exists(path.toStdString());
    }

private:
    std::filesystem::path path_;
};

using QFileInfoList = std::vector<QFileInfo>;

class QDir
{
public:
    enum Filter
    {
        Dirs = 0x01,
        NoDotAndDotDot = 0x02,
    };
    enum SortFlag
    {
        Name = 0,
    };

    explicit QDir(const QString& path) : path_(path.toStdString()) {}

    bool exists() const { return std::filesystem::is_directory(path_); }

    QString filePath(const QString& name) const
    {
        return QString((path_ / name.toStdString()).string());
    }

    QFileInfoList entryInfoList(int /*flags*/ = 0, int /*sort*/ = 0) const
    {
        QFileInfoList out;
        std::error_code ec;
        for (const auto& entry : std::filesystem::directory_iterator(path_, ec)) {
            if (!entry.is_directory())
                continue;
            out.emplace_back(QString(entry.path().string()));
        }
        std::sort(out.begin(), out.end(), [](const QFileInfo& a, const QFileInfo& b) {
            return a.fileName().toStdString() < b.fileName().toStdString();
        });
        return out;
    }

private:
    std::filesystem::path path_;
};

class QRegularExpression
{
public:
    explicit QRegularExpression(const QString& pattern) : regex_(pattern.toStdString()) {}

    struct Match
    {
        bool matched = false;
        bool hasMatch() const { return matched; }
    };

    Match match(const QString& text) const
    {
        return {std::regex_match(text.toStdString(), regex_)};
    }

private:
    std::regex regex_;
};

inline int qEnvironmentVariableIntValue(const char* name)
{
    const char* value = std::getenv(name);
    return value ? std::atoi(value) : 0;
}

inline QString qEnvironmentVariable(const char* name)
{
    const char* value = std::getenv(name);
    return value ? QString(value) : QString();
}

#define QStringLiteral(x) QString(x)
#define Q_DECLARE_METATYPE(x)

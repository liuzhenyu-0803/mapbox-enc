// Android 宿主与海图工作线程之间的显示参数、帧信息和要素详情。
#pragma once

#include <cpl_conv.h>
#include <cpl_csv.h>
#include <cpl_json.h>
#include <enc/gl/chart_quilt_layer.h>

#include <charconv>
#include <cmath>
#include <sstream>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace android_enc {
// 参数和色表作为一份快照随离屏请求交付，物理显示尺寸由每帧的设备信息补齐。
struct Display {
    enc::DepthDisplaySettings settings;
    enc::ColorScheme scheme = enc::ColorScheme::Day;
};

// 先校验整份参数再替换当前设置。深度阈值始终为米，单位选择只改变测深标注。
inline Display parseDisplay(const std::string& json) {
    CPLJSONDocument document;
    if (!document.LoadMemory(json) || document.GetRoot().GetType() != CPLJSONObject::Type::Object) {
        throw std::invalid_argument("无法解析海图显示设置");
    }
    const auto object = document.GetRoot();
    const auto depth = [&](const char* key) {
        const double value = object.GetDouble(key, -1.);
        if (!(value >= 0. && value <= 12000.)) throw std::invalid_argument("水深设置应在 0 至 12000 米之间");
        return value;
    };
    const auto flag = [&](const char* key) {
        if (object[key].GetType() != CPLJSONObject::Type::Boolean) {
            throw std::invalid_argument(std::string("海图开关无效：") + key);
        }
        return object.GetBool(key);
    };
    Display display;
    auto& s = display.settings;
    s.safetyContour = depth("safetyContour");
    s.safetyDepth = depth("safetyDepth");
    s.shallowContour = depth("shallowContour");
    s.deepContour = depth("deepContour");
    s.displayCategory = object.GetInteger("displayCategory", -1);
    const int unit = object.GetInteger("depthUnit", 1);
    if (s.displayCategory < 0 || s.displayCategory > 2 || unit < 0 || unit > 2) {
        throw std::invalid_argument("显示类别或测深单位无效");
    }
    s.depthUnit = static_cast<enc::DepthUnit>(unit);
    s.showSoundings = flag("showSoundings");
    s.symbolizedBoundaries = flag("symbolizedBoundaries");
    s.simplifiedPoints = flag("simplifiedPoints");
    s.showQuality = flag("showQuality");
    s.showAtonText = flag("showAtonText");
    s.showLightDescriptions = flag("showLightDescriptions");
    s.declutterText = flag("declutterText");
    s.showAnchorInfo = flag("showAnchorInfo");
    s.showMeta = flag("showMeta");
    s.twoDepthShades = flag("twoDepthShades");
    if (object["textGroups"].GetType() != CPLJSONObject::Type::Array) {
        throw std::invalid_argument("缺少海图文字组");
    }
    s.textGroups.clear();
    for (const auto& group : object.GetArray("textGroups")) {
        const int code = group.ToInteger(-2);
        if (code < -1) throw std::invalid_argument("海图文字组编号无效");
        s.textGroups.insert(code);
    }
    const auto scheme = object.GetString("scheme");
    if (scheme == "Dusk") display.scheme = enc::ColorScheme::Dusk;
    else if (scheme == "Night") display.scheme = enc::ColorScheme::Night;
    else if (scheme != "Day") throw std::invalid_argument("海图配色无效");
    return display;
}

// 安全等深线按 SDK 可见单元顺序排列，无合适线的单元保留空值。
inline std::string frameMessage(const enc::gl::ChartQuiltFrame& frame,
                                const enc::DepthDisplaySettings& settings, double scale) {
    const auto depths = frame.effectiveSafetyContours(settings.safetyContour, settings.deepContour);
    CPLJSONArray contours;
    for (std::size_t i = 0; i < depths.size(); ++i) {
        CPLJSONObject row;
        row.Add("cellId", frame.visibleCells()[i]);
        if (depths[i]) row.Add("depth", *depths[i]);
        else row.AddNull("depth");
        contours.Add(row);
    }
    CPLJSONObject message;
    message.Add("type", "frame");
    message.Add("reference", frame.referenceCell());
    message.Add("referenceScale", frame.referenceScale());
    message.Add("scale", scale);
    message.Add("overzoom", frame.overzoom());
    message.Add("contours", contours);
    return message.Format(CPLJSONObject::PrettyFormat::Plain);
}

// 对象面板沿用 PC 的完整灯质说明。图面用的 LITDSN01 会省略扇区的光色和射程。
inline std::string lightDescription(const enc::FeatureInfo& feature) {
    static constexpr const char* characteristics[] = {
        "", "F", "Fl", "LFl", "Q", "VQ", "UQ", "Iso", "Oc", "IQ", "IVQ", "IUQ", "Mo",
        "F+Fl", "Fl+LFl", "Oc+Fl", "F+LFl", "Al Oc", "Al LFl", "Al Fl", "Al Grp",
        "2F(vert)", "2F(horz)", "3F(vert)", "3F(horz)", "Q+LFl", "VQ+LFl", "UQ+LFl", "Al", "F+Al Fl"
    };
    static constexpr const char* colours[] = {
        "", "W", "Bk", "R", "G", "Bu", "Y", "Gy", "Br", "Am", "Vi", "Or", "Mg", "Pk"
    };
    const auto lookup = [](std::string_view value, const auto& names) -> std::string {
        if (value.empty()) return {};
        unsigned index = 0;
        const auto end = value.data() + value.size();
        const auto result = std::from_chars(value.data(), end, index);
        return result.ec == std::errc{} && result.ptr == end && index < std::size(names) ? names[index] : "";
    };
    const auto contains = [&](const char* key, const char* code) {
        const auto values = "," + std::string(feature.attribute(key)) + ",";
        return values.find("," + std::string(code) + ",") != std::string::npos;
    };
    const auto number = [&](const char* key, const char* unit) -> std::string {
        const std::string text(feature.attribute(key));
        if (text.empty()) return {};
        char* end = nullptr;
        const double value = CPLStrtod(text.c_str(), &end);
        if (*end || !std::isfinite(value) || value < 0.) return {};
        std::string rounded = CPLSPrintf("%.1f", value);
        if (rounded.size() >= 2 && rounded.back() == '0') rounded.resize(rounded.size() - 2);
        return rounded + unit;
    };
    std::string description;
    const auto append = [&](const std::string& part) {
        if (part.empty()) return;
        if (!description.empty()) description += ' ';
        description += part;
    };
    if (contains("CATLIT", "1")) append("Dir");
    if (contains("CATLIT", "5")) append("Aero");
    if (contains("CATLIT", "7")) append("Fog Det Lt");

    // 组合灯质按顺序将各组号附到对应特征后，单闪不附组号。
    auto pattern = lookup(feature.attribute("LITCHR"), characteristics);
    const std::string groups(feature.attribute("SIGGRP"));
    if (!pattern.empty() && !groups.empty()) {
        std::size_t pos = 0;
        auto split = pattern.find('+');
        for (auto start = groups.find('('); start != std::string::npos; start = groups.find('(', pos)) {
            const auto end = groups.find(')', start);
            if (end == std::string::npos) break;
            const auto group = groups.substr(start + 1, end - start - 1);
            if (!group.empty() && group != "1") {
                pattern.insert(split == std::string::npos ? pattern.size() : split, "(" + group + ")");
            }
            split = std::string::npos;
            pos = end + 1;
        }
        if (!pos && groups != "1") pattern += "(" + groups + ")";
    }
    append(pattern);
    std::istringstream codes(std::string{feature.attribute("COLOUR")});
    std::string colour, code;
    while (std::getline(codes, code, ',')) colour += lookup(code, colours);
    append(colour);
    append(number("SIGPER", "s"));
    append(number("HEIGHT", "m"));
    append(number("VALNMR", "M"));
    if (contains("STATUS", "2")) append("occas");
    if (contains("STATUS", "7")) append("temp");
    if (contains("STATUS", "8")) append("priv");
    if (contains("STATUS", "11")) append("exting");
    if (contains("STATUS", "17")) append("U");
    const auto from = number("SECTR1", "°"), to = number("SECTR2", "°");
    if (!from.empty() && !to.empty()) append(from + "–" + to);
    return description;
}

// 保留命中次序和 S-57 原始属性，单个 SOUNDG 记录的各测点另带命中深度。
inline std::string pickMessage(GInt64 id, const std::vector<enc::gl::QuiltFeature>& hits) {
    const auto* dictionary = CPLFindFile("gdal", "s57objectclasses.csv");
    CPLJSONArray items;
    for (const auto& hit : hits) {
        const auto& feature = hit.feature;
        CPLJSONObject item, attributes;
        item.Add("cellId", hit.cellId);
        item.Add("objectClass", feature.objectClass);
        if (dictionary) {
            const auto* name = CSVGetField(dictionary, "Acronym", feature.objectClass.c_str(),
                                           CC_ExactString, "ObjectClass");
            if (name && *name) item.Add("objectClassName", name);
        }
        item.Add("recordId", feature.recordId);
        item.Add("name", feature.name);
        for (const auto& [key, value] : feature.attributes) {
            attributes.AddNoSplitName(key, CPLJSONObject(value));
        }
        item.Add("attributes", attributes);
        if (hit.soundingDepth) item.Add("soundingDepth", *hit.soundingDepth);
        if (feature.objectClass == "LIGHTS") {
            const auto light = lightDescription(feature);
            if (!light.empty()) item.Add("light", light);
        }
        items.Add(item);
    }
    CPLJSONObject message;
    message.Add("type", "pick");
    message.Add("id", id);
    message.Add("items", items);
    return message.Format(CPLJSONObject::PrettyFormat::Plain);
}
} // namespace android_enc

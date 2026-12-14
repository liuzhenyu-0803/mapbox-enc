// 将目录索引和用户选中单元的覆盖轮廓传给 Android 界面。
#pragma once

#include "chart_geometry.h"
#include <cpl_json.h>

#include <cmath>
#include <limits>
#include <optional>
#include <string>

namespace android_enc {
// 图幅清单及范围只在打开目录时序列化，渲染回调不遍历覆盖几何。
inline std::string describeCatalog(const enc::Catalog& catalog) {
    CPLJSONArray cells;
    for (const auto& cell : catalog.cells) {
        CPLJSONObject row;
        row.Add("id", cell.id);
        row.Add("usage", cell.usage);
        row.Add("scale", cell.scale);
        row.Add("edition", cell.edition);
        row.Add("update", cell.update);
        double west = std::numeric_limits<double>::infinity();
        double east = -west, south = west, north = east;
        std::optional<double> anchor;
        for (const auto& area : cell.coverage) {
            for (const auto& point : area.outer) {
                if (!std::isfinite(point.lon) || !std::isfinite(point.lat)) continue;
                if (!anchor) anchor = point.lon;
                const double lon = *anchor + std::remainder(point.lon - *anchor, 360.);
                west = std::min(west, lon);
                east = std::max(east, lon);
                south = std::min(south, point.lat);
                north = std::max(north, point.lat);
            }
        }
        if (anchor) {
            CPLJSONArray bounds;
            bounds.Add(west);
            bounds.Add(south);
            bounds.Add(east);
            bounds.Add(north);
            row.Add("bounds", bounds);
        }
        cells.Add(row);
    }
    CPLJSONArray issues;
    for (const auto& error : catalog.errors) issues.Add(error);
    CPLJSONObject result;
    result.Add("cells", cells);
    result.Add("errors", static_cast<std::uint64_t>(catalog.errors.size()));
    result.Add("issues", issues);
    return result.Format(CPLJSONObject::PrettyFormat::Plain);
}

// 复用拼图的覆盖并集和排除区处理，按同一连续世界副本向 Mapbox 输出外边界及孔洞。
inline std::string coverageJson(const enc::Cell& cell) {
    using namespace enc::gl::geo;
    double reference = .5;
    for (const auto& area : cell.coverage) {
        if (area.outer.empty()) continue;
        reference = (area.outer.front().lon + 180.) / 360.;
        break;
    }
    const auto shape = coverageOf(cell, reference);
    CPLJSONArray lines;
    const auto append = [&](const OGRLinearRing* ring) {
        if (!ring || ring->getNumPoints() < 2) return;
        CPLJSONArray line;
        for (int i = 0; i < ring->getNumPoints(); ++i) {
            const double lon = ring->getX(i) * 360. - 180.;
            const double lat = std::atan(std::sinh((1. - 2. * ring->getY(i)) * pi)) * 180. / pi;
            line.Add(CPLJSONArray::Build({lon, lat}));
        }
        lines.Add(line);
    };
    eachGeometry(*shape, wkbPolygon, [&](const OGRGeometry& part) {
        const auto* polygon = part.toPolygon();
        append(polygon->getExteriorRing());
        for (int i = 0; i < polygon->getNumInteriorRings(); ++i) append(polygon->getInteriorRing(i));
    });
    if (lines.Size() == 0) return {};
    CPLJSONObject result;
    result.Add("type", "MultiLineString");
    result.Add("coordinates", lines);
    return result.Format(CPLJSONObject::PrettyFormat::Plain);
}
} // namespace android_enc

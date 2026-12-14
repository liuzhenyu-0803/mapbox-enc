// 显示经过原生 SDK 校验的 S-57 图幅目录和定位范围。
package com.mapboxenc.demo

import org.json.JSONObject

/** 图幅范围使用连续经度，以便跨日期线的单元保持正确宽度。 */
internal data class ChartBounds(val west: Double, val south: Double, val east: Double, val north: Double) {
    /** 把区域移到与已有范围相邻的世界副本后再合并。 */
    fun include(other: ChartBounds): ChartBounds {
        val shift = kotlin.math.round((west + east - other.west - other.east) / 720.0) * 360.0
        return ChartBounds(
            minOf(west, other.west + shift), minOf(south, other.south),
            maxOf(east, other.east + shift), maxOf(north, other.north),
        )
    }
}

/** 单个已验证图幅的目录字段。 */
internal data class ChartCell(
    val id: String,
    val usage: Int,
    val scale: Int,
    val edition: Int,
    val update: Int,
    val bounds: ChartBounds?,
) {
    /** 沿用桌面 Demo 的六档航海用途名称。 */
    fun description(): String {
        val use = listOf("用途未标明", "总览", "一般航行", "沿岸", "进港", "港口", "靠泊")
            .getOrElse(usage) { "用途未标明" }
        val ratio = if (scale > 0) "1∶%,d".format(scale) else "比例尺未标明"
        return "航海用途  $use     编图比例尺  $ratio\n第 $edition 版     已应用更新号  $update"
    }
}

/** 图幅清单来自同一个 JNI 会话，和拼图使用同一份索引。 */
internal data class ChartCatalog(val cells: List<ChartCell>, val errors: Int, val issues: List<String>) {
    companion object {
        /** 读取原生目录摘要，不在界面线程访问图幅文件。 */
        fun parse(json: String): ChartCatalog {
            val result = JSONObject(json)
            val rows = result.getJSONArray("cells")
            val cells = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val bounds = row.optJSONArray("bounds")?.let {
                    ChartBounds(it.getDouble(0), it.getDouble(1), it.getDouble(2), it.getDouble(3))
                }
                ChartCell(row.getString("id"), row.getInt("usage"), row.getInt("scale"),
                    row.getInt("edition"), row.getInt("update"), bounds)
            }
            val issues = result.getJSONArray("issues")
            return ChartCatalog(cells, result.getInt("errors"), List(issues.length()) { issues.getString(it) })
        }
    }
}

/** 已打开的目录和其原生会话。空导入路径表示 APK 自带的海图。 */
internal data class ChartSession(val handle: Long, val catalog: ChartCatalog, val imported: java.io.File?)

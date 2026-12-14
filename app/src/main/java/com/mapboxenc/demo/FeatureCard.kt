// 平板端图上要素详情。点选结果随卡片保存，切换和展开均不再查询海图。
package com.mapboxenc.demo

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/** 与桌面查询面板共用类别表和字段顺序，外层按剩余地图高度限制卡片。 */
internal class FeatureCard(
    context: Context,
    longitude: Double,
    latitude: Double,
    items: JSONArray,
    onClose: () -> Unit,
) : LinearLayout(context) {
    private val hits = (0 until items.length()).mapNotNull { items.optJSONObject(it) }
    private val scroll = ScrollView(context)
    private val summary = context.column()
    private val raw = context.column().apply { visibility = GONE }
    private val toggle = context.action("查看原始属性") {
        setExpanded(raw.visibility != VISIBLE)
    }.apply { setTextColor(Ink.accent) }
    private var selected = 0

    init {
        orientation = VERTICAL
        isClickable = true
        background = context.surface(Ink.panel, 16)
        elevation = context.px(4).toFloat()
        setPadding(context.px(14), context.px(8), context.px(14), context.px(12))

        // 经度可能来自相邻世界副本。沿用桌面版的纬度在前、绝对值加半球格式。
        val lon = Math.IEEEremainder(longitude, 360.0)
        val position = "%.5f° %s    %.5f° %s".format(
            Locale.US, abs(latitude), if (latitude < 0) "S" else "N", abs(lon), if (lon < 0) "W" else "E",
        )
        val heading = context.column().apply {
            addView(context.label("图上要素", 15, Ink.accent))
            addView(context.label(position, 14, Ink.label))
        }
        val close = context.action("×", onClose).apply {
            textSize = 24f
            contentDescription = "关闭图上要素"
        }
        addView(context.row().apply {
            flex(heading)
            addView(close, context.px(48), context.px(48))
        })

        // 固定坐标和关闭键，只有实际内容区域参与滚动。
        val body = context.column().apply { setPadding(0, context.px(8), 0, 0) }
        scroll.addView(body, MATCH, WRAP)
        addView(scroll, MATCH, WRAP)
        if (hits.isEmpty()) {
            body.addView(context.label("此处没有可查询的海图要素。", 16))
        } else {
            body.addView(if (hits.size > 1) selector() else choice(0), MATCH, WRAP)
            body.addView(summary)
            body.addView(toggle)
            body.addView(raw)
            showHit(0)
        }
    }

    /** 使用原生下拉框保留命中顺序并适配触屏，跨图幅的同名记录可按单元号区分。 */
    private fun selector() = Spinner(context, Spinner.MODE_DROPDOWN).apply {
        contentDescription = "选择此处的海图要素"
        background = RippleDrawable(ColorStateList.valueOf(0x44ffffff), context.surface(Ink.card), null)
        dropDownWidth = MATCH
        setPopupBackgroundDrawable(context.surface(Ink.card))
        adapter = object : ArrayAdapter<JSONObject>(context, 0, hits) {
            /** 当前要素兼作详情标题，避免重复显示长名称。 */
            override fun getView(position: Int, convertView: View?, parent: ViewGroup) = choice(position)

            /** 列表附带单元和记录号。 */
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup) =
                choice(position, inList = true)
        }
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            /** 初次布局也会回调，避免重复创建已显示的属性。 */
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                if (position != selected) showHit(position)
            }

            /** 卡片始终保留最后一次有效选择。 */
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
    }

    /** 名称只作纯文本展示。无名称时直接用本地化的类别作标题。 */
    private fun choice(index: Int, inList: Boolean = false): View {
        val item = hits[index]
        val code = item.value("objectClass")
        val kind = category(code, item.value("objectClassName"))
        val name = item.value("name").trim()
        val subtitle = listOfNotNull(
            if (name.isNotEmpty()) kind else code.takeIf { it.isNotBlank() && it != kind },
            item.value("cellId").takeIf { inList && it.isNotBlank() },
            item.value("recordId").takeIf { it.isNotBlank() }?.let { "#$it" },
        ).joinToString("  ·  ")
        val title = context.column().apply {
            addView(context.label(name.ifEmpty { kind }, if (inList) 16 else 19).apply {
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (subtitle.isNotEmpty()) addView(context.label(subtitle, 14, Ink.label))
        }
        return context.row().apply {
            minimumHeight = context.px(48)
            val inset = if (hits.size > 1) context.px(10) else 0
            setPadding(inset, context.px(7), inset, context.px(7))
            flex(title)
            if (!inList && hits.size > 1) {
                addView(context.label("  ${index + 1} / ${hits.size}  ▾", 15, Ink.accent))
            }
        }
    }

    /** 测深取实际命中的点。区域、等深线和其他要素分别读取各自的水深属性。 */
    private fun showHit(index: Int) {
        selected = index
        val item = hits[index]
        val attributes = item.optJSONObject("attributes") ?: JSONObject()
        summary.removeAllViews()
        summary.row("来源单元", item.value("cellId"))
        summary.row("灯质", item.value("light"))
        summary.row("测深（米）", item.value("soundingDepth"))
        when (item.value("objectClass")) {
            "DEPARE", "DRGARE" -> {
                val lower = attributes.value("DRVAL1")
                val upper = attributes.value("DRVAL2")
                if (lower.isNotBlank() && upper.isNotBlank()) summary.row("水深范围（米）", "$lower 至 $upper")
            }
            "DEPCNT" -> summary.row("海图水深（米）", attributes.value("VALDCO"))
            else -> summary.row("海图水深（米）", attributes.value("VALSOU"))
        }
        raw.removeAllViews()
        setExpanded(raw.visibility == VISIBLE)
        scroll.scrollTo(0, 0)
    }

    /** 按需创建原始属性。切换命中时保留展开状态，收起后回到摘要。 */
    private fun setExpanded(expanded: Boolean) {
        toggle.text = if (expanded) "收起原始属性" else "查看原始属性"
        raw.visibility = if (expanded) VISIBLE else GONE
        if (!expanded) scroll.scrollTo(0, 0)
        if (!expanded || raw.childCount > 0) return
        val item = hits[selected]
        raw.row("要素类别", item.value("objectClass"))
        raw.row("记录号 RCID", item.value("recordId"))
        raw.row("名称", item.value("name"))
        val attributes = item.optJSONObject("attributes") ?: return
        for (key in attributes.keys()) raw.row(key, attributes.value(key).ifBlank { "—" })
    }

    /** 允许复制原值，较长字段在右列内换行。 */
    private fun LinearLayout.row(key: String, value: String) {
        if (value.isBlank()) return
        addView(context.row().apply {
            setPadding(context.px(3), context.px(6), context.px(3), context.px(6))
            addView(context.label(key, 14, Ink.label), LayoutParams(0, WRAP, 0.38f))
            addView(context.label(value, 15).apply { setTextIsSelectable(true) }, LayoutParams(0, WRAP, 0.62f))
        })
    }

    /** 缺失字段和 JSON 空值均不作为字符串展示，保留有效的零值。 */
    private fun JSONObject.value(key: String) = if (isNull(key)) "" else optString(key)

    /** 沿用 PC Demo 的英文表并以非空中文译名覆盖。保留大小写以区分扩展类别。 */
    private fun category(code: String, english: String): String {
        if (categories == null) {
            val names = mutableMapOf<String, String>()
            for (locale in listOf("en", "zh-CN")) {
                val namesForLocale = runCatching {
                    context.assets.open("feature/s57objectclasses.$locale.json").bufferedReader().use {
                        JSONObject(it.readText())
                    }
                }.getOrNull() ?: continue
                for (key in namesForLocale.keys()) {
                    val name = namesForLocale.value(key).trim()
                    if (name.isNotEmpty()) names[key] = name
                }
            }
            categories = names
        }
        // 扩展类别可能仅在 GDAL 字典中有英文全称，未知类别最后保留原代码。
        return categories?.get(code) ?: english.trim().ifBlank { code.ifBlank { "海图要素" } }
    }

    private companion object {
        // 只缓存已解析的文本，不持有 Activity 或 AssetManager。
        var categories: Map<String, String>? = null
    }
}

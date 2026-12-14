// 以桌面 Demo 的显示档、文字分组和深度参数控制 Android 海图。
package com.mapboxenc.demo

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** 一次性提交整套设置，横竖屏重建时仍沿用同一组值。 */
internal fun initialDisplay() = JSONObject().apply {
    put("scheme", "Day")
    put("displayCategory", 1)
    put("declutterText", true)
    put("symbolizedBoundaries", false)
    put("simplifiedPoints", true)
    put("showMeta", false)
    put("showQuality", false)
    put("showAnchorInfo", true)
    put("showAtonText", true)
    put("showLightDescriptions", true)
    put("textGroups", JSONArray().put(-1))
    put("safetyContour", 8.0)
    put("safetyDepth", 8.0)
    put("shallowContour", 2.0)
    put("deepContour", 15.0)
    put("twoDepthShades", false)
    put("showSoundings", true)
    put("depthUnit", 1)
}

/** 只刷新实际等深线文本，不因地图重绘重建输入框或重置滚动位置。 */
internal class DisplayPanel(
    private val context: Context,
    private val options: JSONObject,
    private val changed: () -> Unit,
) {
    private val contours = context.label("", 14, Ink.label)
    private val groups = listOf(11, 21, 23, 24, 25, 26, 27, 28, 29, 30, 31, 50, 52)

    /** 海图开关属于宿主，图示与水深选项则提交给离屏图层。 */
    fun content(chart: CheckBox, controlPoints: CheckBox) = with(context) {
        ScrollView(this).apply {
            addView(column().apply {
                addView(section("配色").apply {
                    val schemes = listOf("Day", "Dusk", "Night")
                    addView(segments(listOf("日间", "黄昏", "夜间"), schemes.indexOf(options.getString("scheme"))) {
                        put("scheme", schemes[it])
                    })
                    addView(chart)
                })
                addView(section("海图显示").apply {
                    addView(segments(listOf("基本", "标准", "全部"), options.getInt("displayCategory")) {
                        put("displayCategory", it)
                    })
                    addView(flag("避让重叠文字", "declutterText"))
                    val details = advanced().apply { visibility = View.GONE }
                    val expand = action("更多图示与文字  ▾") {}
                    expand.setOnClickListener {
                        details.visibility = if (details.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                        expand.text = if (details.visibility == View.VISIBLE) "收起图示与文字  ▴" else "更多图示与文字  ▾"
                    }
                    addView(expand)
                    addView(details)
                })
                addView(section("水深显示").apply {
                    addView(depth("安全等深线", "safetyContour"))
                    addView(depth("安全水深", "safetyDepth"))
                    addView(depth("浅水等深线", "shallowContour"))
                    addView(depth("深水等深线", "deepContour"))
                    addView(flag("两档水色", "twoDepthShades"))
                    addView(label("测深标注单位", 14, Ink.label).apply { minHeight = px(34) })
                    addView(segments(listOf("英尺", "米", "英寻"), options.getInt("depthUnit")) {
                        put("depthUnit", it)
                    })
                    addView(flag("显示测深值", "showSoundings"))
                    addView(label("各单元实际安全等深线", 15).apply { minHeight = px(40) })
                    addView(contours)
                })
                addView(section("地图对位").apply { addView(controlPoints) })
            }, MATCH, WRAP)
        }
    }

    /** 根据已绘制帧逐幅列出 SDK 实际选用的等深线。 */
    fun updateContours(rows: JSONArray?, visible: Boolean) {
        contours.text = when {
            !visible -> "海图图层已隐藏"
            rows == null -> "正在选取等深线…"
            rows.length() == 0 -> "当前视口无海图覆盖"
            else -> (0 until rows.length()).joinToString("\n") { i ->
                val row = rows.getJSONObject(i)
                val depth = row.optDouble("depth")
                val value = when {
                    !depth.isFinite() -> "深水分界以内无足够深的线"
                    depth > options.getDouble("safetyContour") -> "$depth 米（取深一档）"
                    else -> "$depth 米"
                }
                row.getString("cellId") + "    " + value
            }
        }
    }

    /** 带标题的设置卡。 */
    private fun section(title: String) = with(context) {
        column().apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(10) }
            background = surface(Ink.card)
            setPadding(px(11), px(8), px(11), px(10))
            addView(label(title, 16, Ink.label).apply { minHeight = px(34) })
        }
    }

    /** 仅在值实际变化时重绘。 */
    private fun put(key: String, value: Any) {
        if (options.get(key) == value) return
        options.put(key, value)
        changed()
    }

    /** 绑定单个开关。 */
    private fun flag(title: String, key: String) = context.toggle(title, options.getBoolean(key)) { put(key, it) }

    /** 分段选择器，始终仅有一个选中项。 */
    private fun segments(labels: List<String>, current: Int, onSelect: (Int) -> Unit) = with(context) {
        val buttons = mutableListOf<Button>()
        row().apply {
            labels.forEachIndexed { index, title ->
                val button = action(title) {
                    buttons.forEachIndexed { i, b -> b.highlight(i == index) }
                    onSelect(index)
                }
                button.highlight(index == current)
                flex(button, if (index == 0) 0 else 4)
                buttons.add(button)
            }
        }
    }

    /** 与桌面一致，开启测量质量时同时打开元对象。 */
    private fun advanced() = with(context) {
        column().apply {
            addView(flag("符号化边界", "symbolizedBoundaries"))
            addView(flag("简化点符号", "simplifiedPoints"))
            val meta = flag("海图元对象", "showMeta")
            addView(meta)
            addView(toggle("测量质量叠加", options.getBoolean("showQuality")) { enabled ->
                if (enabled) {
                    options.put("showMeta", true)
                    meta.isChecked = true
                }
                put("showQuality", enabled)
            })
            addView(flag("锚泊信息", "showAnchorInfo"))
            addView(flag("航标名称", "showAtonText"))
            addView(flag("灯质说明", "showLightDescriptions"))
            addView(label("海图文字组", 16, Ink.label).apply { minHeight = px(40) })
            addView(textOptions())
        }
    }

    /** 单组和批量开关共用一份选择集。-1 是 SDK 的全部文字通配值。 */
    private fun textOptions() = with(context) {
        val raw = options.getJSONArray("textGroups")
        val selected = (0 until raw.length()).map { raw.getInt(it) }.toMutableSet()
        if (selected.remove(-1)) selected.addAll(groups)
        val switches = mutableMapOf<CheckBox, List<Int>>()

        /** 一次批量操作只发起一次重绘。 */
        fun set(numbers: List<Int>, checked: Boolean) {
            if (checked) selected.addAll(numbers) else selected.removeAll(numbers.toSet())
            switches.forEach { (button, ids) -> button.isChecked = selected.containsAll(ids) }
            put("textGroups", if (selected.containsAll(groups)) JSONArray().put(-1) else JSONArray(selected))
        }

        /** 为一组或多组文字建立联动项。 */
        fun group(title: String, numbers: List<Int>) =
            toggle(title, selected.containsAll(numbers)) { set(numbers, it) }.also { switches[it] = numbers }

        column().apply {
            addView(row().apply {
                flex(action("显示全部文字") { set(groups, true) })
                flex(action("关闭全部文字") { set(groups, false) }, 4)
            })
            addView(group("重要文字", groups.filter { it < 20 }))
            addView(group("其他文字", groups.filter { it >= 20 }))
            groups.chunked(2).forEach { pair ->
                addView(row().apply {
                    pair.forEach { id ->
                        val title = when (id) { 21 -> "21 名称"; 23 -> "23 灯质"; else -> "文字组 $id" }
                        flex(group(title, listOf(id)))
                    }
                })
            }
        }
    }

    /** 加减按米步进，点数值可直接输入带两位小数的水深。 */
    private fun depth(title: String, key: String) = with(context) {
        val value = label("", 15, Ink.accent).apply {
            gravity = Gravity.CENTER
            minHeight = px(48)
            isFocusable = true
            isClickable = true
        }

        /** 输入与操作按钮共用桌面范围及精度。 */
        fun show(metres: Double) {
            value.text = String.format(Locale.US, "%.2f 米", metres)
            value.contentDescription = "$title，${value.text}，点击编辑"
            if (options.getDouble(key) != metres) put(key, metres)
        }

        show(options.getDouble(key))
        value.setOnClickListener { editMetres(title, options.getDouble(key), ::show) }
        row().apply {
            flex(label(title, 14))
            addView(action("−") {
                show((options.getDouble(key) - 1).coerceAtLeast(0.0))
            }.apply { contentDescription = "减少$title"; textSize = 21f }, px(44), px(46))
            flex(value)
            addView(action("+") {
                show((options.getDouble(key) + 1).coerceAtMost(12000.0))
            }.apply { contentDescription = "增加$title"; textSize = 21f }, px(44), px(46))
            setPadding(0, px(3), 0, px(3))
        }
    }

    /** 键盘仅在编辑数值的对话框内弹出，取消不改图面。 */
    private fun editMetres(title: String, metres: Double, applyValue: (Double) -> Unit) = with(context) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(String.format(Locale.US, "%.2f", metres))
            selectAll()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("$title（米）")
            .setView(column().apply {
                setPadding(px(24), px(8), px(24), 0)
                addView(input)
            })
            .setNegativeButton("取消", null)
            .setPositiveButton("确定", null)
            .show()
        val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        confirm.setOnClickListener {
            val number = input.text.toString().replace(',', '.').toBigDecimalOrNull()
            if (number == null || number.scale() > 2 || number.toDouble() !in 0.0..12000.0) {
                input.error = "请输入 0 至 12000 米，最多两位小数"
            } else {
                applyValue(number.toDouble())
                dialog.dismiss()
            }
        }
        input.setOnEditorActionListener { _, action, _ -> action == EditorInfo.IME_ACTION_DONE && confirm.performClick() }
        input.requestFocus()
        input.post { getSystemService(InputMethodManager::class.java)?.showSoftInput(input, 0) }
    }
}

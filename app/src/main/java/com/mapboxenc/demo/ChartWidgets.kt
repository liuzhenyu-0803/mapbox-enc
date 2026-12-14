// 海图工作区共用的触控控件及深色面板。
package com.mapboxenc.demo

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** 与桌面海图面板一致的颜色，海图图示本身由 SDK 调色。 */
internal object Ink {
    val panel = Color.rgb(16, 41, 50)
    val card = Color.rgb(23, 55, 68)
    val border = Color.rgb(64, 99, 111)
    val label = Color.rgb(187, 214, 223)
    val accent = Color.rgb(137, 232, 205)
}

internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** 布局用逻辑像素，地图点选和 SDK 图示使用物理像素。 */
internal fun Context.px(dp: Int) = (dp * resources.displayMetrics.density).roundToInt()

/** 面板与按钮使用同样的圆角描边。 */
internal fun Context.surface(fill: Int, radius: Int = 10, border: Int = Ink.border) =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = px(radius).toFloat()
        setStroke(px(1), border)
    }

/** 默认可换行，防止系统大字体截断。 */
internal fun Context.label(value: String, size: Int = 15, color: Int = Color.WHITE) =
    TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
    }

/** 横排触控项。 */
internal fun Context.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

/** 纵向面板。 */
internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

/** 横排等宽项或竖排占据余下空间的内容。 */
internal fun LinearLayout.flex(item: View, gap: Int = 0) {
    val horizontal = orientation == LinearLayout.HORIZONTAL
    val params = if (horizontal) LinearLayout.LayoutParams(0, WRAP, 1f)
        else LinearLayout.LayoutParams(MATCH, 0, 1f)
    if (horizontal) params.marginStart = context.px(gap) else params.topMargin = context.px(gap)
    addView(item, params)
}

/** 带选中状态和触摸反馈的操作键。 */
internal fun Context.action(value: String, click: () -> Unit) = Button(this).apply {
    text = value
    isAllCaps = false
    textSize = 15f
    minWidth = 0
    minimumWidth = 0
    minHeight = px(48)
    setPadding(px(7), px(4), px(7), px(4))
    setOnClickListener { click() }
    highlight(false)
}

/** 选中项以薄荷色底表示，禁用项同时降低对比度。 */
internal fun Button.highlight(active: Boolean) {
    isSelected = active
    setTextColor(if (active) Ink.panel else Color.WHITE)
    val fill = if (active) context.surface(Ink.accent, border = Ink.accent) else context.surface(Ink.card)
    background = RippleDrawable(ColorStateList.valueOf(0x44ffffff), fill, null)
}

/** 整行都可点击的复选项。 */
internal fun Context.toggle(title: String, checked: Boolean, change: (Boolean) -> Unit) =
    CheckBox(this).apply {
        text = title
        textSize = 15f
        minHeight = px(48)
        setTextColor(Color.WHITE)
        buttonTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Ink.accent, Ink.label),
        )
        isChecked = checked
        // 仅处理操作方的点击，组联动时写回 isChecked 不递归触发。
        setOnClickListener { change(isChecked) }
    }

/** 浮层固定标题和关闭键，滚动内容独立占用其余空间。 */
internal fun Context.drawer(title: String, close: () -> Unit) = column().apply {
    background = surface(Ink.panel, 16)
    isClickable = true
    elevation = px(4).toFloat()
    setPadding(px(14), px(10), px(14), px(12))
    addView(row().apply {
        flex(label(title, 20))
        addView(action("×", close).apply {
            textSize = 24f
            contentDescription = "关闭$title"
        }, px(48), px(48))
    }, MATCH, WRAP)
}

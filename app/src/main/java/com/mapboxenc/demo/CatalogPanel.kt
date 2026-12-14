// 图幅目录复用列表行；仅明确定位时改变 Mapbox 相机。
package com.mapboxenc.demo

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView

/** 在选中行内显示版本和用途，以便横屏高度较小时仍能浏览整份目录。 */
internal class CatalogPanel(
    private val context: Context,
    private val session: ChartSession?,
    private var selectedId: String?,
    private val onSelect: (ChartCell) -> Unit,
    private val onLocate: (ChartCell) -> Unit,
) {
    private val cells = session?.catalog?.cells.orEmpty()

    /** 导入失败时仍允许使用原目录和内置样本。 */
    fun content(open: () -> Unit, sample: () -> Unit) = with(context) {
        val locate = action("定位到图幅") {
            cells.firstOrNull { it.id == selectedId }?.let(onLocate)
        }

        /** 没有可定位范围时不让按钮触发无效操作。 */
        fun updateLocate() {
            locate.isEnabled = cells.any { it.id == selectedId && it.bounds != null }
            locate.alpha = if (locate.isEnabled) 1f else .45f
        }

        updateLocate()
        val list = ListView(this).apply {
            divider = null
            dividerHeight = px(6)
            val source = if (session?.imported == null) "内置海图" else "已导入海图"
            val summary = if (session == null) "未加载海图" else "$source · ${cells.size} 幅"
            addHeaderView(label(summary, 15, Ink.label).apply { minHeight = px(40) }, null, false)
            session?.catalog?.takeIf { it.errors > 0 }?.let { catalog ->
                addHeaderView(action("查看读取问题（${catalog.errors}）") {
                    AlertDialog.Builder(context).setTitle("海图读取问题")
                        .setMessage(catalog.issues.joinToString("\n\n")).setPositiveButton("关闭", null).show()
                }, null, false)
            }
            val rows = CellRows()
            adapter = rows
            setOnItemClickListener { _, _, position, _ ->
                val cell = cells.getOrNull(position - headerViewsCount) ?: return@setOnItemClickListener
                selectedId = cell.id
                rows.notifyDataSetChanged()
                updateLocate()
                onSelect(cell)
            }
            val index = cells.indexOfFirst { it.id == selectedId }
            if (index > 0) setSelection(index + headerViewsCount)
        }
        column().apply {
            addView(row().apply {
                flex(action("打开目录", open).apply { highlight(true) })
                flex(locate, 6)
                flex(action("回到样本", sample), 6)
            })
            flex(list, 6)
        }
    }

    /** 只创建屏幕可见的图幅行，避免大目录一次性创建所有视图。 */
    private inner class CellRows : BaseAdapter() {
        /** 当前目录中的图幅数量。 */
        override fun getCount() = cells.size

        /** 返回与目录索引一一对应的图幅摘要。 */
        override fun getItem(position: Int) = cells[position]

        /** 列表存续期间目录不可变。 */
        override fun getItemId(position: Int) = position.toLong()

        /** 复用时同时重置底色和文字，避免上一行的选中状态残留。 */
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = getItem(position)
            val selected = cell.id == selectedId
            return (convertView as? CellRow ?: CellRow(context)).apply {
                background = context.surface(Ink.card, border = if (selected) Ink.accent else Ink.border)
                name.text = cell.id
                name.setTextColor(if (selected) Ink.accent else Color.WHITE)
                info.text = cell.description()
                isActivated = selected
            }
        }
    }

    /** 单元名称、比例尺和版本信息随行展示。 */
    private class CellRow(context: Context) : LinearLayout(context) {
        val name = context.label("", 16).apply { setTypeface(typeface, Typeface.BOLD) }
        val info = context.label("", 14, Ink.label).apply { setLineSpacing(context.px(3).toFloat(), 1f) }

        init {
            orientation = VERTICAL
            val pad = context.px(12)
            setPadding(pad, pad, pad, pad)
            addView(name)
            addView(info, LayoutParams(MATCH, WRAP).apply { topMargin = context.px(5) })
        }
    }
}

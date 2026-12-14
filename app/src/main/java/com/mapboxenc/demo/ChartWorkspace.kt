// 平板工作区。地图和浮层是同级视图，开关面板不改变地图的像素范围。
package com.mapboxenc.demo

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.mapbox.geojson.Point
import com.mapbox.maps.CameraOptions
import com.mapbox.maps.MapView
import com.mapbox.maps.ScreenCoordinate
import java.text.NumberFormat
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToLong

/** 顶栏、常驻地图按钮及互斥面板。返回键优先关闭当前浮层。 */
internal class ChartWorkspace(
    activity: ComponentActivity,
    private val map: MapView,
    private val dpi: Double,
    openCatalog: () -> Unit,
    openSettings: () -> Unit,
    overview: () -> Unit,
    private val onDismiss: () -> Unit,
) : LinearLayout(activity) {
    private val canvas = FrameLayout(activity)
    private val margin = context.px(12)
    private val summary = context.label("正在加载…", 13, Ink.label)
    private val catalog = context.action("图幅目录") { toggleDrawer(true, openCatalog) }
    private val settings = context.action("显示设置") { toggleDrawer(false, openSettings) }
    private val scale = badge("")
    private val notice = badge("").apply { visibility = GONE }
    private val overzoom = badge("OverZoom").apply { visibility = GONE }
    private val pin = View(activity).apply {
        background = context.surface(Color.TRANSPARENT).apply {
            shape = GradientDrawable.OVAL
            setStroke(context.px(3), Ink.accent)
        }
        visibility = GONE
    }
    private val formatter = NumberFormat.getIntegerInstance()
    private val hideNotice = Runnable { notice.visibility = GONE }
    private var denominator = 0L
    private var panel: View? = null
    private val back = object : OnBackPressedCallback(false) {
        /** 仅在存在浮层或查询中的标记时接管。 */
        override fun handleOnBackPressed() = dismiss()
    }

    init {
        orientation = VERTICAL
        activity.onBackPressedDispatcher.addCallback(activity, back)
        addView(context.row().apply {
            setBackgroundColor(Ink.panel)
            setPadding(margin, context.px(7), margin, context.px(7))
            addView(context.label("海图", 20).apply { setTypeface(typeface, Typeface.BOLD) })
            summary.maxLines = 2
            summary.ellipsize = TextUtils.TruncateAt.END
            flex(summary, 10)
            addView(catalog)
            addView(settings, LayoutParams(WRAP, WRAP).apply { marginStart = context.px(6) })
        })
        flex(canvas)
        canvas.addView(map, MATCH, MATCH)
        canvas.addView(pin, context.px(26), context.px(26))
        canvas.addView(badge("北 ↑"), anchor(Gravity.TOP or Gravity.END))
        canvas.addView(scale, anchor(Gravity.BOTTOM or Gravity.END))
        canvas.addView(overzoom, anchor(Gravity.TOP or Gravity.START))
        canvas.addView(context.column().apply {
            val plus = context.action("+") { zoom(1) }
            val minus = context.action("−") { zoom(-1) }
            plus.contentDescription = "放大海图"
            minus.contentDescription = "缩小海图"
            plus.textSize = 23f
            minus.textSize = 23f
            listOf(plus, minus, context.action("全览") { dismiss(); overview() }).forEachIndexed { i, button ->
                addView(button, LayoutParams(context.px(54), context.px(50)).apply {
                    if (i > 0) topMargin = context.px(7)
                })
            }
        }, anchor(Gravity.CENTER_VERTICAL or Gravity.END))
        canvas.addView(notice, anchor(Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        map.post { updateScale() }
    }

    /** 信息标签不截获地图手势。 */
    private fun badge(value: String) = context.label(value, 14).apply {
        background = context.surface(Ink.card)
        setPadding(margin, context.px(7), margin, context.px(7))
        gravity = Gravity.CENTER
    }

    /** 预留外侧地图操作区。 */
    private fun anchor(gravity: Int) = FrameLayout.LayoutParams(WRAP, WRAP, gravity).apply {
        setMargins(margin, margin, margin, margin)
    }

    /** 缩放仍通过 Mapbox 相机中心执行。 */
    private fun zoom(step: Int) {
        val camera = map.mapboxMap
        camera.setCamera(CameraOptions.Builder().zoom(camera.cameraState.zoom + step).build())
    }

    /** 与 SDK northUpMercatorView 同一套中心纬度和物理像素换算。 */
    fun updateScale() {
        val camera = map.mapboxMap.cameraState
        val world = 512.0 * 2.0.pow(camera.zoom) * resources.displayMetrics.density
        val ratio = (2 * PI * 6378137.0 * cos(Math.toRadians(camera.center.latitude())) / world * dpi / .0254).roundToLong()
        if (ratio != denominator) {
            denominator = ratio
            scale.text = "1 : " + formatter.format(ratio)
        }
    }

    /** 参考图幅来自已发布的海图帧，与目录手动选中的单元独立。 */
    fun updateHeader(count: Int, busy: Boolean, shown: Boolean, reference: String?, enlarged: Boolean) {
        catalog.isEnabled = !busy
        catalog.alpha = if (busy) .55f else 1f
        summary.text = when {
            busy -> "正在加载…"
            count == 0 -> "未加载海图"
            !shown -> "海图已隐藏"
            reference == null -> "$count 幅海图"
            reference.isEmpty() -> "$count 幅 · 无覆盖"
            else -> "$count 幅 · $reference"
        }
        overzoom.visibility = if (shown && enlarged) VISIBLE else GONE
    }

    /** 读取或底图失败时短暂提示，保留可用地图。 */
    fun notifyUser(text: String) {
        notice.text = text
        notice.maxWidth = (canvas.width - context.px(150)).coerceAtLeast(context.px(160))
        notice.visibility = VISIBLE
        notice.removeCallbacks(hideNotice)
        notice.postDelayed(hideNotice, 4500)
    }

    /** 第二次点相同入口收起，切换入口先清除旧面板与点选。 */
    private fun toggleDrawer(isCatalog: Boolean, open: () -> Unit) {
        val wasOpen = if (isCatalog) catalog.isSelected else settings.isSelected
        dismiss()
        if (!wasOpen) open()
    }

    /** 右侧留给缩放控件，底部保留 Mapbox 标志和署名。 */
    fun showDrawer(isCatalog: Boolean, body: View) {
        val button = if (isCatalog) catalog else settings
        val drawer = context.drawer(button.text.toString(), ::dismiss).apply { flex(body, 8) }
        val params = anchor(Gravity.TOP or Gravity.START).apply {
            width = minOf(context.px(380), canvas.width - context.px(90))
            height = minOf(context.px(700), canvas.height - margin - context.px(42))
        }
        button.highlight(true)
        back.isEnabled = true
        panel = drawer
        canvas.addView(drawer, params)
    }

    /** 点选标记和 SDK 拾取使用同一屏幕坐标。 */
    fun mark(pixel: ScreenCoordinate) {
        pin.x = pixel.x.toFloat() - context.px(13)
        pin.y = pixel.y.toFloat() - context.px(13)
        pin.visibility = VISIBLE
        back.isEnabled = true
    }

    /** 横屏优先放在点位旁，窄屏留出标记及署名，展开属性也不会盖住目标。 */
    fun showFeature(point: Point, items: org.json.JSONArray) {
        val card = FeatureCard(context, point.longitude(), point.latitude(), items, ::dismiss)
        val width = minOf(context.px(390), canvas.width - context.px(90))
        val right = canvas.width - context.px(78)
        val bottom = canvas.height - context.px(42)
        val gap = context.px(26) + margin
        val fitsLeft = margin + width <= pin.x - margin
        val fitsRight = pin.x + gap <= right - width
        val beside = fitsLeft || fitsRight
        val above = !beside && pin.y > bottom / 2
        val start = if (!fitsLeft && fitsRight) right - width else margin
        val top = if (beside || above) margin else pin.y.toInt() + gap
        val end = if (above) pin.y.toInt() - margin else bottom
        val available = minOf(context.px(390), end - top)
        val params = FrameLayout.LayoutParams(width, WRAP, Gravity.START or Gravity.BOTTOM).apply {
            marginStart = start
            topMargin = end - available
            bottomMargin = canvas.height - end
        }
        panel = card
        canvas.addView(card, params)
    }

    /** 拖动后只撤销位置相关的详情，目录或设置保持打开。 */
    fun moved() {
        if (pin.visibility == VISIBLE) dismiss()
        updateScale()
    }

    /** 清除浮层不会调整地图大小或改变当前相机。 */
    fun dismiss() {
        if (!back.isEnabled) return
        panel?.let(canvas::removeView)
        panel = null
        pin.visibility = GONE
        if (catalog.isSelected) catalog.highlight(false)
        if (settings.isSelected) settings.highlight(false)
        back.isEnabled = false
        onDismiss()
    }
}

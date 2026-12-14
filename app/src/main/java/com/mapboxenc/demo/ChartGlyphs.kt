// 用系统字体为海图注记和测深数字生成单通道字形。
package com.mapboxenc.demo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.annotation.Keep
import kotlin.math.ceil

/** 由原生离屏线程调用。每个线程独享画笔和临时位图，避免切换目录时争用。 */
@Keep
internal object ChartGlyphs {
    private val brush = ThreadLocal.withInitial { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val scratch = ThreadLocal<Bitmap>()
    private val light = Typeface.create("sans-serif-light", Typeface.NORMAL)

    /** SDK 已将磅转换为物理像素，度量和绘制共用同一字号和字重。 */
    private fun paint(pixels: Int, weight: Int): Paint = checkNotNull(brush.get()).apply {
        textSize = pixels.toFloat()
        typeface = when {
            weight < 5 -> light
            weight > 5 -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
    }

    /** 返回行宽、行高、基线下长度和显示库偏移所用的规格 X 宽度。 */
    @JvmStatic
    fun measure(utf8: ByteArray, pixels: Int, weight: Int, specPixels: Int): IntArray {
        val paint = paint(pixels, weight)
        val metrics = paint.fontMetricsInt
        val width = ceil(paint.measureText(String(utf8, Charsets.UTF_8))).toInt()
        paint.textSize = specPixels.toFloat()
        val specWidth = ceil(paint.measureText("X")).toInt()
        return intArrayOf(width, metrics.descent - metrics.ascent, metrics.descent, specWidth)
    }

    /** 一次画整行注记或十个独立数字。原生端在下一次调用前按实际行跨度读取覆盖率。 */
    @JvmStatic
    fun rasterize(utf8: ByteArray, pixels: Int, weight: Int, width: Int, height: Int, digitStride: Int): Bitmap {
        val bitmap = scratch.get()?.takeIf { it.width >= width && it.height >= height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8).also { scratch.set(it) }
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)
        val paint = paint(pixels, weight)
        val baseline = -paint.fontMetricsInt.ascent.toFloat()
        val text = String(utf8, Charsets.UTF_8)
        if (digitStride > 0) {
            for (digit in text.indices) {
                canvas.drawText(text, digit, digit + 1, (digit * digitStride).toFloat(), baseline, paint)
            }
        } else {
            canvas.drawText(text, 0f, baseline, paint)
        }
        return bitmap
    }
}

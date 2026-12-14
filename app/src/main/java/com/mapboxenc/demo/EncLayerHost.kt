// 将 Mapbox 渲染回调和界面请求转交给海图 JNI。
package com.mapboxenc.demo

import android.os.Handler
import android.os.Looper
import com.mapbox.maps.ScreenCoordinate
import com.mapbox.maps.CustomLayerHost
import com.mapbox.maps.CustomLayerRenderParameters
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Mapbox 管理 GL 资源生命周期。界面线程只提交显示与点选请求。 */
internal class EncLayerHost(
    handle: Long,
    private val pixelRatio: Double,
    private val physicalDpi: Double,
    private val displayWidthMm: Double,
    private val repaint: () -> Unit,
    private val displayMessage: (String) -> Unit,
) : CustomLayerHost {
    private val gate = Any()
    private val ui = Handler(Looper.getMainLooper())
    /** 点击编号供后台海图线程区分同一点位上的重复查询。 */
    private data class Pick(val id: Long, val pixel: ScreenCoordinate)
    private val nextPick = AtomicLong()
    private val pick = AtomicReference<Pick?>()
    private val repaintQueued = AtomicBoolean()
    private var handle: Long = handle
    private var glActive = false
    private var releaseFiles: () -> Unit = {}

    @Volatile private var closed = false
    @Volatile private var shown = true
    @Volatile private var controlPoints = false

    /** 在 Mapbox 创建当前 GL 上下文时生成 SDK 资源。 */
    override fun initialize() {
        synchronized(gate) {
            if (closed || handle == 0L) return
            glActive = true
            NativeEnc.initialize(handle)
        }
    }

    /** 仅绘制回调当前相机。当前帧尚未完成时保留点选请求。 */
    override fun render(parameters: CustomLayerRenderParameters) {
        if (!shown || closed) return
        val pending = pick.get()
        withHandle { current ->
            if (closed) return@withHandle
            val result = NativeEnc.render(
                current, parameters.latitude, parameters.longitude, parameters.zoom,
                pixelRatio, physicalDpi, displayWidthMm, parameters.bearing, parameters.pitch,
                controlPoints, pending?.id ?: 0L,
                pending?.pixel?.x ?: Double.NaN, pending?.pixel?.y ?: Double.NaN,
            )
            // 同一次绘制可能同时完成选图与拾取，逐条投递，避免覆盖结果。
            while (true) {
                val message = NativeEnc.takeMessage(current) ?: break
                ui.post { if (!closed && shown) displayMessage(message) }
            }
            if (result > 0) queueRepaint(result.toLong())
            else if (pending != null) pick.compareAndSet(pending, null)
        }
    }

    /** Mapbox 在原上下文有效时调用，可立即回收 GL 资源。 */
    override fun deinitialize() = deactivate(NativeEnc::deinitialize)

    /** Mapbox 报告上下文失效，后续 initialize 将重建资源。 */
    override fun contextLost() = deactivate(NativeEnc::contextLost)

    /** 先在 Mapbox 回调中撤销 GL，再由后台释放会话和源目录。 */
    private fun deactivate(release: (Long) -> Unit) {
        synchronized(gate) {
            if (handle == 0L) return
            release(handle)
            glActive = false
            if (closed) retireHandle()
        }
    }

    /** 更新覆盖显示并撤掉隐藏期间的点选请求。 */
    fun setShown(visible: Boolean) {
        shown = visible
        if (!visible) pick.set(null)
        queueRepaint()
    }

    /** 控制原生交叉线，借此与 Mapbox 的控制点圆环比较。 */
    fun setControlPoints(visible: Boolean) {
        controlPoints = visible
        queueRepaint()
    }

    /** 仅在设置变化时向工作线程提交新参数。 */
    fun setDisplay(json: String) {
        if (closed) return
        withHandle { NativeEnc.setDisplay(it, json) }
        queueRepaint()
    }

    /** 只保留最近一次点击，结果在下一张可查询的绘制帧返回。 */
    fun requestPick(pixel: ScreenCoordinate): Long? {
        if (!shown || closed || pixel.x < 0.0 || pixel.y < 0.0) return null
        val id = nextPick.incrementAndGet()
        pick.set(Pick(id, pixel))
        queueRepaint()
        return id
    }

    /** 屏幕点只属于点击时的相机，移动地图后不能在新视口重放旧点击。 */
    fun cancelPick() {
        pick.set(null)
    }

    /** 停止旧图的重绘和点选，等待图层移除回调清理 GPU。 */
    fun close(afterRelease: () -> Unit = {}) {
        synchronized(gate) {
            if (closed) return
            closed = true
            pick.set(null)
            releaseFiles = afterRelease
            if (!glActive) retireHandle()
        }
    }

    /** 销毁会话可能等待后台重绘结束，安排在 Mapbox 和界面线程以外执行。 */
    private fun retireHandle() {
        val current = handle
        handle = 0L
        val release = releaseFiles
        Thread({
            if (current != 0L) NativeEnc.destroy(current)
            release()
        }, "enc-release").start()
    }

    /** 持有会话锁时调用 JNI，避免与销毁竞争。 */
    private inline fun withHandle(action: (Long) -> Unit) {
        synchronized(gate) { if (handle != 0L) action(handle) }
    }

    /** 合并重绘请求。后台绘制期间降低复查频率，地图手势仍由 Mapbox 驱动。 */
    private fun queueRepaint(delayMs: Long = 16) {
        if (closed || !repaintQueued.compareAndSet(false, true)) return
        ui.postDelayed({
            repaintQueued.set(false)
            if (!closed) repaint()
        }, delayMs)
    }
}

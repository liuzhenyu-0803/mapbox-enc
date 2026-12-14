// 声明 Kotlin 与海图 JNI 共享库之间的接口。
package com.mapboxenc.demo

/** 海图 JNI 调用。与渲染器有关的入口由 Mapbox 渲染线程驱动。 */
internal object NativeEnc {
    init { System.loadLibrary("enc_android") }

    /** 读取海图目录并创建宿主状态。 */
    @JvmStatic external fun create(
        encDirectory: String,
        symbolsDirectory: String,
        gdalDataDirectory: String,
        cacheDirectory: String,
    ): Long

    /** 获取已完成索引校验的图幅清单。 */
    @JvmStatic external fun catalog(handle: Long): String?

    /** 按需生成一幅图的真实覆盖轮廓，含排除区。 */
    @JvmStatic external fun coverage(handle: Long, cellId: String): String?

    /** 一次提交图示与水深参数，后台绘制使用同一份快照。 */
    @JvmStatic external fun setDisplay(handle: Long, json: String)

    /** 初始化当前 OpenGL 上下文的绘制资源。 */
    @JvmStatic external fun initialize(handle: Long)

    /** 合成当前帧。正数表示多少毫秒后再检查，0 表示完成，-1 表示失败。 */
    @JvmStatic external fun render(
        handle: Long,
        latitude: Double,
        longitude: Double,
        zoom: Double,
        pixelRatio: Double,
        physicalDpi: Double,
        displayWidthMm: Double,
        bearing: Double,
        pitch: Double,
        controlPoints: Boolean,
        pickId: Long,
        pickX: Double,
        pickY: Double,
    ): Int

    /** 取出本帧的准备状态或点选结果。 */
    @JvmStatic external fun takeMessage(handle: Long): String?

    /** 在尚有效的 OpenGL 上下文中释放绘制资源。 */
    @JvmStatic external fun deinitialize(handle: Long)

    /** 使旧 OpenGL 上下文的绘制句柄失效。 */
    @JvmStatic external fun contextLost(handle: Long)

    /** 释放海图缓冲和后台准备队列。 */
    @JvmStatic external fun destroy(handle: Long)
}

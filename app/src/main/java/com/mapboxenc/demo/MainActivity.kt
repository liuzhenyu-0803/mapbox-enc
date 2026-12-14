// 演示 Mapbox 底图、S-57 海图叠加和已知坐标对位。
package com.mapboxenc.demo

import android.app.AlertDialog
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.mapbox.common.MapboxOptions
import com.mapbox.geojson.Feature
import com.mapbox.geojson.FeatureCollection
import com.mapbox.geojson.Point
import com.mapbox.maps.CameraOptions
import com.mapbox.maps.EdgeInsets
import com.mapbox.maps.MapInitOptions
import com.mapbox.maps.MapView
import com.mapbox.maps.Style
import com.mapbox.maps.extension.style.layers.CustomLayer
import com.mapbox.maps.extension.style.layers.addLayer
import com.mapbox.maps.extension.style.layers.generated.circleLayer
import com.mapbox.maps.extension.style.layers.properties.generated.Visibility
import com.mapbox.maps.extension.style.layers.properties.generated.ProjectionName
import com.mapbox.maps.extension.style.projection.generated.projection
import com.mapbox.maps.extension.style.projection.generated.setProjection
import com.mapbox.maps.extension.style.sources.addSource
import com.mapbox.maps.extension.style.sources.generated.geoJsonSource
import com.mapbox.maps.plugin.gestures.gestures
import java.io.File

/** 首版海图叠加窗口。控制点圆环由 Mapbox 自己绘制。 */
class MainActivity : ComponentActivity() {
    private lateinit var root: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private lateinit var showChart: CheckBox
    private lateinit var showControls: CheckBox
    private lateinit var openDirectory: Button
    private lateinit var catalogButton: Button

    private var mapView: MapView? = null
    private var host: EncLayerHost? = null
    private var session: ChartSession? = null
    private var disposed = false
    private var styleLoaded = false
    private var loadingCatalog = true
    private var fitCatalogOnAttach = false
    private var cameraRequest = 0
    private val directoryPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null && !disposed) importCatalog(tree)
    }

    /** 准备海图会话，显示地图或本机 token 输入页。 */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setBackgroundColor(Color.rgb(237, 243, 247))
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }
        setContentView(root)
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        root.addView(panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        status = TextView(this).apply {
            setTextColor(Color.rgb(25, 49, 65))
            text = "准备本地海图…"
            // 中文提示切换成英文要素编号时，字体行高会变小。保留一行中文的高度，避免点选后地图移位。
            val unconstrained = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            measure(unconstrained, unconstrained)
            minHeight = measuredHeight
        }

        val stored = getPreferences(MODE_PRIVATE).getString(TOKEN_KEY, "").orEmpty()
        val token = stored.ifEmpty { BuildConfig.MAPBOX_ACCESS_TOKEN }
        if (validToken(token)) openMap(token) else showTokenEntry()

        val saved = savedImport()
        Thread({
            val restored = saved?.let { runCatching { SampleAssets.createSession(applicationContext, it) } }
            val result = restored?.takeIf { it.isSuccess }
                ?: runCatching { SampleAssets.createSession(applicationContext) }
            runOnUiThread {
                if (disposed) {
                    result.getOrNull()?.let { releaseSession(it, null, false) }
                    return@runOnUiThread
                }
                completeCatalog(result, showExtent = saved != null && restored?.isSuccess == true)
            }
        }, "enc-assets").start()
    }

    /** Mapbox 通过 Activity 生命周期解绑图层，再回收 JNI 会话。 */
    override fun onDestroy() {
        disposed = true
        super.onDestroy()
        session?.let { releaseSession(it, host, false) }
        session = null
    }

    /** 缺少公开 token 时显示设置页，样本加载仍可独立验证。 */
    private fun showTokenEntry() {
        val title = TextView(this).apply {
            text = "Mapbox 海图演示"
            textSize = 23f
            setTextColor(Color.rgb(25, 49, 65))
        }
        val description = TextView(this).apply { text = "打开在线底图需要 Mapbox 公开 token。" }
        val entry = EditText(this).apply {
            hint = "pk. 开头的公开 token"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val button = Button(this).apply {
            text = "打开底图"
            setOnClickListener {
                val token = entry.text.toString().trim()
                if (!validToken(token)) entry.error = "请输入以 pk. 开头的公开 token"
                else {
                    getPreferences(MODE_PRIVATE).edit().putString(TOKEN_KEY, token).apply()
                    openMap(token)
                }
            }
        }
        panel.addView(title)
        panel.addView(description)
        panel.addView(entry)
        panel.addView(button)
        panel.addView(status)
    }

    /** 初始化平面地图、显示控制和点击请求。 */
    private fun openMap(token: String) {
        MapboxOptions.accessToken = token
        panel.removeAllViews()
        val view = MapView(this, MapInitOptions(this, cameraOptions = sampleCamera(), styleUri = null))
        mapView = view
        root.addView(view, 0, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        view.gestures.updateSettings {
            rotateEnabled = false
            pitchEnabled = false
        }
        // 点选使用 Mapbox 自己的投影还原视图像素，避免奇数高度或分数像素密度下重复投影。
        view.gestures.addOnMapClickListener { point ->
            host?.requestPick(view.mapboxMap.pixelForCoordinate(point)) == true
        }
        view.mapboxMap.subscribeCameraChanged { host?.cancelPick() }
        view.mapboxMap.subscribeMapLoadingError { failure ->
            runOnUiThread { if (!disposed) status.text = "底图加载有误：${failure.message}" }
        }

        showChart = CheckBox(this).apply {
            text = "海图"
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                host?.setShown(checked)
                updateControlLayer()
                status.text = if (checked) "海图已显示" else "海图已隐藏"
            }
        }
        showControls = CheckBox(this).apply {
            text = "对位点"
            setOnCheckedChangeListener { _, checked ->
                host?.setControlPoints(checked)
                updateControlLayer()
            }
        }
        val center = Button(this).apply {
            text = "回到样本"
            setOnClickListener {
                cameraRequest++
                if (session?.imported != null) importCatalog(null)
                else view.mapboxMap.setCamera(sampleCamera())
            }
        }
        val options = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(showChart)
            addView(showControls)
            addView(center)
        }
        val catalogOptions = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        openDirectory = Button(this).apply {
            text = "打开海图目录"
            setOnClickListener { directoryPicker.launch(null) }
        }
        catalogButton = Button(this).apply {
            text = "图幅目录"
            setOnClickListener { showCatalog() }
        }
        catalogOptions.addView(openDirectory)
        catalogOptions.addView(catalogButton)
        panel.addView(options)
        panel.addView(catalogOptions)
        panel.addView(status)
        updateCatalogControls()
        loadStyle()
    }

    /** 上次成功导入的目录在应用私有空间，外部目录无需再次授权。 */
    private fun savedImport(): File? {
        val name = getPreferences(MODE_PRIVATE).getString(CATALOG_KEY, null) ?: return null
        if (!name.matches(Regex("charts-[A-Za-z0-9_-]+"))) return null
        return File(File(filesDir, "enc-imports"), name)
    }

    /** 在工作线程复制并验证目录。失败时仍可继续使用原来的图幅。 */
    private fun importCatalog(tree: Uri?) {
        if (loadingCatalog) return
        loadingCatalog = true
        updateCatalogControls()
        status.text = if (tree == null) "正在打开内置海图…" else "正在导入海图目录…"
        Thread({
            var staged: File? = null
            val result = runCatching {
                staged = tree?.let { ChartDirectoryImport.copy(applicationContext, it) }
                SampleAssets.createSession(applicationContext, staged)
            }
            if (result.isFailure) staged?.deleteRecursively()
            runOnUiThread {
                if (disposed) {
                    result.getOrNull()?.let { releaseSession(it, null, true) }
                    return@runOnUiThread
                }
                completeCatalog(result, showExtent = tree != null)
                if (tree == null && result.isSuccess) mapView?.mapboxMap?.setCamera(sampleCamera())
            }
        }, "enc-import").start()
    }

    /** 只有打开成功才替换图层和持久化目录。地图及相机继续由同一个 MapView 管理。 */
    private fun completeCatalog(result: Result<ChartSession>, showExtent: Boolean) {
        loadingCatalog = false
        result.onSuccess { next ->
            val previous = session
            val previousHost = host
            val style = mapView?.mapboxMap?.style
            if (style?.styleLayerExists(ENC_LAYER) == true) style.removeStyleLayer(ENC_LAYER)
            host = null
            session = next
            fitCatalogOnAttach = showExtent
            getPreferences(MODE_PRIVATE).edit().putString(CATALOG_KEY, next.imported?.name).apply()
            if (previous != null) releaseSession(previous, previousHost, previous.imported != next.imported)
            val errors = next.catalog.errors
            val warning = if (errors == 0) "" else " · $errors 个目录项有错误"
            status.text = "已加载 ${next.catalog.cells.size} 幅海图$warning"
            attachLayerWhenReady()
        }.onFailure {
            status.text = "海图目录打开失败：${it.message.orEmpty()}"
        }
        updateCatalogControls()
    }

    /** 旧会话停止读取后再清理应用私有的旧导入副本。 */
    private fun releaseSession(old: ChartSession, oldHost: EncLayerHost?, removeImport: Boolean) {
        val cleanup: () -> Unit = { if (removeImport) old.imported?.deleteRecursively() }
        if (oldHost != null) {
            oldHost.close(cleanup)
        } else {
            Thread({
                NativeEnc.destroy(old.handle)
                cleanup()
            }, "enc-release").start()
        }
    }

    /** 更新目录计数，让当前目录在导入另一个目录期间仍可查看。 */
    private fun updateCatalogControls() {
        if (!::openDirectory.isInitialized) return
        openDirectory.isEnabled = !loadingCatalog
        val count = session?.catalog?.cells?.size
        catalogButton.isEnabled = count != null
        catalogButton.text = count?.let { "图幅目录 ($it)" } ?: "图幅目录"
    }

    /** 浏览清单时保持当前视口，按定位或全览才移动相机。 */
    private fun showCatalog() {
        val current = session ?: return
        val cells = current.catalog.cells
        var selected = -1
        val title = if (current.imported == null) "内置海图" else "已导入海图"
        val warning = current.catalog.errors.takeIf { it > 0 }?.let { " · $it 项有错误" }.orEmpty()
        val dialog = AlertDialog.Builder(this)
            .setTitle("$title · ${cells.size} 幅$warning")
            .setSingleChoiceItems(cells.map(ChartCell::description).toTypedArray(), -1) { source, index ->
                selected = index
                (source as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = cells[index].bounds != null
            }
            .setPositiveButton("定位图幅") { _, _ -> cells.getOrNull(selected)?.let { locate(listOf(it)) } }
            .setNeutralButton("全览") { _, _ -> locate(cells) }
            .setNegativeButton("关闭", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
    }

    /** 按覆盖范围适配比例尺，地图仍按相机自动决定参考图幅。 */
    private fun locate(cells: List<ChartCell>) {
        val view = mapView ?: return
        if (disposed || !styleLoaded) return
        val bounds = cells.mapNotNull(ChartCell::bounds).reduceOrNull(ChartBounds::include) ?: return
        val corners = listOf(
            Point.fromLngLat(bounds.west, bounds.south.coerceIn(-85.05, 85.05)),
            Point.fromLngLat(bounds.east, bounds.north.coerceIn(-85.05, 85.05)),
        )
        val request = ++cameraRequest
        val current = session
        val padding = 24.0
        view.mapboxMap.cameraForCoordinates(
            coordinates = corners,
            camera = CameraOptions.Builder().bearing(0.0).pitch(0.0).build(),
            coordinatesPadding = EdgeInsets(padding, padding, padding, padding),
            maxZoom = null,
            offset = null,
        ) { camera ->
            if (!disposed && request == cameraRequest && session === current) view.mapboxMap.setCamera(camera)
        }
    }

    /** 样式就绪后固定投影，并注册图层和对位点源。 */
    private fun loadStyle() {
        val map = mapView?.mapboxMap ?: return
        styleLoaded = false
        map.loadStyle(Style.MAPBOX_STREETS) { style ->
            if (disposed) return@loadStyle
            style.setProjection(projection(ProjectionName.MERCATOR))
            val controls = FeatureCollection.fromFeatures(CONTROL_POINTS.map { Feature.fromGeometry(it) })
            style.addSource(geoJsonSource(CONTROL_SOURCE) { featureCollection(controls) })
            styleLoaded = true
            attachLayerWhenReady()
            updateControlLayer()
        }
    }

    /** 等样式和本地海图同时就绪后接管回调。 */
    private fun attachLayerWhenReady() {
        val view = mapView ?: return
        val current = session ?: return
        if (disposed || !styleLoaded) return
        val map = view.mapboxMap
        val style = map.style ?: return
        val layer = host ?: createHost(view, current.handle).also { host = it }
        if (!style.styleLayerExists(ENC_LAYER)) {
            style.addLayer(CustomLayer(ENC_LAYER, layer))
        }
        layer.setShown(showChart.isChecked)
        layer.setControlPoints(showControls.isChecked)
        updateControlLayer()
        map.triggerRepaint()
        if (fitCatalogOnAttach) {
            fitCatalogOnAttach = false
            view.post { if (session === current) locate(current.catalog.cells) }
        }
    }

    /** 原生像素与设备物理密度分别传给海图投影和图示。 */
    private fun createHost(view: MapView, handle: Long): EncLayerHost {
        val metrics = resources.displayMetrics
        val physicalDpi = metrics.xdpi.toDouble().takeIf { it.isFinite() && it > 0 } ?: metrics.densityDpi.toDouble()
        val realDisplay = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(realDisplay)
        val screenWidthPx = realDisplay.widthPixels.takeIf { it > 0 } ?: metrics.widthPixels
        return EncLayerHost(
            handle, metrics.density.toDouble(), physicalDpi, screenWidthPx * 25.4 / physicalDpi,
            repaint = { if (!disposed) view.mapboxMap.triggerRepaint() },
            displayMessage = { if (session?.handle == handle) status.text = it },
        )
    }

    /** 将 Mapbox 的空心圆放在海图十字上方。 */
    private fun updateControlLayer() {
        if (!styleLoaded) return
        val style = mapView?.mapboxMap?.style ?: return
        val visible = host != null && showChart.isChecked && showControls.isChecked
        val exists = style.styleLayerExists(CONTROL_LAYER)
        if (!visible && exists) style.removeStyleLayer(CONTROL_LAYER)
        if (visible && !exists) {
            style.addLayer(circleLayer(CONTROL_LAYER, CONTROL_SOURCE) {
                circleRadius(9.0)
                circleColor(Color.TRANSPARENT)
                circleStrokeColor(Color.rgb(217, 84, 27))
                circleStrokeWidth(2.0)
                visibility(Visibility.VISIBLE)
            })
        }
    }

    /** 以可点选沉船为样本视口中心，锁定初始朝向和倾角。 */
    private fun sampleCamera() = CameraOptions.Builder()
        .center(CONTROL_POINTS.first())
        .zoom(14.5)
        .bearing(0.0)
        .pitch(0.0)
        .build()

    /** 仅接受可放入客户端的公开 token。 */
    private fun validToken(token: String) = token.matches(Regex("pk\\.[A-Za-z0-9_.-]+"))

    /** 将布局距离转为屏幕像素。 */
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val TOKEN_KEY = "mapbox_public_token"
        const val CATALOG_KEY = "enc_import_directory"
        const val ENC_LAYER = "enc-overlay"
        const val CONTROL_SOURCE = "enc-control-points"
        const val CONTROL_LAYER = "enc-control-rings"
        val CONTROL_POINTS = listOf(
            Point.fromLngLat(-76.5779364, 39.2159234),
            Point.fromLngLat(-76.5810, 39.2170),
            Point.fromLngLat(-76.5748, 39.2138),
        )
    }
}

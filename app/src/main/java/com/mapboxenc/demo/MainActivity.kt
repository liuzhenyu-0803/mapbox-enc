// 演示 Mapbox 底图、S-57 海图叠加和已知坐标对位。
package com.mapboxenc.demo

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowInsets
import android.widget.Button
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
import com.mapbox.maps.plugin.scalebar.scalebar
import com.mapbox.maps.extension.style.layers.generated.lineLayer
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** 平板海图工作区、图幅会话和 Mapbox 相机的唯一持有者。 */
class MainActivity : ComponentActivity() {
    private lateinit var root: LinearLayout
    private lateinit var workspace: ChartWorkspace
    private lateinit var display: JSONObject
    private var displayPanel: DisplayPanel? = null
    private var frame: JSONObject? = null
    private var chartShown = true
    private var markersShown = false
    private var selectedId: String? = null
    private var pickId: Long? = null
    private var pickPoint: Point? = null
    private val outlines = Executors.newSingleThreadExecutor { Thread(it, "enc-outline") }
    @Volatile private var outlineRequest = 0
    private var previewing = false
    private var savedCamera: CameraOptions? = null
    private val physicalDpi by lazy {
        val metrics = resources.displayMetrics
        metrics.xdpi.toDouble().takeIf { it.isFinite() && it > 0 } ?: metrics.densityDpi.toDouble()
    }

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
        display = savedInstanceState?.getString("display")?.let { JSONObject(it) } ?: initialDisplay()
        chartShown = savedInstanceState?.getBoolean("shown", true) ?: true
        markersShown = savedInstanceState?.getBoolean("markers", false) ?: false
        selectedId = savedInstanceState?.getString("selected")
        savedInstanceState?.getDoubleArray("camera")?.let {
            savedCamera = CameraOptions.Builder().center(Point.fromLngLat(it[0], it[1])).zoom(it[2]).build()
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
                completeCatalog(result, showExtent = savedCamera == null && saved != null && restored?.isSuccess == true)
            }
        }, "enc-assets").start()
    }

    /** 旋转屏幕时恢复图面及设置，不把测试值写成下次冷启动的默认值。 */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("display", display.toString())
        outState.putBoolean("shown", chartShown)
        outState.putBoolean("markers", markersShown)
        outState.putString("selected", selectedId)
        mapView?.mapboxMap?.cameraState?.let {
            outState.putDoubleArray("camera", doubleArrayOf(it.center.longitude(), it.center.latitude(), it.zoom))
        }
    }

    /** Mapbox 通过 Activity 生命周期解绑图层，再回收 JNI 会话。 */
    override fun onDestroy() {
        disposed = true
        outlines.shutdownNow()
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
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(title)
            addView(description)
            addView(entry)
            addView(button)
        })
    }

    /** 单一 MapView 承载底图和海图，手势不经浮层转发。 */
    private fun openMap(token: String) {
        MapboxOptions.accessToken = token
        root.removeAllViews()
        val view = MapView(this, MapInitOptions(this, cameraOptions = savedCamera ?: sampleCamera(), styleUri = null))
        mapView = view
        workspace = ChartWorkspace(this, view, physicalDpi, ::showCatalog, ::showSettings, ::overview, ::clearPanel)
        root.addView(workspace, MATCH, MATCH)
        view.gestures.updateSettings {
            rotateEnabled = false
            pitchEnabled = false
        }
        view.scalebar.updateSettings { enabled = false }
        view.gestures.addOnMapClickListener { query(it) }
        view.gestures.addOnMapLongClickListener { query(it) }
        view.mapboxMap.subscribeCameraChanged { if (!disposed) workspace.moved() }
        view.mapboxMap.subscribeMapLoadingError { failure ->
            runOnUiThread { if (!disposed) workspace.notifyUser("底图加载有误：${failure.message}") }
        }
        updateHeader()
        loadStyle()
    }

    /** 使用 Mapbox 本身的逆投影配对屏幕像素与经纬度，保留最近一次请求。 */
    private fun query(point: Point): Boolean {
        val layer = host ?: return false
        if (!chartShown) return false
        val pixel = mapView?.mapboxMap?.pixelForCoordinate(point) ?: return false
        workspace.dismiss()
        pickId = layer.requestPick(pixel) ?: return false
        pickPoint = point
        workspace.mark(pixel)
        return true
    }

    /** 切换浮层时不允许过时的拾取结果再次打开详情卡。 */
    private fun clearPanel() {
        host?.cancelPick()
        pickId = null
        pickPoint = null
        displayPanel = null
        if (previewing) outline(null)
    }

    /** 显示设置直接作用于当前会话，切换图幅不会重置。 */
    private fun showSettings() {
        val panel = DisplayPanel(this, display) {
            host?.setDisplay(display.toString())
        }
        displayPanel = panel
        val chart = toggle("显示海图", chartShown) {
            chartShown = it
            host?.setShown(it)
            updateControlLayer()
            updateHeader()
        }
        val controls = toggle("对位点", markersShown) {
            markersShown = it
            host?.setControlPoints(it)
            updateControlLayer()
        }
        workspace.showDrawer(false, panel.content(chart, controls))
        updateHeader()
    }

    /** 已发布图面和要素详情是两类独立消息，加载提示不会覆盖用户选中的要素。 */
    private fun receive(message: String) {
        if (!message.startsWith("{")) {
            workspace.notifyUser(message)
            return
        }
        val data = JSONObject(message)
        when (data.getString("type")) {
            "frame" -> {
                frame = data
                updateHeader()
            }
            "pick" -> {
                val point = pickPoint ?: return
                if (data.getLong("id") != pickId) return
                pickId = null
                val items = data.getJSONArray("items")
                items.optJSONObject(0)?.optString("cellId")?.let { selectedId = it }
                workspace.showFeature(point, items)
            }
        }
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
        workspace.dismiss()
        loadingCatalog = true
        updateHeader()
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
            if (::workspace.isInitialized) workspace.dismiss()
            val previous = session
            val previousHost = host
            val style = mapView?.mapboxMap?.style
            if (style?.styleLayerExists(ENC_LAYER) == true) style.removeStyleLayer(ENC_LAYER)
            host = null
            session = next
            fitCatalogOnAttach = showExtent
            getPreferences(MODE_PRIVATE).edit().putString(CATALOG_KEY, next.imported?.name).apply()
            if (previous != null) releaseSession(previous, previousHost, previous.imported != next.imported)
            frame = null
            if (previous != null || next.catalog.cells.none { it.id == selectedId }) {
                selectedId = next.catalog.cells.singleOrNull()?.id
            }
            attachLayerWhenReady()
        }.onFailure {
            if (::workspace.isInitialized) workspace.notifyUser("海图目录打开失败：${it.message.orEmpty()}")
        }
        updateHeader()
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

    /** 目录只表示可选图幅，当前参考图幅和等深线由合成帧决定。 */
    private fun updateHeader() {
        if (!::workspace.isInitialized) return
        workspace.updateHeader(session?.catalog?.cells?.size ?: 0, loadingCatalog, chartShown,
            frame?.optString("reference"), frame?.optBoolean("overzoom") == true)
        displayPanel?.updateContours(frame?.optJSONArray("contours"), chartShown)
    }

    /** 打开目录后选中行只更新轮廓，定位按钮才收起目录并适配相机。 */
    private fun showCatalog() {
        val catalog = CatalogPanel(this, session, selectedId, onSelect = {
            selectedId = it.id
            outline(it.id)
        }, onLocate = {
            workspace.dismiss()
            locate(listOf(it))
        })
        workspace.showDrawer(true, catalog.content(open = {
            directoryPicker.launch(null)
        }, sample = {
            workspace.dismiss()
            cameraRequest++
            selectedId = null
            if (session?.imported != null || session == null) importCatalog(null)
            else mapView?.mapboxMap?.setCamera(sampleCamera())
        }))
        outline(selectedId)
    }

    /** 覆盖线按需生成，迅速切换行时只允许最后一个结果上图。 */
    private fun outline(cellId: String?) {
        val request = ++outlineRequest
        previewing = cellId != null
        val style = mapView?.mapboxMap?.style ?: return
        if (style.styleLayerExists(OUTLINE)) style.removeStyleLayer(OUTLINE)
        if (style.styleSourceExists(OUTLINE)) style.removeStyleSource(OUTLINE)
        val current = session ?: return
        if (cellId == null) return
        outlines.execute {
            if (request != outlineRequest) return@execute
            val geometry = NativeEnc.coverage(current.handle, cellId) ?: return@execute
            runOnUiThread {
                if (disposed || request != outlineRequest || current !== session) return@runOnUiThread
                val active = mapView?.mapboxMap?.style ?: return@runOnUiThread
                active.addSource(geoJsonSource(OUTLINE) { data(geometry) })
                active.addLayer(lineLayer(OUTLINE, OUTLINE) {
                    lineColor(Color.rgb(172, 88, 12))
                    lineWidth(2.0)
                })
            }
        }
    }

    /** 全览取消手动选择，但保留用户当前的显示参数。 */
    private fun overview() {
        selectedId = null
        session?.let { locate(it.catalog.cells) }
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
        val padding = dp(24).toDouble()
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
        val layer = host ?: createHost(view, current.handle).also {
            host = it
            it.setDisplay(display.toString())
        }
        if (!style.styleLayerExists(ENC_LAYER)) {
            style.addLayer(CustomLayer(ENC_LAYER, layer))
        }
        layer.setShown(chartShown)
        layer.setControlPoints(markersShown)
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
        val realDisplay = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(realDisplay)
        val screenWidthPx = realDisplay.widthPixels.takeIf { it > 0 } ?: metrics.widthPixels
        return EncLayerHost(
            handle, metrics.density.toDouble(), physicalDpi, screenWidthPx * 25.4 / physicalDpi,
            repaint = { if (!disposed) view.mapboxMap.triggerRepaint() },
            displayMessage = { if (!disposed && session?.handle == handle) receive(it) },
        )
    }

    /** 将 Mapbox 的空心圆放在海图十字上方。 */
    private fun updateControlLayer() {
        if (!styleLoaded) return
        val style = mapView?.mapboxMap?.style ?: return
        val visible = host != null && chartShown && markersShown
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
        const val OUTLINE = "enc-cell-outline"
        const val CONTROL_SOURCE = "enc-control-points"
        const val CONTROL_LAYER = "enc-control-rings"
        val CONTROL_POINTS = listOf(
            Point.fromLngLat(-76.5779364, 39.2159234),
            Point.fromLngLat(-76.5810, 39.2170),
            Point.fromLngLat(-76.5748, 39.2138),
        )
    }
}

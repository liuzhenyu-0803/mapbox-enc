# Mapbox Android 海图自定义图层

## 首版目标

在 Android Mapbox 底图中叠加本地 NOAA S-57 海图。使用桌面项目的巴尔的摩三幅验收样本 US3MD1AA、US5BALBA 和 US5BALBB，复用 `enc` 的读取、拼图和 GLES 绘制。采用平面 Mercator、正北向上、无倾斜和地形。海图图层覆盖底图的水陆面，图幅外及覆盖孔洞显示底图。[现有 SDK 的 Android 接入说明](../../../enc/docs/design/mapbox-android-layer.md)

首版验证选用 Mapbox `com.mapbox.maps:android-ndk27:11.36.1` 的 OpenGL 后端、NDK r27d 和 `arm64-v8a`。在线底图使用 Mapbox Streets。Android 应用保留一个 `MapView` 和一套相机。Kotlin 通过 `CustomLayerHost` 接收图层回调，经 JNI 调用原生海图层。同一个 Mapbox 渲染目标承载底图和海图，样式设置图层顺序。[Mapbox 原生图层示例](https://docs.mapbox.com/android/maps/examples/native-custom-layer/) · [Android SDK 安装说明](https://docs.mapbox.com/android/maps/guides/install/)

## 接入顺序

1. **验证自定义图层回调与对位。** 样式加载后注册 `enc-overlay`。画三个互不共线的经纬度控制点，用 Mapbox 的屏幕投影作对照，检查平移、缩放和不同像素密度下的偏差。校准时使用活动 GL 视口、回调经纬度及缩放值，并实测 Mapbox 逻辑像素和帧缓冲物理像素的换算。经历样式重载和前后台切换，复核图层是否恢复。
2. **接入海图数据和原生绘制。** Android CMake 通过显式的 `ENC_SDK_ROOT` 引入 `enc`，设置 `ENC_BUILD_PC=OFF`。JNI 共享库链接 `enc_gl` 及其传递依赖。为 Android 构建与 SDK 兼容的 GDAL，提供 S-57、PNG 和 GEOS，以及该构建所需的运行库。检查所有 arm64 原生库的依赖及 16 KB 对齐，随应用提供 S-57 字典、图示 XML 和图集。样本和缓存使用应用可读写的独立目录。[Android 16 KB 原生库要求](https://developer.android.com/guide/practices/page-sizes)
3. **完成样本叠加验证。** 用 `northUpMercatorView` 生成相机视口。串行工作线程选图并用自己的 EGL 上下文生成带缓冲边缘的透明纹理。Mapbox 渲染回调按当前相机合成最近一张就绪纹理。用 US5BALBA 验证第 6 版、更新 3，图外保留底图，「全部」档点选已知沉船 #352 返回本单元和 3.1 米水深。

## 平板工作区

顶栏常驻，地图上的目录、设置和要素详情互斥。图幅目录的选择和定位分别管理，预览轮廓在后台按需调用相邻 SDK 的 `sdk/gl/chart_geometry.h`，使用与拼图一致的覆盖并集和排除区规则。图形作为独立的 Mapbox 线图层显示，收起目录时撤销。图幅列表与地图渲染不共享可变几何。

冷启动沿用桌面版的日间、标准显示和文字避让。安全等深线与安全水深均为 8 米，浅水、深水等深线分别为 2 米和 15 米。Kotlin 以整套参数提交变更。工作线程在换色时刷新图集和文字颜色，旧参数在途帧不能替换新图。各单元实际安全等深线和参考图幅随合成帧返回。

普通注记和测深数字由 Android 系统字体度量，Canvas 生成字形覆盖率，原生层缓存文字纹理和测深图集。SDK 决定显示类别、文字分组、避让和测深配色。系统字体和物理 DPI 会影响字形、占位和换行。

## 后台重绘与纹理交接

大幅拖动移出纹理覆盖范围时可提前补画，视口停稳后按最终相机重绘。工作线程在 Mapbox 的 EGL 共享组中持有自己的上下文和离屏 FBO。Mapbox 用零超时栅栏检查收取新纹理，等待期间继续合成旧画面。一次提交一张新纹理，前台使用中的纹理在换帧前保持只读。[EGL 1.5 共享上下文](https://registry.khronos.org/EGL/specs/eglspec.1.5.pdf) · [Android Media3 跨上下文纹理](https://developer.android.com/reference/androidx/media3/effect/GlTextureFrame#fenceSync)

栅格瓦片适合缓存和分发固定影像。动态 S-57 瓦片化需要重新处理显示设置、符号跨瓦片及要素查询。当前方案可直接复用海图 SDK 的动态图示和点选。Mapbox 自定义栅格瓦片直接绘制回调也运行于其渲染线程。[Mapbox 栅格源](https://docs.mapbox.com/mapbox-gl-js/style-spec/sources/#raster) · [Mapbox 自定义栅格瓦片](https://docs.mapbox.com/android/maps/api/11.24.2/mapbox-maps-android/com.mapbox.maps/-custom-raster-source-tile-renderer/)

## 海图目录

Android 递归索引内置交换集或用户选择的目录。导入在后台把交换集复制到应用私有位置，完成校验后才替换图层，成功导入的目录在应用重启后继续使用。目录清单按 SDK 索引展示航海用途、编图比例尺和版本。用户在清单中明确选择定位或全览时调整相机。地图平移和缩放时由 SDK 自动选择相交图幅及参考尺度。[Android 系统目录选择器](https://developer.android.com/training/data-storage/shared/documents-files#grant-access-directory)

## 图层生命周期

| 回调 | 操作 |
| --- | --- |
| `initialize` | 以 Mapbox 当前 EGL 上下文创建共享工作上下文。 |
| `render` | 合成后台完成的纹理，保留图幅外的底图像素和宿主剪裁。 |
| `deinitialize` | 释放合成资源和已交付纹理，撤销工作会话。 |
| `contextLost` | 撤销旧会话和纹理句柄，等下次初始化重建。已解码海图可继续使用。 |

点选通过 Mapbox 的 `pixelForCoordinate` 取得地图左上角起算的像素。只有当前相机的离屏帧就绪后，才加上纹理的对称留边，将落点对齐像素中心，由工作线程查询该帧的实际笔迹。移动相机时取消待处理的屏幕点，通过请求号丢弃过期结果。详情卡使用与桌面同源的中英文类别表，保留海图原名和原始属性。

跨幅图示依赖共享 enc SDK 的 `42ce284` 或包含相同修复的版本，其中已包含 `08c19d1` 的窄扇区修复。SDK 按标位分配符号与注记，逐个测点分配测深数字。各图幅共用文字避让表，点选跨缝笔画仍返回源单元。线面保留各自的裁剪，有效覆盖并集限制点图示和注记。宿主仅在 Mapbox 渲染回调合成已完成的纹理。[Mapbox CustomLayerHost 接口](https://docs.mapbox.com/android/maps/api/latest/mapbox-maps-android/com.mapbox.maps/-custom-layer-host/)

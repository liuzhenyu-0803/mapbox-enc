# 任务清单

## 在 Mapbox Android 真机叠加本地 S-57 海图

- 类型：任务
- 状态：进行中
- 范围：单个 MapView，平面 Mercator，OpenGL 自定义图层。内置巴尔的摩三幅 NOAA 海图，支持导入本地 S-57 目录、浏览清单和定位图幅。
- 验收：跨图幅平移和缩放时自动选图、拼接及返回要素来源。三个控制点与 Mapbox 对位，图外和覆盖孔洞保留底图。确认前后台切换或样式重载后图层恢复。
- 下一步：已生成 r27d 调试 APK，继续在 arm64 真机复验样式重载、显示密度和内存。Android 注记和普通测深字形适配留待后续。[接入设计](../design/android-custom-layer.md) · [验证现场](progress.md)

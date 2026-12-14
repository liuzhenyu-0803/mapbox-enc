# Mapbox Android 海图 Demo

在 Mapbox Streets 底图上叠加本地 NOAA S-57 海图。默认打开巴尔的摩样本 `US3MD1AA`、`US5BALBA` 和 `US5BALBB`，按视口和比例尺自动选图、拼接。[接入设计](docs/design/android-custom-layer.md)

## 平板操作

- 单指拖动，双指开合缩放。右侧「＋」「−」按级缩放，「全览」显示整个目录的覆盖范围。右下角是视口比例尺。
- 「图幅目录」列出编图比例尺、航海用途、版次和更新号。点选图幅预览覆盖线，按「定位到图幅」才改变视口。「打开目录」通过系统文件选择器导入 S-57 交换集，「回到样本」恢复内置目录和样本位置。
- 「显示设置」可切换配色和显示类别，展开「更多图示与文字」管理符号、文字组及测量质量。水深参数可用加减键调整，也可点数值输入。阈值用米表示，测深标注单位可单独选择。对位点开关在面板底部。
- 轻触或长按图面查看坐标、来源单元和可用属性。命中多个要素时可下拉切换。点「查看原始属性」核对 S-57 字段。以样本中心为例，切到「全部」可查到 `US5BALBA` 的沉船 `WRECKS #352`，其 `VALSOU` 为 3.1 米。
- 打开目录或设置时地图保持原位，点「×」或按系统返回键收起浮层。移动地图会清除点选详情。

## 构建

项目依赖相邻的 `enc` 源码、Android SDK 35、Build Tools 36、CMake 3.22.1、NDK r27d，以及 Android arm64 的 GDAL。使用 PowerShell 在项目目录构建。

```powershell
.\tools\build-android-gdal.ps1
$env:GRADLE_USER_HOME = Join-Path $PWD '.gradle-user-home'
.\gradlew.bat :app:assembleDebug
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。可以在应用中输入 Mapbox 公开 token，或在本机的 `local.properties` 设置 `mapbox.accessToken`，供调试构建读取。

默认从相邻 `enc` 的测试归档打包三份完整交换集。若需自定义内置样本，可在 `local.properties` 设置 `enc.sampleDir`，指向包含 `.000` 及其相邻更新文件的目录，允许多级子目录。`enc.symbolsDir` 指向包含 `chartsymbols.xml` 和日、昏、夜图集的图示目录。

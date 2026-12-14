# Mapbox Android 海图 Demo

在 Mapbox Streets 底图上叠加本地 NOAA S-57 海图。默认打开巴尔的摩样本 `US3MD1AA`、`US5BALBA` 和 `US5BALBB`，按视口和比例尺自动选图、拼接。「图幅目录」提供航海用途、编图比例尺、版次和更新号，可从目录全览或定位选定图幅。点地图可查询要素及来源图幅。「打开海图目录」通过 Android 系统文件选择器导入本地 S-57 交换集，「回到样本」重新打开内置目录。[接入设计](docs/design/android-custom-layer.md)

## 构建

项目依赖相邻的 `enc` 源码、Android SDK 35、Build Tools 36、CMake 3.22.1、NDK r27d，以及 Android arm64 的 GDAL。使用 PowerShell 在项目目录构建。

```powershell
.\tools\build-android-gdal.ps1
$env:GRADLE_USER_HOME = Join-Path $PWD '.gradle-user-home'
.\gradlew.bat :app:assembleDebug
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。可以在应用中输入 Mapbox 公开 token，或在本机的 `local.properties` 设置 `mapbox.accessToken`，供调试构建读取。

默认从相邻 `enc` 的测试归档打包三份完整交换集。若需自定义内置样本，可在 `local.properties` 设置 `enc.sampleDir`，指向包含 `.000` 及其相邻更新文件的目录，允许多级子目录。`enc.symbolsDir` 指向包含 `chartsymbols.xml` 和日、昏、夜图集的图示目录。

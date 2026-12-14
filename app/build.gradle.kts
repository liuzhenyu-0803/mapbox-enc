// 构建 Android arm64 海图演示，并生成随 APK 分发的样本资源。
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localConfig = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use(::load)
}

// 环境或本机配置允许更换相邻 SDK、样本和目标依赖目录。
fun localValue(key: String, env: String) = providers.gradleProperty(key).orNull
    ?: localConfig.getProperty(key)
    ?: providers.environmentVariable(env).orNull

// 将本机配置值或默认路径解析为构建输入。
fun localPath(key: String, env: String, fallback: String) = rootProject.file(localValue(key, env) ?: fallback)

val encRoot = localPath("enc.sdkRoot", "ENC_SDK_ROOT", "../enc")
val dependencyPrefix = localPath("enc.dependencyPrefix", "ANDROID_DEPENDENCY_PREFIX", "build/android-deps/prefix")
val gdalConfig = localPath("enc.gdalConfig", "ANDROID_GDAL_CONFIG", dependencyPrefix.resolve("lib/cmake/gdal").path)
val sampleDirectory = localValue("enc.sampleDir", "ENC_SAMPLE_DIR")?.let { rootProject.file(it) }
val sampleArchives = listOf(
    encRoot.resolve("tests/data/quilt/US3MD1AA.zip"),
    encRoot.resolve("tests/data/updates/US5BALBA.zip"),
    encRoot.resolve("tests/data/quilt/US5BALBB.zip"),
)
val symbols = localPath("enc.symbolsDir", "ENC_S52_DATA_DIR", "D:/OpenCPN/s57data")
val gdalData = localPath("enc.gdalDataDir", "ENC_GDAL_DATA_DIR", dependencyPrefix.resolve("share/gdal").path)
val projData = localPath("enc.projDataDir", "ENC_PROJ_DATA_DIR", dependencyPrefix.resolve("share/proj").path)

val token = (localConfig.getProperty("mapbox.accessToken")
    ?: providers.environmentVariable("MAPBOX_ACCESS_TOKEN").orNull.orEmpty()).trim()
require(token.isEmpty() || token.matches(Regex("pk\\.[A-Za-z0-9_.-]+"))) {
    "mapbox.accessToken 必须留空或使用 Mapbox 的公开 token"
}

val symbolFiles = listOf("chartsymbols.xml", "rastersymbols-day.png", "rastersymbols-dusk.png", "rastersymbols-dark.png")
val dictionaryFiles = listOf("s57agencies.csv", "s57attributes.csv", "s57expectedinput.csv", "s57objectclasses.csv")
val generatedAssets = layout.buildDirectory.dir("generated/enc-assets")

val stageEncAssets by tasks.registering(Sync::class) {
    description = "将海图样本、S-52 图示及目标 GDAL 数据整理成 APK assets"
    into(generatedAssets)
    includeEmptyDirs = false
    if (sampleDirectory != null) {
        from(sampleDirectory) { into("enc/catalog") }
    } else {
        // 原样保留三个 NOAA 交换集，单元的更新链和附属文件放在同一目录。
        for (archive in sampleArchives) {
            from({ zipTree(archive) }) { into("enc/catalog/${archive.nameWithoutExtension}") }
        }
    }
    from(symbols) { include(symbolFiles); into("enc/s52") }
    from(gdalData) { include(dictionaryFiles); into("enc/gdal") }
    from(projData) { include("proj.db"); into("enc/proj") }
    doFirst {
        val missing = ((if (sampleDirectory == null) sampleArchives else emptyList())
            + symbolFiles.map(symbols::resolve)
            + dictionaryFiles.map(gdalData::resolve)
            + projData.resolve("proj.db")).filterNot { it.isFile }
        check(missing.isEmpty()) { "海图资源缺失：\n" + missing.joinToString("\n") }
        sampleDirectory?.let { directory ->
            check(directory.isDirectory && directory.walkTopDown().any { it.isFile && it.extension == "000" }) {
                "$directory 中没有 S-57 基础文件"
            }
        }
    }
}

android {
    namespace = "com.mapboxenc.demo"
    compileSdk = 35
    buildToolsVersion = "36.0.0"
    ndkVersion = providers.gradleProperty("enc.ndkVersion").orElse("27.3.13750724").get()

    defaultConfig {
        applicationId = "com.mapboxenc.demo"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        buildConfigField("String", "MAPBOX_ACCESS_TOKEN", "\"$token\"")
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                arguments(
                    "-DENC_SDK_ROOT=${encRoot.invariantSeparatorsPath}",
                    "-DGDAL_DIR=${gdalConfig.invariantSeparatorsPath}",
                    "-DCMAKE_PREFIX_PATH=${dependencyPrefix.invariantSeparatorsPath}",
                    // ENC 的 C++ 对象留在 JNI 库内，Mapbox 使用自身随包的运行库。
                    "-DANDROID_STL=c++_static",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                )
                targets("enc_android")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures { buildConfig = true }
    sourceSets.named("main") { assets.srcDir(generatedAssets) }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.configureEach {
    if (name == "mergeDebugAssets" || name == "mergeReleaseAssets") dependsOn(stageEncAssets)
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation("androidx.activity:activity:1.6.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.mapbox.maps:android-ndk27:11.36.1")
}

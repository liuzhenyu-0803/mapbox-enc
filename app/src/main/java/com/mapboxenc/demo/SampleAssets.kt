// 将 APK 的 ENC 样本与运行资源导入应用内部文件目录。
package com.mapboxenc.demo

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** APK 资源由 AssetManager 提供，S-57 和 GDAL 通过普通文件路径读取导出副本。 */
internal object SampleAssets {
    /** 打开独立目录，在索引校验通过后交付 JNI 会话。 */
    fun createSession(context: Context, imported: File? = null): ChartSession {
        val root = prepareAssets(context)
        val cache = File(context.cacheDir, "enc")
        check(cache.isDirectory || cache.mkdirs()) { "无法创建海图缓存目录" }
        val handle = NativeEnc.create(
            (imported ?: File(root, "catalog")).path,
            File(root, "s52").path,
            File(root, "gdal").path,
            cache.path,
        )
        check(handle != 0L) { "海图目录或图示资料初始化失败" }
        try {
            val summary = checkNotNull(NativeEnc.catalog(handle)) { "无法读取海图目录" }
            return ChartSession(handle, ChartCatalog.parse(summary), imported)
        } catch (failure: Exception) {
            NativeEnc.destroy(handle)
            throw failure
        }
    }

    /** 按 APK 安装时间保存内置资源，升级时切换到完整的新目录。 */
    @Synchronized
    private fun prepareAssets(context: Context): File {
        @Suppress("DEPRECATION")
        val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val assetRoot = File(context.filesDir, "enc-assets")
        val root = File(assetRoot, version.toString())
        val ready = File(root, ".ready")
        if (ready.isFile) return root
        if (root.exists()) check(root.deleteRecursively()) { "无法清理未完成的内置海图资源" }
        importAsset(context, "enc", root)
        ready.createNewFile()
        assetRoot.listFiles().orEmpty().filter { it != root }.forEach { it.deleteRecursively() }
        return root
    }

    /** 写完一个文件后再替换目标，以免留下只复制到一半的海图或更新包。 */
    private fun importAsset(context: Context, source: String, target: File) {
        val entries = context.assets.list(source).orEmpty()
        if (entries.isNotEmpty()) {
            check(target.isDirectory || target.mkdirs()) { "无法创建海图资源目录" }
            for (name in entries) importAsset(context, "$source/$name", File(target, name))
            return
        }
        val temporary = File.createTempFile("asset-", ".tmp", target.parentFile)
        try {
            context.assets.open(source).use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }
}

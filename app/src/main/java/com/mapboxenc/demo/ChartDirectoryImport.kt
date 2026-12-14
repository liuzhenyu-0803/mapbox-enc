// 将 Android 系统目录选择器授权的 S-57 交换集复制为 GDAL 可读取的普通文件。
package com.mapboxenc.demo

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.ArrayDeque
import java.util.Locale

/** 保留交换集的目录层级和文件名。导入完成后由调用方验证并切换当前目录。 */
internal object ChartDirectoryImport {
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)

    /** 将文档提供方的标识与导入目录内的目标路径关联。 */
    private data class Entry(val id: String, val target: File)

    /** 在工作线程复制一个独立的海图目录，失败时清理该次导入的文件。 */
    fun copy(context: Context, tree: Uri): File {
        require(tree.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(tree)) { "请选择海图目录" }
        val parent = Files.createDirectories(File(context.filesDir, "enc-imports").toPath())
        val target = Files.createTempDirectory(parent, "charts-").toFile()
        var complete = false
        try {
            val resolver = context.contentResolver
            val entries = collect(resolver, tree, target)
            check(entries.any { it.target.extension == "000" }) { "目录中未找到 S-57 基础海图（.000）" }
            for ((id, destination) in entries) {
                checkInterrupted()
                Files.createDirectories(checkNotNull(destination.parentFile).toPath())
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                val input = checkNotNull(resolver.openInputStream(uri)) { "无法读取 ${destination.name}" }
                input.use { source ->
                    Files.newOutputStream(destination.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                        .use { source.copyTo(it) }
                }
            }
            complete = true
            return target
        } finally {
            if (!complete) target.deleteRecursively()
        }
    }

    /** 每个子目录只查询一次。通过文档标识去重，避免目录引用成环。 */
    private fun collect(resolver: ContentResolver, tree: Uri, target: File): List<Entry> {
        val files = mutableListOf<Entry>()
        val root = DocumentsContract.getTreeDocumentId(tree)
        val seen = mutableSetOf(root)
        val pending = ArrayDeque<Entry>().apply { add(Entry(root, target)) }
        while (pending.isNotEmpty()) {
            checkInterrupted()
            val directory = pending.removeLast()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directory.id)
            resolver.query(children, columns, null, null, null).use { rows ->
                checkNotNull(rows) { "无法读取海图目录 ${directory.target.name}" }
                val idColumn = rows.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val nameColumn = rows.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                val typeColumn = rows.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                while (rows.moveToNext()) {
                    val name = checkNotNull(rows.getString(nameColumn)) { "海图目录包含未命名文档" }
                    if (rows.getString(typeColumn) == Document.MIME_TYPE_DIR) {
                        val entry = child(directory, rows.getString(idColumn), name)
                        if (seen.add(entry.id)) pending.add(entry)
                    } else if (isExchangeFile(name)) {
                        files.add(child(directory, rows.getString(idColumn), name))
                    }
                }
            }
        }
        return files
    }

    /** 保留基图、更新、交换集索引及标准文本和图像附件。 */
    private fun isExchangeFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return (ext.length == 3 && ext.all { it in '0'..'9' }) ||
            ext == "txt" || ext == "tif" || ext == "tiff" || name.equals("README", ignoreCase = true)
    }

    /** 文档显示名只能占一个路径段，避免写出本次导入目录。 */
    private fun child(directory: Entry, id: String?, name: String): Entry {
        check(!id.isNullOrEmpty()) { "海图目录包含缺少文件标识的文档" }
        check(name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name && '\u0000' !in name) {
            "海图目录包含无效文件名"
        }
        return Entry(id, File(directory.target, name))
    }

    /** 调用方中断后台任务时在下一个目录或文件之前退出。 */
    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("海图目录导入已中断")
    }
}

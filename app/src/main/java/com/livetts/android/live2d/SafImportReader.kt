package com.livetts.android.live2d

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.livetts.android.core.live2d.ImportChild
import com.livetts.android.core.live2d.ImportTreeReader
import java.io.IOException
import java.io.InputStream

/**
 * SAF 目录树（`ActivityResultContracts.OpenDocumentTree()` 返回的 tree Uri）→ [ImportTreeReader]。
 *
 * 直接用 Android 框架的 `DocumentsContract` + `ContentResolver`（不新增/不直接引用 DocumentFile 依赖）：
 *  - 用 tree Uri 的 tree document id 作为根，`DocumentsContract.buildChildDocumentsUriUsingTree` 逐层列出子项；
 *  - 子项只暴露 显示名 / 是否目录 / 大小，导入核心不会拿到或拼系统文件路径；
 *  - 打开文件用 `buildDocumentUriUsingTree(treeUri, docId)`，在授权树内解析（不会跨出用户所选的文件夹）。
 *
 * 只在导入期间临时读取授权（不申请持久化 URI 权限，也不把 SAF 目录当模型库根）：所有文件由
 * [com.livetts.android.core.live2d.Live2DImporter] 复制到库根 `<modelId>/` 后才生效。
 */
class SafImportReader(
    context: Context,
    private val treeUri: Uri,
) : ImportTreeReader {

    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)

    /** docId → 直接子项（同一目录只查一次；导入时的 plan 与 copy 两次读取共用）。 */
    private val childrenCache = HashMap<String, List<Child>>()

    private data class Child(
        val docId: String,
        val name: String,
        val isDirectory: Boolean,
        val size: Long,
    )

    private val rootName: String by lazy {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val name = runCatching {
            resolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        name?.trim()?.takeIf { it.isNotEmpty() } ?: "model"
    }

    override val treeName: String
        get() = rootName

    private fun queryChildren(parentDocId: String): List<Child> {
        childrenCache[parentDocId]?.let { return it }
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val cursor = resolver.query(uri, projection, null, null, null)
            ?: throw IOException("无法列出目录（content resolver 返回 null）")
        val out = ArrayList<Child>()
        cursor.use { c ->
            val idCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (c.moveToNext()) {
                val docId = if (idCol >= 0) c.getString(idCol) else null
                if (docId.isNullOrEmpty()) continue
                val name = if (nameCol >= 0) c.getString(nameCol) ?: "" else ""
                val mime = if (mimeCol >= 0) c.getString(mimeCol) else null
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (!isDir && sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else 0L
                out += Child(docId, name, isDir, size.coerceAtLeast(0L))
            }
        }
        childrenCache[parentDocId] = out
        return out
    }

    private fun resolveDir(relativeDir: String): String? {
        var cur = rootDocId
        if (relativeDir.isEmpty()) return cur
        for (seg in relativeDir.split('/')) {
            if (seg.isEmpty() || seg == "." || seg == "..") return null
            val next = runCatching { queryChildren(cur).firstOrNull { it.isDirectory && it.name == seg } }
                .getOrNull() ?: return null
            cur = next.docId
        }
        return cur
    }

    override fun children(relativeDir: String): List<ImportChild> {
        val dirDocId = resolveDir(relativeDir) ?: throw IOException("无法打开目录：$relativeDir")
        return queryChildren(dirDocId).map { c ->
            ImportChild(name = c.name, isDirectory = c.isDirectory, size = if (c.isDirectory) 0L else c.size)
        }
    }

    override fun open(relativePath: String): InputStream? {
        val parts = relativePath.split('/')
        if (parts.isEmpty() || parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        val parentDocId = resolveDir(parts.dropLast(1).joinToString("/")) ?: return null
        val leaf = parts.last()
        val doc = runCatching {
            queryChildren(parentDocId).firstOrNull { !it.isDirectory && it.name == leaf }
        }.getOrNull() ?: return null
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, doc.docId)
        return runCatching { resolver.openInputStream(uri) }.getOrNull()
    }
}

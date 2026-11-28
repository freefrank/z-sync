package com.z63.sync.data

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/** One file being written. Survives reconnects so a dropped transfer resumes at [written]. */
class OutputTarget(
    val uri: Uri,
    val finalName: String,
    private val finish: () -> Unit,
    private val discard: () -> Unit,
) {
    var written: Long = 0
    fun finishWrite() = finish()
    fun discardWrite() = discard()
}

/**
 * Writes downloaded files to the chosen [Destination].
 * - MediaStore: shows up in the gallery, needs no storage permission (Android 10+).
 * - SAF tree: any folder the user picked, names preserved exactly.
 */
class DestinationWriter(private val ctx: Context) {
    private val cr: ContentResolver = ctx.contentResolver
    private val dirCache = ConcurrentHashMap<String, Uri>()

    data class Existing(val uri: Uri, val size: Long)

    /** Subfolder path relative to the destination root, e.g. "2026-11-28/RAW". */
    fun subPath(settings: AppSettings, kind: FileKind?, captureDate: String): String {
        val parts = mutableListOf<String>()
        if (settings.separateByDate && captureDate.length >= 8) {
            parts += "${captureDate.substring(0, 4)}-${captureDate.substring(4, 6)}-${captureDate.substring(6, 8)}"
        }
        if (settings.separateByKind && kind != null) parts += kind.label
        return parts.joinToString("/")
    }

    /** Name as it will exist at the destination (MediaStore may need a canonical extension). */
    fun targetName(dest: Destination, name: String): String {
        if (dest is Destination.Tree) return name
        val ext = name.substringAfterLast('.', "").lowercase()
        if (mimeFor(ext) != null) return name
        // HIF is HEIF/HEVC; the media provider only keeps extensions it knows.
        if (ext == "hif") return name.substringBeforeLast('.') + ".HEIC"
        return name // unknown types go to Download/ with their original name
    }

    fun findExisting(dest: Destination, sub: String, name: String): Existing? = when (dest) {
        is Destination.Media -> findMedia(dest, sub, targetName(dest, name))
        is Destination.Tree -> findInTree(dest, sub, name)
    }

    fun create(dest: Destination, sub: String, name: String, captureMillis: Long?): OutputTarget = when (dest) {
        is Destination.Media -> createMedia(dest, sub, targetName(dest, name), captureMillis)
        is Destination.Tree -> createInTree(dest, sub, name)
    }

    /** Open for writing. When [append] is true the stream continues after already-written bytes. */
    fun open(target: OutputTarget, append: Boolean): OutputStream =
        cr.openOutputStream(target.uri, if (append) "wa" else "wt")
            ?: error("无法打开输出文件 ${target.finalName}")

    /** Free bytes at the destination, or -1 when it cannot be determined (non-primary SAF tree). */
    fun freeBytes(dest: Destination): Long = runCatching {
        val primary = when (dest) {
            is Destination.Media -> true
            is Destination.Tree -> DocumentsContract.getTreeDocumentId(Uri.parse(dest.uri)).startsWith("primary:")
        }
        if (primary) android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes else -1L
    }.getOrDefault(-1L)

    fun sizeOf(uri: Uri): Long = runCatching {
        cr.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
    }.getOrDefault(-1L)

    // ---------------------------------------------------------------- MediaStore

    private fun mimeFor(ext: String): String? = when (ext) {
        "hif", "heif" -> if (ext == "heif") "image/heif" else null
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }

    private fun collectionFor(mime: String): Uri = when {
        mime.startsWith("video/") -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        mime.startsWith("image/") -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }

    /** MIME for the gallery: known media types, HIF stored as HEIC, anything else as a download. */
    private fun mediaMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return mimeFor(ext) ?: if (ext == "heic") "image/heic" else "application/octet-stream"
    }

    private fun relPath(dest: Destination.Media, sub: String, mime: String): String {
        var base = dest.relativeDir.trim('/')
        // Non-media files (e.g. N-RAW .NEV) are not allowed under Pictures/; keep them in Download/.
        if (!mime.startsWith("image/") && !mime.startsWith("video/")) base = "Download/" + base.substringAfterLast('/')
        return (if (sub.isEmpty()) base else "$base/$sub") + "/"
    }

    private fun findMedia(dest: Destination.Media, sub: String, name: String): Existing? {
        val mime = mediaMime(name)
        val coll = collectionFor(mime)
        val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE)
        val sel = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        cr.query(coll, proj, sel, arrayOf(relPath(dest, sub, mime), name), null)?.use { c ->
            if (c.moveToFirst()) {
                val uri = Uri.withAppendedPath(coll, c.getLong(0).toString())
                return Existing(uri, c.getLong(1))
            }
        }
        return null
    }

    private fun createMedia(dest: Destination.Media, sub: String, name: String, captureMillis: Long?): OutputTarget {
        val mime = mediaMime(name)
        val coll = collectionFor(mime)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath(dest, sub, mime))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (captureMillis != null && (mime.startsWith("image/") || mime.startsWith("video/"))) {
                put(MediaStore.MediaColumns.DATE_TAKEN, captureMillis)
            }
        }
        val uri = cr.insert(coll, values) ?: error("MediaStore 拒绝创建 $name")
        return OutputTarget(
            uri, name,
            finish = {
                cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            },
            discard = { runCatching { cr.delete(uri, null, null) } },
        )
    }

    // ---------------------------------------------------------------- SAF tree

    private fun treeRoot(dest: Destination.Tree): Uri {
        val tree = Uri.parse(dest.uri)
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    }

    private data class Child(val uri: Uri, val isDir: Boolean, val size: Long)

    private fun findChild(tree: Uri, parent: Uri, name: String): Child? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        cr.query(children, proj, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) {
                    return Child(
                        DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)),
                        c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                        if (c.isNull(3)) -1 else c.getLong(3),
                    )
                }
            }
        }
        return null
    }

    @Synchronized
    private fun dir(dest: Destination.Tree, sub: String, create: Boolean): Uri? {
        val key = dest.uri + "|" + sub
        dirCache[key]?.let { return it }
        val tree = Uri.parse(dest.uri)
        var cur = treeRoot(dest)
        for (part in sub.split('/').filter { it.isNotEmpty() }) {
            val found = findChild(tree, cur, part)
            cur = when {
                found != null && found.isDir -> found.uri
                create -> DocumentsContract.createDocument(cr, cur, DocumentsContract.Document.MIME_TYPE_DIR, part)
                    ?: error("无法创建文件夹 $part")
                else -> return null
            }
        }
        dirCache[key] = cur
        return cur
    }

    private fun findInTree(dest: Destination.Tree, sub: String, name: String): Existing? {
        val parent = dir(dest, sub, create = false) ?: return null
        val c = findChild(Uri.parse(dest.uri), parent, name) ?: return null
        return if (c.isDir) null else Existing(c.uri, c.size)
    }

    private fun createInTree(dest: Destination.Tree, sub: String, name: String): OutputTarget {
        val tree = Uri.parse(dest.uri)
        val parent = dir(dest, sub, create = true)!!
        val partName = "$name.part"
        findChild(tree, parent, partName)?.let { runCatching { DocumentsContract.deleteDocument(cr, it.uri) } }
        val uri = DocumentsContract.createDocument(cr, parent, "application/octet-stream", partName)
            ?: error("无法创建 $partName")
        return OutputTarget(
            uri, name,
            finish = {
                // Never overwrite: a same-name file here is a different photo (dedup already
                // skipped identical ones), e.g. after the camera's file counter was reset.
                var final = name
                var n = 1
                while (findChild(tree, parent, final) != null) {
                    final = name.substringBeforeLast('.') + " ($n)." + name.substringAfterLast('.', "")
                    n++
                }
                DocumentsContract.renameDocument(cr, uri, final)
            },
            discard = { runCatching { DocumentsContract.deleteDocument(cr, uri) } },
        )
    }
}

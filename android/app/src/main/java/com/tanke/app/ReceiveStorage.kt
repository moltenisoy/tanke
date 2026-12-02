package com.tanke.app

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/** Writes received items to the chosen folder or the shared storage root. */
class ReceiveStorage(context: Context) {
    private val context = context.applicationContext
    companion object {
        private const val PREFS = "tanke_settings"
        private const val TREE_KEY = "receive_tree_uri"
        private const val MAX_ZIP_ENTRIES = 20_000
        private const val MAX_ZIP_UNCOMPRESSED_BYTES = 10_000_000_000L
        private const val MAX_ZIP_COMPRESSED_BYTES = 10_000_000_000L
        private const val MAX_ZIP_NESTED_DIRECTORIES = 64
    }

    private data class ZipBudget(var entries: Int = 0, var uncompressedBytes: Long = 0)

    private class DrainableZipInputStream(input: InputStream) : ZipInputStream(input) {
        fun drainToEnd() {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = this.`in`.read(buffer)
                if (count < 0) return
            }
        }
    }

    private class LimitedInputStream(input: InputStream, private val limit: Long) : FilterInputStream(input) {
        private var total = 0L
        override fun read(): Int {
            if (total >= limit) throw IllegalArgumentException("El ZIP supera el límite de entrada comprimida")
            val value = super.read()
            if (value >= 0) {
                total++
                if (total > limit) throw IllegalArgumentException("El ZIP supera el límite de entrada comprimida")
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || length > buffer.size - offset) throw IndexOutOfBoundsException()
            if (length == 0) return 0
            if (total >= limit) throw IllegalArgumentException("El ZIP supera el límite de entrada comprimida")
            val count = super.read(buffer, offset, minOf(length.toLong(), limit - total).toInt())
            if (count > 0) {
                total += count
                if (total > limit) throw IllegalArgumentException("El ZIP supera el límite de entrada comprimida")
            }
            return count
        }
    }

    @Synchronized
    fun setTree(uri: Uri, grantFlags: Int) {
        val modes = grantFlags and (
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        require(
            (modes and android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0 &&
                (modes and android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0
        ) {
            "El selector no concedió permisos de lectura y escritura para esa carpeta"
        }
        context.contentResolver.takePersistableUriPermission(uri, modes)
        val previous = treeUri()
        if (previous != null && previous != uri) {
            try {
                val oldPermission = context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == previous }
                val oldModes = (if (oldPermission?.isReadPermission == true) android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                    (if (oldPermission?.isWritePermission == true) android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                if (oldModes != 0) context.contentResolver.releasePersistableUriPermission(previous, oldModes)
            } catch (_: Exception) { }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(TREE_KEY, uri.toString()).apply()
    }

    fun treeUri(): Uri? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(TREE_KEY, null)?.let(Uri::parse)

    @Synchronized
    fun useStorageRoot() {
        val previous = treeUri()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TREE_KEY).apply()
        if (previous != null) {
            try {
                val permission = context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == previous }
                val modes = (if (permission?.isReadPermission == true) android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                    (if (permission?.isWritePermission == true) android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                if (modes != 0) context.contentResolver.releasePersistableUriPermission(previous, modes)
            } catch (_: Exception) { }
        }
    }

    fun receiveLocationLabel(): String {
        val tree = treeUri()
        if (tree != null) {
            val name = try {
                context.contentResolver.query(
                    treeRootDocument(tree),
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (_: Exception) { null }
            return name?.let { "Carpeta: $it" } ?: "La carpeta que elegiste"
        }
        return if (hasRootAccess()) "Raíz del almacenamiento interno"
        else "Raíz del almacenamiento interno (requiere acceso)"
    }

    fun hasRootAccess(): Boolean = if (Build.VERSION.SDK_INT >= 30) {
        Environment.isExternalStorageManager()
    } else {
        context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    @Synchronized
    fun saveFile(suggestedName: String, input: InputStream): String {
        val tree = treeUri()
        if (tree != null) {
            val parent = treeRootDocument(tree)
            val name = uniqueDocumentName(parent, safeName(suggestedName))
            val type = mimeType(name)
            var uri: Uri? = null
            try {
                val created = DocumentsContract.createDocument(context.contentResolver, parent, type, name)
                    ?: error("No se pudo crear el archivo en la carpeta elegida")
                uri = created
                context.contentResolver.openOutputStream(created, "w")?.use { output -> input.copyTo(output) }
                    ?: error("No se pudo escribir el archivo en la carpeta elegida")
                return name
            } catch (e: Exception) {
                uri?.let(::deleteDocumentQuietly)
                throw e
            }
        }

        val directory = fallbackDirectory()
        val file = createUniqueFile(directory, safeName(suggestedName))
        try {
            FileOutputStream(file).buffered().use { input.copyTo(it) }
            return file.absolutePath
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    @Synchronized
    fun extractZip(suggestedName: String, input: InputStream): String {
        val baseName = safeName(suggestedName.removeSuffixIgnoreCase(".zip")).ifBlank { "Carpeta recibida" }
        val tree = treeUri()
        val folderName: String
        val rootTree: Uri?
        val rootFile: File?
        if (tree != null) {
            val parent = treeRootDocument(tree)
            folderName = uniqueDocumentName(parent, baseName, directory = true)
            rootTree = DocumentsContract.createDocument(
                context.contentResolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, folderName
            ) ?: error("No se pudo crear la carpeta recibida")
            rootFile = null
        } else {
            val parent = fallbackDirectory()
            rootFile = createUniqueDirectory(parent, baseName)
            folderName = rootFile.name
            rootTree = null
        }

        try {
            DrainableZipInputStream(LimitedInputStream(input, MAX_ZIP_COMPRESSED_BYTES)).use { zip ->
                val budget = ZipBudget()
                while (true) {
                    val entry = zip.nextEntry ?: break
                    budget.entries++
                    require(budget.entries <= MAX_ZIP_ENTRIES) { "El ZIP contiene demasiadas entradas" }
                    val segments = safeZipSegments(entry.name)
                    var entryContentCopied = false
                    if (segments.isNotEmpty()) {
                        if (rootTree != null) extractTreeEntry(rootTree, segments, entry.isDirectory, zip, budget)
                        else extractFileEntry(rootFile!!, segments, entry.isDirectory, zip, budget)
                        entryContentCopied = !entry.isDirectory
                    }
                    // A directory entry can still contain compressed data in a malformed ZIP.
                    // Count and reject it too, instead of letting closeEntry inflate it unchecked.
                    if (!entryContentCopied) countZipEntry(zip, budget)
                    zip.closeEntry()
                }
                // ZipInputStream stops when it reaches the central directory. Drain its own
                // pushback stream so chunked HTTP trailers and length-limited bodies are
                // consumed and validated before the server reports success.
                zip.drainToEnd()
            }
            return if (tree != null) folderName else rootFile!!.absolutePath
        } catch (e: Exception) {
            if (rootTree != null) deleteTreeQuietly(rootTree) else rootFile?.deleteRecursively()
            throw e
        }
    }

    private fun extractTreeEntry(
        root: Uri,
        parts: List<String>,
        isDirectory: Boolean,
        zip: ZipInputStream,
        budget: ZipBudget
    ) {
        var parent = root
        parts.forEachIndexed { index, part ->
            val final = index == parts.lastIndex
            if (final && !isDirectory) {
                val name = uniqueDocumentName(parent, part)
                val uri = DocumentsContract.createDocument(context.contentResolver, parent, mimeType(name), name)
                    ?: error("No se pudo crear $name")
                context.contentResolver.openOutputStream(uri, "w")?.use { copyZipEntry(zip, it, budget) }
                    ?: error("No se pudo escribir $name")
            } else {
                parent = findOrCreateDirectory(parent, part)
            }
        }
    }

    private fun extractFileEntry(
        root: File,
        parts: List<String>,
        isDirectory: Boolean,
        zip: ZipInputStream,
        budget: ZipBudget
    ) {
        var parent = root
        parts.forEachIndexed { index, part ->
            val final = index == parts.lastIndex
            val destination = File(parent, part)
            if (final && !isDirectory) {
                val canonicalRoot = root.canonicalPath
                val canonicalParent = parent.canonicalPath
                require(canonicalParent == canonicalRoot || canonicalParent.startsWith(canonicalRoot + File.separator)) {
                    "El ZIP contiene una ruta no permitida"
                }
                val output = createUniqueFile(parent, part)
                require(output.canonicalPath.startsWith(canonicalRoot + File.separator)) {
                    "El ZIP contiene una ruta no permitida"
                }
                output.parentFile?.mkdirs()
                FileOutputStream(output).buffered().use { copyZipEntry(zip, it, budget) }
            } else {
                require(destination.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
                    "El ZIP contiene una ruta no permitida"
                }
                if (!destination.exists() && !destination.mkdir()) error("No se pudo crear ${destination.name}")
                require(destination.isDirectory) { "La ruta del ZIP no es una carpeta" }
                parent = destination
            }
        }
    }

    private fun findOrCreateDirectory(parent: Uri, name: String): Uri {
        val existing = childDocuments(parent).firstOrNull { it.second == name }
        if (existing != null) {
            require(existing.third == DocumentsContract.Document.MIME_TYPE_DIR) {
                "Ya existe un archivo con el nombre $name"
            }
            return existing.first
        }
        return DocumentsContract.createDocument(
            context.contentResolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name
        ) ?: error("No se pudo crear la carpeta $name")
    }

    private fun copyZipEntry(zip: ZipInputStream, output: OutputStream, budget: ZipBudget) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = zip.read(buffer)
            if (count < 0) return
            if (count == 0) continue
            require(count.toLong() <= MAX_ZIP_UNCOMPRESSED_BYTES - budget.uncompressedBytes) {
                "La carpeta supera el límite de 10 GB sin comprimir"
            }
            budget.uncompressedBytes += count.toLong()
            output.write(buffer, 0, count)
        }
    }

    private fun countZipEntry(zip: ZipInputStream, budget: ZipBudget) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = zip.read(buffer)
            if (count < 0) return
            if (count == 0) continue
            require(count.toLong() <= MAX_ZIP_UNCOMPRESSED_BYTES - budget.uncompressedBytes) {
                "La carpeta supera el límite de 10 GB sin comprimir"
            }
            budget.uncompressedBytes += count.toLong()
        }
    }

    private fun deleteTreeQuietly(folder: Uri) {
        try {
            for ((child, _, type) in childDocuments(folder)) {
                if (type == DocumentsContract.Document.MIME_TYPE_DIR) deleteTreeQuietly(child)
                else deleteDocumentQuietly(child)
            }
            deleteDocumentQuietly(folder)
        } catch (_: Exception) { }
    }

    private fun deleteDocumentQuietly(uri: Uri) {
        try { DocumentsContract.deleteDocument(context.contentResolver, uri) } catch (_: Exception) { }
    }

    private fun treeRootDocument(tree: Uri): Uri {
        val documentId = DocumentsContract.getTreeDocumentId(tree)
        return DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
    }

    private fun childDocuments(parent: Uri): List<Triple<Uri, String, String>> {
        val tree = treeUri() ?: return emptyList()
        val documentId = DocumentsContract.getDocumentId(parent)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        val result = mutableListOf<Triple<Uri, String, String>>()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val type = cursor.getString(2) ?: "application/octet-stream"
                result += Triple(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, type)
            }
        }
        return result
    }

    private fun uniqueDocumentName(parent: Uri, requested: String, directory: Boolean = false): String {
        val occupied = childDocuments(parent).map { it.second.lowercase(Locale.ROOT) }.toHashSet()
        return uniqueName(requested, occupied, directory)
    }

    @Suppress("DEPRECATION")
    private fun fallbackDirectory(): File {
        require(hasRootAccess()) { "Concede acceso al almacenamiento en Tanke para recibir en la raíz" }
        val directory = Environment.getExternalStorageDirectory()
        require(directory.isDirectory && directory.canWrite()) { "La raíz del almacenamiento interno no está disponible" }
        return directory
    }

    private fun createUniqueFile(parent: File, requested: String): File {
        var attempt = 1
        while (attempt <= 10_000) {
            val name = collisionName(requested, attempt)
            val candidate = File(parent, name)
            if (candidate.createNewFile()) return candidate
            if (!candidate.exists()) error("No se pudo crear el archivo recibido")
            attempt++
        }
        error("No se pudo crear un archivo único tras 10000 intentos")
    }

    private fun createUniqueDirectory(parent: File, requested: String): File {
        var attempt = 1
        while (attempt <= 10_000) {
            val candidate = File(parent, collisionName(requested, attempt))
            if (candidate.mkdir()) return candidate
            if (!candidate.exists()) error("No se pudo crear la carpeta recibida")
            attempt++
        }
        error("No se pudo crear una carpeta única tras 10000 intentos")
    }

    private fun collisionName(requested: String, attempt: Int): String {
        if (attempt == 1) return requested
        val dot = requested.lastIndexOf('.')
        val stem = if (dot > 0) requested.substring(0, dot) else requested
        val extension = if (dot > 0) requested.substring(dot) else ""
        return "$stem ($attempt)$extension"
    }

    private fun uniqueName(requested: String, occupied: Set<String>, directory: Boolean): String {
        val normalized = occupied.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        if (requested.lowercase(Locale.ROOT) !in normalized) return requested
        if (directory) {
            var index = 2
            while ("$requested ($index)".lowercase(Locale.ROOT) in normalized) index++
            return "$requested ($index)"
        }
        val dot = requested.lastIndexOf('.')
        val stem = if (dot > 0) requested.substring(0, dot) else requested
        val extension = if (dot > 0) requested.substring(dot) else ""
        var index = 2
        while ("$stem ($index)$extension".lowercase(Locale.ROOT) in normalized) index++
        return "$stem ($index)$extension"
    }

    private fun safeZipSegments(raw: String): List<String> {
        val normalized = raw.replace('\\', '/')
        require(!normalized.startsWith('/') && !Regex("^[A-Za-z]:").containsMatchIn(normalized)) {
            "El ZIP contiene una ruta absoluta no permitida"
        }
        val parts = normalized.split('/').filter { it.isNotBlank() }
        require(parts.none { it == "." || it == ".." }) { "El ZIP contiene una ruta relativa no permitida" }
        require(parts.size <= MAX_ZIP_NESTED_DIRECTORIES && normalized.toByteArray(Charsets.UTF_8).size <= 4096) {
            "El ZIP contiene una ruta demasiado larga o demasiados directorios anidados"
        }
        return parts.map(::safeName)
    }

    private fun safeName(name: String): String {
        val cleaned = name.replace(Regex("[\\x00-\\x1F\\\\/:*?\"<>|]"), "_")
            .trim().trimEnd('.', ' ')
        return when (cleaned) {
            "", ".", ".." -> "Archivo recibido"
            else -> limitUtf8(cleaned, 240).ifBlank { "Archivo recibido" }
        }
    }

    private fun limitUtf8(value: String, maxBytes: Int): String {
        val result = StringBuilder()
        var index = 0
        var bytes = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val piece = String(Character.toChars(codePoint))
            val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
            if (bytes + pieceBytes > maxBytes) break
            result.appendCodePoint(codePoint)
            bytes += pieceBytes
            index += Character.charCount(codePoint)
        }
        return result.toString()
    }

    private fun mimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun String.removeSuffixIgnoreCase(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this
}

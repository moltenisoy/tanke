package com.tanke.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TransferSender(context: Context) {
    private val context = context.applicationContext
    @Volatile private var activeConnection: HttpURLConnection? = null
    @Volatile private var activeInput: InputStream? = null
    companion object {
        private const val MAX_ZIP_ENTRIES = 20_000
        private const val MAX_ZIP_UNCOMPRESSED_BYTES = 10_000_000_000L
        private const val MAX_ZIP_PATH_SEGMENTS = 64
        private const val MAX_ZIP_PATH_BYTES = 4096
        private const val MAX_RESPONSE_BYTES = 64 * 1024
    }

    private data class ZipBudget(var entries: Int = 0, var uncompressedBytes: Long = 0)

    fun cancelActiveTransfer() {
        try { activeInput?.close() } catch (_: Exception) { }
        activeConnection?.disconnect()
    }

    fun displayName(uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.let { return sanitizeName(it) }
            }
        } catch (_: Exception) { }
        return sanitizeName(uri.lastPathSegment?.substringAfterLast('/') ?: "Archivo")
    }

    fun sendFile(peer: TankePeer, uri: Uri, name: String, onProgress: (String) -> Unit): String {
        val input = context.contentResolver.openInputStream(uri) ?: error("No se pudo abrir $name")
        input.use { stream -> return post(peer, "/upload", name, stream, null, name, onProgress) }
    }

    fun sendFolder(peer: TankePeer, tree: Uri, onProgress: (String) -> Unit): String {
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val folderName = queryDocumentName(root) ?: "Carpeta"
        val archiveName = "${sanitizeName(folderName)}.zip"
        val archive = File.createTempFile("tanke-send-", ".zip", context.cacheDir)
        try {
            onProgress("Preparando $folderName…")
            ZipOutputStream(FileOutputStream(archive).buffered()).use { zip ->
                val visited = HashSet<String>()
                zipChildren(tree, root, "", zip, visited, 0, ZipBudget(), onProgress)
            }
            onProgress("Enviando $archiveName…")
            FileInputStream(archive).buffered().use { input ->
                return post(peer, "/upload-zip", archiveName, input, archive.length(), archiveName, onProgress)
            }
        } finally {
            archive.delete()
        }
    }

    private fun zipChildren(
        tree: Uri,
        folder: Uri,
        prefix: String,
        zip: ZipOutputStream,
        visited: MutableSet<String>,
        depth: Int,
        budget: ZipBudget,
        onProgress: (String) -> Unit
    ) {
        require(depth <= MAX_ZIP_PATH_SEGMENTS) { "La carpeta tiene demasiados niveles" }
        val folderId = DocumentsContract.getDocumentId(folder)
        // Detección de ciclo real: solo se considera ciclo si la carpeta está en la ruta actual.
        require(visited.add(folderId)) { "La carpeta contiene un ciclo" }
        try {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val resolver = context.contentResolver
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val siblingNames = HashSet<String>()
                while (cursor.moveToNext()) {
                    ensureNotCancelled()
                    val id = cursor.getString(0) ?: continue
                    val name = uniqueZipName(sanitizeName(cursor.getString(1) ?: "Archivo"), siblingNames)
                    val mime = cursor.getString(2) ?: "application/octet-stream"
                    val relative = if (prefix.isEmpty()) name else "$prefix/$name"
                    require(relative.toByteArray(StandardCharsets.UTF_8).size <= MAX_ZIP_PATH_BYTES) { "La ruta de la carpeta es demasiado larga" }
                    require(relative.count { it == '/' } + 1 <= MAX_ZIP_PATH_SEGMENTS) { "La carpeta tiene demasiados niveles" }
                    budget.entries++
                    require(budget.entries <= MAX_ZIP_ENTRIES) { "La carpeta contiene demasiadas entradas" }
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        zip.putNextEntry(ZipEntry("$relative/"))
                        zip.closeEntry()
                        zipChildren(tree, uri, relative, zip, visited, depth + 1, budget, onProgress)
                    } else {
                        onProgress("Preparando $relative…")
                        zip.putNextEntry(ZipEntry(relative))
                        try {
                            val source = resolver.openInputStream(uri) ?: error("No se pudo abrir $relative")
                            source.use { copyFileToZip(it, zip, budget) }
                        } finally {
                            zip.closeEntry()
                        }
                    }
                }
            } ?: error("No se pudo leer el contenido de la carpeta")
        } finally {
            visited.remove(folderId)
        }
    }

    private fun queryDocumentName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) { null }
    }

    private fun copyFileToZip(input: java.io.InputStream, zip: ZipOutputStream, budget: ZipBudget) {
        activeInput = input
        val buffer = ByteArray(64 * 1024)
        try {
            while (true) {
                ensureNotCancelled()
                val count = input.read(buffer)
                if (count < 0) return
                if (count == 0) continue
                require(count.toLong() <= MAX_ZIP_UNCOMPRESSED_BYTES - budget.uncompressedBytes) {
                    "La carpeta supera el límite de 10 GB sin comprimir"
                }
                budget.uncompressedBytes += count.toLong()
                zip.write(buffer, 0, count)
            }
        } finally {
            if (activeInput === input) activeInput = null
        }
    }

    private fun post(
        peer: TankePeer,
        route: String,
        name: String,
        input: java.io.InputStream,
        length: Long?,
        label: String,
        onProgress: (String) -> Unit
    ): String {
        val encoded = URLEncoder.encode(name, StandardCharsets.UTF_8.name())
        val connection = (URL("http://${peer.address}:${peer.port}$route?name=$encoded").openConnection(Proxy.NO_PROXY) as HttpURLConnection)
        connection.requestMethod = "POST"
        connection.connectTimeout = 10_000
        connection.readTimeout = 120_000
        connection.instanceFollowRedirects = false
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/octet-stream")
        if (length != null) connection.setFixedLengthStreamingMode(length) else connection.setChunkedStreamingMode(128 * 1024)
        activeConnection = connection
        activeInput = input
        try {
            ensureNotCancelled()
            connection.outputStream.use { output ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                var lastReport = 0L
                while (true) {
                    ensureNotCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    copied += read
                    if (copied - lastReport >= 1024 * 1024) {
                        val detail = if (length != null && length > 0) "${copied / 1_048_576} / ${length / 1_048_576} MB" else "${copied / 1_048_576} MB"
                        onProgress("Enviando $label: $detail")
                        lastReport = copied
                    }
                }
            }
            val status = connection.responseCode
            val response = try {
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                readResponseBody(stream)
            } catch (_: Exception) { "" }
            if (status !in 200..299) error("${peer.name} respondió HTTP $status${if (response.isNotBlank()) ": $response" else ""}")
            onProgress("Envío completado: $label")
            return response
        } finally {
            if (activeInput === input) activeInput = null
            activeConnection = null
            connection.disconnect()
        }
    }

    private fun ensureNotCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("El envío fue cancelado")
    }

    private fun readResponseBody(input: InputStream?): String {
        if (input == null) return ""
        val body = ByteArrayOutputStream()
        input.use { stream ->
            val buffer = ByteArray(8 * 1024)
            while (body.size() < MAX_RESPONSE_BYTES) {
                val requestSize = minOf(buffer.size, MAX_RESPONSE_BYTES - body.size())
                val count = stream.read(buffer, 0, requestSize)
                if (count < 0) break
                if (count > 0) body.write(buffer, 0, count)
            }
        }
        val text = String(body.toByteArray(), StandardCharsets.UTF_8)
        return if (body.size() == MAX_RESPONSE_BYTES) "$text…" else text
    }

    private fun sanitizeName(name: String): String = name
        .replace(Regex("[\\x00-\\x1F\\\\/:*?\"<>|]"), "_")
        .trim().trimEnd('.', ' ')
        .ifBlank { "Archivo" }
        .let { limitUtf8(it, 240) }

    private fun uniqueZipName(requested: String, used: MutableSet<String>): String {
        if (used.add(requested.lowercase(Locale.ROOT))) return requested
        val dot = requested.lastIndexOf('.')
        val stem = if (dot > 0) requested.substring(0, dot) else requested
        val extension = if (dot > 0) requested.substring(dot) else ""
        var index = 2
        while (true) {
            val candidate = "$stem ($index)$extension"
            if (used.add(candidate.lowercase(Locale.ROOT))) return candidate
            index++
        }
    }

    private fun limitUtf8(value: String, maxBytes: Int): String {
        val result = StringBuilder()
        var index = 0
        var bytes = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val piece = String(Character.toChars(codePoint))
            val pieceBytes = piece.toByteArray(StandardCharsets.UTF_8).size
            if (bytes + pieceBytes > maxBytes) break
            result.appendCodePoint(codePoint)
            bytes += pieceBytes
            index += Character.charCount(codePoint)
        }
        return result.toString().ifBlank { "Archivo" }
    }
}

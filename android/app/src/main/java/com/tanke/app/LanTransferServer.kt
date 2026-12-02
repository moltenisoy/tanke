package com.tanke.app

import android.content.Context
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private fun isHttpTokenCharacter(character: Char): Boolean =
    character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' ||
        "!#\$%&'*+-.^_`|~".contains(character)

private const val MAX_HTTP_HEADER_BYTES = 32 * 1024
private const val MAX_HTTP_HEADER_COUNT = 100

class LanTransferServer(
    context: Context,
    private val storage: ReceiveStorage,
    private val onMessage: (String) -> Unit
) {
    companion object {
        const val HTTP_PORT = 39877
        const val MAX_UPLOAD_BYTES = 10_000_000_000L
    }

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val workers = ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(8))
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var serverSocket: ServerSocket? = null
    // Se expone ANDROID_ID a los peers de la LAN para identificar el dispositivo.
    // Es un identificador local no sensible; si se prefiere, puede reemplazarse por un hash.
    val deviceId: String = Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        ?.replace("|", "")?.take(64)?.takeIf { it.isNotBlank() } ?: "android-${System.currentTimeMillis()}"
    val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        .replace("|", " ").replace(Regex("[\\r\\n]"), " ").take(80).ifBlank { "Android" }

    fun start() {
        if (stopped.get()) return
        if (!running.compareAndSet(false, true)) return
        val server = try { ServerSocket() }
        catch (e: Exception) {
            running.set(false)
            throw e
        }
        try {
            server.reuseAddress = true
            server.bind(java.net.InetSocketAddress(java.net.InetAddress.getByName("0.0.0.0"), HTTP_PORT), 50)
            serverSocket = server
        } catch (e: Exception) {
            running.set(false)
            try { server.close() } catch (_: Exception) { }
            throw e
        }
        try {
            Thread({ acceptLoop(server) }, "tanke-http-server").apply { isDaemon = true; start() }
        } catch (e: Exception) {
            running.set(false)
            serverSocket = null
            try { server.close() } catch (_: Exception) { }
            throw e
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        try {
            while (running.get()) {
                val client = try { server.accept() } catch (e: Exception) {
                    if (running.get()) {
                        try { onMessage("No se pudo aceptar una conexión de Tanke: ${e.message ?: "red"}") } catch (_: Exception) { }
                        try { Thread.sleep(250) } catch (_: InterruptedException) { return }
                    }
                    continue
                }
                clients.add(client)
                if (!running.get()) {
                    clients.remove(client)
                    try { client.close() } catch (_: Exception) { }
                    break
                }
                try { workers.execute { handle(client) } }
                catch (_: RejectedExecutionException) {
                    clients.remove(client)
                    try {
                        client.use { busy ->
                            respond(BufferedOutputStream(busy.getOutputStream()), 503, "Service Unavailable", "El receptor está ocupado; vuelve a intentarlo.")
                        }
                    } catch (_: Exception) { }
                }
            }
        } finally {
            if (serverSocket === server) serverSocket = null
            try { server.close() } catch (_: Exception) { }
            running.set(false)
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) { }
        for (client in clients) {
            try { client.close() } catch (_: Exception) { }
        }
        workers.shutdownNow()
    }

    private fun handle(client: Socket) {
        try { client.use { socket ->
            socket.soTimeout = 120_000
            val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream())
            try {
                val requestLine = readLine(input) ?: return
                val pieces = requestLine.split(' ', limit = 3)
                if (pieces.size != 3 || pieces[0].isBlank() || pieces[1].isBlank() || pieces[2] !in setOf("HTTP/1.0", "HTTP/1.1")) {
                    respond(output, 400, "Bad Request", "Invalid request")
                    return
                }
                val method = pieces[0].uppercase(Locale.ROOT)
                val target = pieces[1]
                if (target.any { it.code <= 0x20 || it.code >= 0x7f }) {
                    respond(output, 400, "Bad Request", "Malformed request target")
                    return
                }
                val headers = mutableMapOf<String, String>()
                var headerBytes = 0
                var headerCount = 0
                while (true) {
                    val line = readLine(input) ?: throw java.io.EOFException("Incomplete HTTP headers")
                    headerBytes += line.toByteArray(StandardCharsets.ISO_8859_1).size + 2
                    if (headerBytes > MAX_HTTP_HEADER_BYTES || ++headerCount > MAX_HTTP_HEADER_COUNT) {
                        respond(output, 431, "Request Header Fields Too Large", "Request headers are too large")
                        return
                    }
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon <= 0 || line[0] == ' ' || line[0] == '\t') {
                        respond(output, 400, "Bad Request", "Malformed request header")
                        return
                    }
                    val key = line.substring(0, colon).trim()
                    if (key.isEmpty() || key.any { !isHttpTokenCharacter(it) }) {
                        respond(output, 400, "Bad Request", "Malformed request header")
                        return
                    }
                    val value = line.substring(colon + 1).trim()
                    if (value.any { (it.code < 0x20 && it != '\t') || it.code == 0x7f }) {
                        respond(output, 400, "Bad Request", "Malformed request header")
                        return
                    }
                    val normalizedKey = key.lowercase(Locale.ROOT)
                    if (headers.putIfAbsent(normalizedKey, value) != null) {
                        respond(output, 400, "Bad Request", "Duplicate request header")
                        return
                    }
                }

                if (method == "GET" && target.substringBefore('?') == "/info") {
                    val json = JSONObject().put("id", deviceId).put("name", deviceName).put("platform", "Android ${Build.VERSION.RELEASE}")
                    respond(output, 200, "OK", json.toString(), "application/json; charset=utf-8")
                    return
                }
                if (method != "POST") {
                    respond(output, 404, "Not Found", "Unknown endpoint")
                    return
                }
                val route = target.substringBefore('?')
                if (route != "/upload" && route != "/upload-zip") {
                    respond(output, 404, "Not Found", "Unknown endpoint")
                    return
                }
                val name = queryParameter(target, "name")?.takeIf { it.isNotBlank() } ?: "Archivo recibido"
                val transferEncoding = headers["transfer-encoding"]
                if (transferEncoding != null && headers.containsKey("content-length")) {
                    respond(output, 400, "Bad Request", "Conflicting request body length headers")
                    return
                }
                if (transferEncoding != null && !transferEncoding.equals("chunked", ignoreCase = true)) {
                    respond(output, 501, "Not Implemented", "Unsupported transfer encoding")
                    return
                }
                val expectation = headers["expect"]
                if (expectation != null && !expectation.equals("100-continue", ignoreCase = true)) {
                    respond(output, 417, "Expectation Failed", "Unsupported expectation")
                    return
                }
                if (expectation?.equals("100-continue", ignoreCase = true) == true) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    output.flush()
                }
                val body = requestBody(input, headers) ?: run {
                    respond(output, 411, "Length Required", "Missing request body length")
                    return
                }
                val saved = if (route == "/upload-zip") storage.extractZip(name, body) else storage.saveFile(name, body)
                onMessage(if (route == "/upload-zip") "Carpeta recibida: $saved" else "Archivo recibido: $saved")
                respond(output, 200, "OK", JSONObject().put("ok", true).put("saved", saved).toString(), "application/json; charset=utf-8")
            } catch (e: Exception) {
                val internalMessage = e.message ?: "Error al recibir el archivo"
                onMessage("Error de recepción: $internalMessage")
                try { respond(output, 400, "Bad Request", "No se pudo completar la recepción") } catch (_: Exception) { }
            }
        } } finally {
            clients.remove(client)
        }
    }

    private fun requestBody(input: InputStream, headers: Map<String, String>): InputStream? {
        if (headers["transfer-encoding"] != null) {
            return ChunkedBodyInputStream(input, MAX_UPLOAD_BYTES)
        }
        val rawLength = headers["content-length"] ?: return null
        if (rawLength.isEmpty() || rawLength.any { it !in '0'..'9' }) {
            throw IllegalArgumentException("Invalid Content-Length")
        }
        val length = rawLength.toLongOrNull() ?: throw IllegalArgumentException("Content-Length is too large")
        require(length in 0..MAX_UPLOAD_BYTES) { "El tamaño del envío supera el límite permitido" }
        return LimitedBodyInputStream(input, length)
    }

    private fun queryParameter(target: String, key: String): String? {
        val query = target.substringAfter('?', "")
        for (part in query.split('&')) {
            val separator = part.indexOf('=')
            val rawKey = if (separator < 0) part else part.substring(0, separator)
            if (URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name()) == key) {
                val value = if (separator < 0) "" else part.substring(separator + 1)
                return URLDecoder.decode(value, StandardCharsets.UTF_8.name())
            }
        }
        return null
    }

    private fun respond(
        output: BufferedOutputStream,
        status: Int,
        reason: String,
        message: String,
        contentType: String = "text/plain; charset=utf-8"
    ) {
        val bytes = message.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ByteArray(8192)
        var used = 0
        while (used <= bytes.size) {
            val value = input.read()
            if (value < 0) {
                if (used == 0) return null
                throw java.io.EOFException("Incomplete HTTP line")
            }
            if (value == '\r'.code) {
                if (input.read() != '\n'.code) throw IllegalArgumentException("HTTP lines must end with CRLF")
                return String(bytes, 0, used, StandardCharsets.ISO_8859_1)
            }
            if (value == '\n'.code) throw IllegalArgumentException("HTTP lines must end with CRLF")
            if (used == bytes.size) throw IllegalArgumentException("HTTP header line is too long")
            bytes[used++] = value.toByte()
        }
        throw IllegalArgumentException("HTTP header line is too long")
    }

    private class LimitedBodyInputStream(private val source: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val value = source.read()
            if (value < 0) throw java.io.EOFException("El envío se interrumpió")
            remaining--
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || length > buffer.size - offset) throw IndexOutOfBoundsException()
            if (length == 0) return 0
            if (remaining <= 0) return -1
            val read = source.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (read < 0) throw java.io.EOFException("El envío se interrumpió")
            remaining -= read
            return read
        }
    }

    private class ChunkedBodyInputStream(private val source: InputStream, private val maxBytes: Long = MAX_UPLOAD_BYTES) : InputStream() {
        private var remaining = 0L
        private var finished = false
        private var totalReceived = 0L

        override fun read(): Int {
            val buffer = ByteArray(1)
            val count = read(buffer, 0, 1)
            return if (count < 0) -1 else buffer[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || length > buffer.size - offset) throw IndexOutOfBoundsException()
            if (length == 0) return 0
            if (finished) return -1
            if (remaining == 0L) nextChunk()
            if (finished) return -1
            val amount = minOf(length.toLong(), remaining).toInt()
            val count = source.read(buffer, offset, amount)
            if (count < 0) throw java.io.EOFException("El envío se interrumpió")
            remaining -= count
            totalReceived += count
            if (totalReceived > maxBytes) throw IllegalArgumentException("El tamaño del envío supera el límite permitido")
            if (remaining == 0L) consumeCrlf()
            return count
        }

        private fun nextChunk() {
            val raw = readLine(source) ?: throw java.io.EOFException("El envío se interrumpió")
            val sizeText = raw.substringBefore(';')
            if (sizeText.isEmpty() || sizeText.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                throw IllegalArgumentException("Tamaño de bloque HTTP inválido")
            }
            val size = sizeText.toLongOrNull(16) ?: throw IllegalArgumentException("Tamaño de bloque HTTP inválido")
            if (size < 0) throw IllegalArgumentException("Tamaño de bloque HTTP inválido")
            if (totalReceived + size > maxBytes) throw IllegalArgumentException("El tamaño del envío supera el límite permitido")
            if (size == 0L) {
                var trailerBytes = 0
                var trailerCount = 0
                while (true) {
                    val trailer = readLine(source) ?: throw java.io.EOFException("Terminación chunked incompleta")
                    trailerBytes += trailer.toByteArray(StandardCharsets.US_ASCII).size + 2
                    if (trailerBytes > MAX_HTTP_HEADER_BYTES || ++trailerCount > MAX_HTTP_HEADER_COUNT) {
                        throw IllegalArgumentException("Las cabeceras finales HTTP son demasiado grandes")
                    }
                    if (trailer.isEmpty()) break
                    val colon = trailer.indexOf(':')
                    if (colon <= 0 || trailer[0] == ' ' || trailer[0] == '\t' || trailer.substring(0, colon).any { !isHttpTokenCharacter(it) } ||
                        trailer.substring(colon + 1).any { (it.code < 0x20 && it != '\t') || it.code == 0x7f }) {
                        throw IllegalArgumentException("Cabecera final HTTP no válida")
                    }
                }
                finished = true
            } else remaining = size
        }

        private fun consumeCrlf() {
            val first = source.read()
            val second = source.read()
            if (first != '\r'.code || second != '\n'.code) throw IllegalArgumentException("Bloque HTTP mal formado")
        }

        private fun readLine(input: InputStream): String? {
            val buffer = ByteArray(8192)
            var count = 0
            while (count <= buffer.size) {
                val next = input.read()
                if (next < 0) {
                    if (count == 0) return null
                    throw java.io.EOFException("Línea chunked incompleta")
                }
                if (next == '\r'.code) {
                    if (input.read() != '\n'.code) throw IllegalArgumentException("Línea chunked sin CRLF")
                    return String(buffer, 0, count, StandardCharsets.US_ASCII)
                }
                if (next == '\n'.code) throw IllegalArgumentException("Línea chunked sin CRLF")
                if (next > 0x7f) throw IllegalArgumentException("Línea chunked no ASCII")
                if (count == buffer.size) throw IllegalArgumentException("Línea HTTP demasiado larga")
                buffer[count++] = next.toByte()
            }
            throw IllegalArgumentException("Línea HTTP demasiado larga")
        }
    }

}

using System.IO;
using System.IO.Compression;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace Tanke.Windows
{

internal sealed class TankeNetworkService : IDisposable
{
    private const int DiscoveryPort = 39876;
    private const int HttpPort = 39877;
    private const string DiscoveryRequest = "TANKE_DISCOVER_V1";
    private const string DevicePrefix = "TANKE_DEVICE_V1|";
    private const int MaxHttpHeaderCount = 100;
    private const int MaxZipEntries = 20_000;
    private const int MaxZipPathDepth = 64;
    private const int MaxZipPathBytes = 4096;
    private const int MaxZipSegmentBytes = 240;
    private const long MaxFolderUncompressedBytes = 10_000_000_000L;
    // Límite del tamaño comprimido total del ZIP recibido (previene DoS por compresión bomba/expansión).
    private const long MaxZipCompressedBytes = 10_000_000_000L;
    // Límite del tamaño total del cuerpo HTTP en transferencia chunked.
    private const long MaxChunkedBodyBytes = 10_000_000_000L;
    private static readonly TimeSpan HeaderReadTimeout = TimeSpan.FromSeconds(20);
    private static readonly TimeSpan HttpLineReadTimeout = TimeSpan.FromSeconds(30);
    private static readonly TimeSpan BodyReadTimeout = TimeSpan.FromMinutes(2);

    private readonly Func<string> _receiveDirectory;
    private readonly string _deviceId;
    private readonly string _deviceName;
    private UdpClient? _udp;
    private readonly TcpListener _httpListener;
    private readonly HttpClient _httpClient;
    private readonly SemaphoreSlim _httpSlots = new(4, 4);
    private readonly CancellationTokenSource _stop = new();
    private Task? _udpLoop;
    private Task? _broadcastLoop;
    private Task? _httpLoop;
    private int _started;
    private int _disposed;

    public TankeNetworkService(Func<string> receiveDirectory)
    {
        _receiveDirectory = receiveDirectory;
        _deviceId = GetDeviceId();
        _deviceName = SanitizeDeviceName(Environment.MachineName);

        // NOTA DE SEGURIDAD: el servidor HTTP escucha en todas las interfaces (IPAddress.Any) sin autenticación.
        // Está pensado para redes Wi-Fi/LAN privadas de confianza; no debe exponerse a Internet.
        // Limitar a redes privadas requeriría filtrar por IP de origen y podría romper el descubrimiento local.
        _httpListener = new TcpListener(IPAddress.Any, HttpPort);
        _httpClient = new HttpClient(new SocketsHttpHandler { UseProxy = false, ConnectTimeout = TimeSpan.FromSeconds(15) })
        {
            Timeout = Timeout.InfiniteTimeSpan
        };
    }

    public event Action<DeviceInfo>? DeviceDiscovered;
    public event Action<string>? FileReceived;
    public event Action<string>? Status;

    private void RaiseStatus(string message)
    {
        try { Status?.Invoke(message); } catch { }
    }

    private void RaiseDeviceDiscovered(DeviceInfo device)
    {
        try { DeviceDiscovered?.Invoke(device); } catch { }
    }

    private void RaiseFileReceived(string name)
    {
        try { FileReceived?.Invoke(name); } catch { }
    }

    public void Start()
    {
        if (Volatile.Read(ref _disposed) != 0) throw new ObjectDisposedException(nameof(TankeNetworkService));
        if (Interlocked.CompareExchange(ref _started, 1, 0) != 0) return;
        try
        {
            _httpListener.Start();
            var udp = new UdpClient(AddressFamily.InterNetwork);
            _udp = udp;
            udp.Client.ExclusiveAddressUse = false;
            udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            udp.EnableBroadcast = true;
            udp.Client.Bind(new IPEndPoint(IPAddress.Any, DiscoveryPort));
            _udpLoop = Task.Run(() => UdpLoopAsync(_stop.Token));
            _broadcastLoop = Task.Run(() => BroadcastLoopAsync(_stop.Token));
            _httpLoop = Task.Run(() => HttpLoopAsync(_stop.Token));
            Volatile.Write(ref _started, 2);
        }
        catch
        {
            try { _udp?.Dispose(); } catch { }
            _udp = null;
            try { _httpListener.Stop(); } catch { }
            Interlocked.Exchange(ref _started, 0);
            throw;
        }
    }

    public void SearchNow()
    {
        if (_stop.IsCancellationRequested || Volatile.Read(ref _started) != 2) return;
        _ = SearchNowAsync();
    }

    private async Task SearchNowAsync()
    {
        try { await SendDiscoveriesAsync(_stop.Token); }
        catch (OperationCanceledException) when (_stop.IsCancellationRequested) { }
        catch (Exception ex) { RaiseStatus($"Búsqueda de red: {ex.Message}"); }
    }

    private async Task BroadcastLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                await SendDiscoveriesAsync(token);
                await Task.Delay(TimeSpan.FromSeconds(4), token);
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { break; }
            catch (Exception ex)
            {
                RaiseStatus($"Búsqueda de red: {ex.Message}");
                try { await Task.Delay(TimeSpan.FromSeconds(4), token); }
                catch (OperationCanceledException) when (token.IsCancellationRequested) { break; }
            }
        }
    }

    private async Task SendDiscoveriesAsync(CancellationToken token)
    {
        UdpClient? udp = _udp;
        if (udp is null) return;
        byte[] payload = Encoding.UTF8.GetBytes(DiscoveryRequest);
        var destinations = new HashSet<IPAddress> { IPAddress.Broadcast };
        foreach (var address in GetBroadcastAddresses()) destinations.Add(address);
        foreach (var address in destinations)
        {
            try { await udp.SendAsync(payload, new IPEndPoint(address, DiscoveryPort), token); }
            catch (SocketException) { }
        }
    }

    private async Task UdpLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            UdpClient? udp = _udp;
            if (udp is null) break;
            UdpReceiveResult packet;
            try { packet = await udp.ReceiveAsync(token); }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { break; }
            catch (ObjectDisposedException) { break; }
            catch (SocketException) when (token.IsCancellationRequested) { break; }
            catch (Exception ex)
            {
                RaiseStatus($"Descubrimiento detenido temporalmente: {ex.Message}");
                continue;
            }

            var message = Encoding.UTF8.GetString(packet.Buffer).Trim();
            if (message == DiscoveryRequest)
            {
                string response = $"{DevicePrefix}{_deviceId}|{_deviceName}|{HttpPort}";
                byte[] responseBytes = Encoding.UTF8.GetBytes(response);
                try { await udp.SendAsync(responseBytes, packet.RemoteEndPoint, token); }
                catch (Exception) when (token.IsCancellationRequested) { }
                continue;
            }

            if (!message.StartsWith(DevicePrefix, StringComparison.Ordinal)) continue;
            string[] fields = message[DevicePrefix.Length..].Split('|');
            if (fields.Length != 3) continue;
            string id = fields[0].Trim();
            if (id.Length is 0 or > 128 || id.Any(c => char.IsControl(c) || c == '|') || id == _deviceId) continue;
            if (!int.TryParse(fields[2], System.Globalization.NumberStyles.None, System.Globalization.CultureInfo.InvariantCulture, out var port) || port is < 1 or > 65535) continue;
            string name = new string(fields[1].Where(c => c != '|' && !char.IsControl(c)).Take(80).ToArray()).Trim();
            if (name.Length == 0) name = packet.RemoteEndPoint.Address.ToString();
            RaiseDeviceDiscovered(new DeviceInfo(id, name, packet.RemoteEndPoint.Address.ToString(), port, "windows"));
        }
    }

    private async Task HttpLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                await _httpSlots.WaitAsync(token);
                try { client = await _httpListener.AcceptTcpClientAsync(token); }
                catch
                {
                    _httpSlots.Release();
                    throw;
                }
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { break; }
            catch (ObjectDisposedException) { break; }
            catch (SocketException) when (token.IsCancellationRequested) { break; }
            catch (Exception ex)
            {
                RaiseStatus($"Servidor de recepción: {ex.Message}");
                continue;
            }
            _ = HandleHttpClientWithSlotAsync(client, token);
        }
    }

    private async Task HandleHttpClientWithSlotAsync(TcpClient client, CancellationToken token)
    {
        try { await HandleHttpClientAsync(client, token); }
        catch (Exception ex) { RaiseStatus($"Error del servidor de recepción: {ex.Message}"); }
        finally { _httpSlots.Release(); }
    }

    private async Task HandleHttpClientAsync(TcpClient client, CancellationToken serverToken)
    {
        using (client)
        {
            NetworkStream? stream = null;
            try
            {
                stream = client.GetStream();
                using var headerTimeout = CancellationTokenSource.CreateLinkedTokenSource(serverToken);
                headerTimeout.CancelAfter(HeaderReadTimeout);
                byte[] headerBytes = await ReadHeadersAsync(stream, headerTimeout.Token);
                string headerText = Encoding.ASCII.GetString(headerBytes);
                string[] lines = headerText.Split("\r\n", StringSplitOptions.None);
                if (lines.Length - 2 > MaxHttpHeaderCount)
                {
                    await WriteResponseAsync(stream, 431, "Request Header Fields Too Large", "Hay demasiadas cabeceras HTTP.", serverToken);
                    return;
                }
                string[] firstLine = lines[0].Split(' ', StringSplitOptions.RemoveEmptyEntries);
                if (firstLine.Length != 3 ||
                    !(firstLine[2].Equals("HTTP/1.0", StringComparison.OrdinalIgnoreCase) || firstLine[2].Equals("HTTP/1.1", StringComparison.OrdinalIgnoreCase)))
                {
                    await WriteResponseAsync(stream, 400, "Bad Request", "Solicitud inválida.", serverToken);
                    return;
                }

                string method = firstLine[0].ToUpperInvariant();
                string target = firstLine[1];
                var headers = ParseHeaders(lines.Skip(1));
                if (!target.StartsWith("/", StringComparison.Ordinal) || target.StartsWith("//", StringComparison.Ordinal))
                {
                    await WriteResponseAsync(stream, 400, "Bad Request", "La ruta HTTP no es válida.", serverToken);
                    return;
                }
                if (!Uri.TryCreate("http://localhost" + target, UriKind.Absolute, out var uri))
                {
                    await WriteResponseAsync(stream, 400, "Bad Request", "Ruta inválida.", serverToken);
                    return;
                }
                string path = uri.AbsolutePath;
                // NOTA DE SEGURIDAD: /info no requiere autenticación y expone id/nombre/plataforma del dispositivo.
                // Aceptable en la red local de confianza; no exponer el servicio a Internet.
                if (method == "GET" && path == "/info")
                {
                    string json = JsonSerializer.Serialize(new { id = _deviceId, name = _deviceName, platform = "windows" });
                    await WriteResponseAsync(stream, 200, "OK", json, serverToken, "application/json; charset=utf-8");
                    return;
                }
                if (method != "POST" || path is not ("/upload" or "/upload-zip"))
                {
                    await WriteResponseAsync(stream, 404, "Not Found", "No encontrado.", serverToken);
                    return;
                }
                bool isChunked = false;
                long contentLength = 0;
                if (headers.TryGetValue("transfer-encoding", out var transferEncoding))
                {
                    string[] encodings = transferEncoding.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
                    if (headers.ContainsKey("content-length") || encodings.Length != 1 || !encodings[0].Equals("chunked", StringComparison.OrdinalIgnoreCase))
                    {
                        await WriteResponseAsync(stream, 400, "Bad Request", "Codificación de transferencia no válida.", serverToken);
                        return;
                    }
                    isChunked = true;
                }
                else if (!headers.TryGetValue("content-length", out var lengthText) ||
                         !long.TryParse(lengthText, System.Globalization.NumberStyles.None, System.Globalization.CultureInfo.InvariantCulture, out contentLength))
                {
                    await WriteResponseAsync(stream, 411, "Length Required", "Se requiere Content-Length.", serverToken);
                    return;
                }

                if (headers.TryGetValue("expect", out var expectation))
                {
                    if (!expectation.Equals("100-continue", StringComparison.OrdinalIgnoreCase))
                    {
                        await WriteResponseAsync(stream, 417, "Expectation Failed", "Expectativa HTTP no compatible.", serverToken);
                        return;
                    }
                    await stream.WriteAsync(Encoding.ASCII.GetBytes("HTTP/1.1 100 Continue\r\n\r\n"), serverToken);
                    await stream.FlushAsync(serverToken);
                }

                var query = ParseQuery(uri.Query);
                string rawName = query.TryGetValue("name", out var suppliedName) ? suppliedName : "archivo";
                string cleanName = SanitizeFileName(rawName);
                if (string.IsNullOrWhiteSpace(cleanName)) cleanName = "archivo";
                string receiveDir = Path.GetFullPath(_receiveDirectory());
                Directory.CreateDirectory(receiveDir);
                if ((File.GetAttributes(receiveDir) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("La carpeta de recepción no puede ser un enlace simbólico o punto de montaje.");
                string tempPath = Path.Combine(receiveDir, $".tanke-{Guid.NewGuid():N}.part");

                try
                {
                    await using (var output = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None, 131072, useAsync: true))
                    {
                        if (isChunked)
                            await CopyChunkedAsync(stream, output, serverToken);
                        else
                            await CopyExactlyAsync(stream, output, contentLength, serverToken);
                        await output.FlushAsync(serverToken);
                    }

                    string savedPath;
                    if (path == "/upload")
                    {
                        savedPath = MoveFileToUniquePath(tempPath, Path.Combine(receiveDir, cleanName));
                    }
                    else
                    {
                        savedPath = await ExtractZipAsync(tempPath, receiveDir, cleanName, serverToken);
                    }
                    RaiseFileReceived(Path.GetFileName(savedPath));
                    await WriteResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(new { ok = true, name = Path.GetFileName(savedPath) }), serverToken, "application/json; charset=utf-8");
                }
                finally
                {
                    try { if (File.Exists(tempPath)) File.Delete(tempPath); } catch { }
                }
            }
            catch (OperationCanceledException) when (serverToken.IsCancellationRequested) { }
            catch (Exception ex)
            {
                RaiseStatus($"Error al recibir: {ex.Message}");
                if (stream is not null)
                {
                    try { await WriteResponseAsync(stream, 400, "Bad Request", ex.Message, CancellationToken.None); }
                    catch { }
                }
            }
        }
    }

    private async Task<string> ExtractZipAsync(string zipPath, string receiveDirectory, string archiveName, CancellationToken token)
    {
        string folderName = Path.GetFileNameWithoutExtension(archiveName);
        if (string.IsNullOrWhiteSpace(folderName)) folderName = "carpeta";
        folderName = SanitizeFileName(folderName);
        if (string.IsNullOrWhiteSpace(folderName)) folderName = "carpeta";

        string stagingDirectory = Path.Combine(receiveDirectory, $".tanke-extract-{Guid.NewGuid():N}");
        Directory.CreateDirectory(stagingDirectory);
        try
        {
            using var archive = ZipFile.OpenRead(zipPath);
            var entries = archive.Entries;
            if (entries.Count > MaxZipEntries)
                throw new InvalidDataException("El ZIP contiene demasiadas entradas.");
            long declaredUncompressedBytes = 0;
            long compressedBytes = 0;
            foreach (var entry in entries)
            {
                if (entry.CompressedLength >= 0)
                {
                    if (entry.CompressedLength > MaxZipCompressedBytes - compressedBytes)
                        throw new InvalidDataException("El ZIP supera el límite de tamaño comprimido.");
                    compressedBytes += entry.CompressedLength;
                }
                if (entry.Length < 0 || entry.Length > MaxFolderUncompressedBytes - declaredUncompressedBytes)
                    throw new InvalidDataException("La carpeta supera el límite de 10 GB descomprimidos.");
                declaredUncompressedBytes += entry.Length;
            }
            string stagingRoot = Path.GetFullPath(stagingDirectory);
            string rootPrefix = stagingRoot.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
            var seenPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            long actualUncompressedBytes = 0;

            foreach (var entry in entries)
            {
                token.ThrowIfCancellationRequested();
                string zipName = entry.FullName.Replace('\\', '/');
                if (Encoding.UTF8.GetByteCount(zipName) > MaxZipPathBytes ||
                    zipName.StartsWith('/') || Path.IsPathRooted(zipName) || zipName.Contains(':') || zipName.Contains("//", StringComparison.Ordinal))
                    throw new InvalidDataException("El ZIP contiene una ruta no permitida.");

                var parts = zipName.Split('/', StringSplitOptions.RemoveEmptyEntries);
                if (parts.Length > MaxZipPathDepth || parts.Any(p => p is "." or ".."))
                    throw new InvalidDataException("El ZIP contiene una ruta no permitida.");
                if (parts.Length == 0) continue;

                string[] safeParts = parts.Select(SanitizeFileName).ToArray();
                if (safeParts.Any(string.IsNullOrWhiteSpace))
                    throw new InvalidDataException("El ZIP contiene un nombre de archivo no válido.");

                string safeRelative = Path.Combine(safeParts);
                if (Encoding.UTF8.GetByteCount(safeRelative.Replace(Path.DirectorySeparatorChar, '/')) > MaxZipPathBytes)
                    throw new InvalidDataException("El ZIP contiene una ruta demasiado larga.");
                string target = Path.GetFullPath(Path.Combine(stagingRoot, safeRelative));
                if (!target.StartsWith(rootPrefix, StringComparison.OrdinalIgnoreCase))
                    throw new InvalidDataException("El ZIP intenta salir de la carpeta de destino.");

                string relativeTarget = Path.GetRelativePath(stagingRoot, target);
                if (!seenPaths.Add(relativeTarget))
                    throw new InvalidDataException("El ZIP contiene rutas duplicadas o que coinciden al guardarlas en Windows.");

                if (zipName.EndsWith('/'))
                {
                    if (entry.Length != 0) throw new InvalidDataException("Una carpeta dentro del ZIP contiene datos inesperados.");
                    Directory.CreateDirectory(target);
                    continue;
                }

                Directory.CreateDirectory(Path.GetDirectoryName(target)!);
                await using var entryStream = entry.Open();
                await using var output = new FileStream(target, FileMode.CreateNew, FileAccess.Write, FileShare.None, 131072, useAsync: true);
                actualUncompressedBytes = await CopyEntryWithLimitAsync(entryStream, output, actualUncompressedBytes, token);
            }

            if (declaredUncompressedBytes > 0 && actualUncompressedBytes != declaredUncompressedBytes)
                throw new InvalidDataException("El contenido del ZIP no coincide con su tamaño declarado.");

            return MoveDirectoryToUniquePath(stagingDirectory, Path.Combine(receiveDirectory, folderName));
        }
        catch
        {
            try { if (Directory.Exists(stagingDirectory)) Directory.Delete(stagingDirectory, recursive: true); } catch { }
            throw;
        }
    }

    private static string MoveFileToUniquePath(string sourcePath, string desiredPath)
    {
        while (true)
        {
            string candidate = GetUniquePath(desiredPath, isDirectory: false);
            try
            {
                File.Move(sourcePath, candidate);
                return candidate;
            }
            catch (IOException) when (File.Exists(candidate) || Directory.Exists(candidate))
            {
                // Another transfer claimed this name after the availability check.
            }
        }
    }

    private static string MoveDirectoryToUniquePath(string sourceDirectory, string desiredPath)
    {
        while (true)
        {
            string candidate = GetUniquePath(desiredPath, isDirectory: true);
            try
            {
                Directory.Move(sourceDirectory, candidate);
                return candidate;
            }
            catch (IOException) when (File.Exists(candidate) || Directory.Exists(candidate))
            {
                // Another transfer claimed this name after the availability check.
            }
        }
    }

    private static async Task<byte[]> ReadHeadersAsync(Stream stream, CancellationToken token)
    {
        byte[] end = [13, 10, 13, 10];
        byte[] buffer = new byte[1];
        using var accumulated = new MemoryStream();
        int matched = 0;
        while (accumulated.Length < 32768)
        {
            int read = await stream.ReadAsync(buffer, token);
            if (read == 0) throw new EndOfStreamException("Conexión cerrada antes de recibir las cabeceras HTTP.");
            for (int i = 0; i < read; i++)
            {
                byte b = buffer[i];
                accumulated.WriteByte(b);
                matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
                if (matched == end.Length)
                {
                    byte[] result = accumulated.ToArray();
                    return result;
                }
                if (accumulated.Length >= 32768)
                    throw new InvalidDataException("Cabeceras HTTP demasiado grandes.");
            }
        }
        throw new InvalidDataException("Cabeceras HTTP demasiado grandes.");
    }

    private static async Task CopyExactlyAsync(Stream input, Stream output, long count, CancellationToken token)
    {
        byte[] buffer = new byte[131072];
        long remaining = count;
        while (remaining > 0)
        {
            int requested = (int)Math.Min(buffer.Length, remaining);
            int read = await ReadWithIdleTimeoutAsync(input, buffer.AsMemory(0, requested), token);
            if (read == 0) throw new EndOfStreamException("La transferencia terminó antes de tiempo.");
            await output.WriteAsync(buffer.AsMemory(0, read), token);
            remaining -= read;
        }
    }

    private static async Task<long> CopyEntryWithLimitAsync(Stream input, Stream output, long totalWritten, CancellationToken token)
    {
        byte[] buffer = new byte[131072];
        while (true)
        {
            int read = await input.ReadAsync(buffer, token);
            if (read == 0) return totalWritten;
            if (read > MaxFolderUncompressedBytes - totalWritten)
                throw new InvalidDataException("La carpeta supera el límite de 10 GB descomprimidos.");
            await output.WriteAsync(buffer.AsMemory(0, read), token);
            totalWritten += read;
        }
    }

    private static async Task CopyChunkedAsync(Stream input, Stream output, CancellationToken token)
    {
        byte[] buffer = new byte[131072];
        byte[] crlf = new byte[2];
        long totalBytes = 0;
        while (true)
        {
            string sizeLine = await ReadHttpLineAsync(input, token);
            int extension = sizeLine.IndexOf(';');
            string sizeText = (extension >= 0 ? sizeLine[..extension] : sizeLine).Trim();
            if (!long.TryParse(sizeText, System.Globalization.NumberStyles.AllowHexSpecifier, System.Globalization.CultureInfo.InvariantCulture, out long chunkLength) || chunkLength < 0)
                throw new InvalidDataException("El bloque HTTP tiene un tamaño inválido.");

            if (chunkLength == 0)
            {
                int trailerBytes = 0;
                int trailerCount = 0;
                while (true)
                {
                    string trailer = await ReadHttpLineAsync(input, token);
                    trailerBytes += Encoding.ASCII.GetByteCount(trailer) + 2;
                    if (trailerBytes > 32768 || ++trailerCount > MaxHttpHeaderCount)
                        throw new InvalidDataException("Las cabeceras finales HTTP son demasiado grandes.");
                    if (trailer.Length == 0) return;
                    if (!trailer.Contains(':')) throw new InvalidDataException("Una cabecera final HTTP no es válida.");
                }
            }

            if (chunkLength > MaxChunkedBodyBytes - totalBytes)
                throw new InvalidDataException("El cuerpo HTTP supera el tamaño máximo permitido.");
            long remaining = chunkLength;
            while (remaining > 0)
            {
                int requested = (int)Math.Min(buffer.Length, remaining);
                int read = await ReadWithIdleTimeoutAsync(input, buffer.AsMemory(0, requested), token);
                if (read == 0) throw new EndOfStreamException("El bloque HTTP terminó antes de tiempo.");
                await output.WriteAsync(buffer.AsMemory(0, read), token);
                remaining -= read;
                totalBytes += read;
                if (totalBytes > MaxChunkedBodyBytes)
                    throw new InvalidDataException("El cuerpo HTTP supera el tamaño máximo permitido.");
            }

            await ReadExactlyAsync(input, crlf, token);
            if (crlf[0] != '\r' || crlf[1] != '\n')
                throw new InvalidDataException("El bloque HTTP no termina con CRLF.");
        }
    }

    private static async Task<string> ReadHttpLineAsync(Stream input, CancellationToken token)
    {
        using var line = new MemoryStream();
        byte[] one = new byte[1];
        using var lineTimeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        lineTimeout.CancelAfter(HttpLineReadTimeout);
        while (line.Length < 8192)
        {
            int read = await ReadWithIdleTimeoutAsync(input, one, lineTimeout.Token);
            if (read == 0) throw new EndOfStreamException("Conexión cerrada dentro del cuerpo HTTP.");
            if (one[0] == '\n')
            {
                byte[] bytes = line.ToArray();
                if (bytes.Length == 0 || bytes[^1] != '\r')
                    throw new InvalidDataException("La línea HTTP no termina con CRLF.");
                int length = bytes.Length - 1;
                if (bytes.AsSpan(0, length).Contains((byte)'\r'))
                    throw new InvalidDataException("La línea HTTP contiene un CR fuera de lugar.");
                return Encoding.ASCII.GetString(bytes, 0, length);
            }
            if (one[0] == '\r' && line.Length > 0 && line.GetBuffer()[(int)line.Length - 1] == '\r')
                throw new InvalidDataException("La línea HTTP contiene CR consecutivos.");
            line.WriteByte(one[0]);
        }
        throw new InvalidDataException("Una línea HTTP es demasiado larga.");
    }

    private static async Task ReadExactlyAsync(Stream input, byte[] buffer, CancellationToken token)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = await ReadWithIdleTimeoutAsync(input, buffer.AsMemory(offset), token);
            if (read == 0) throw new EndOfStreamException("Conexión cerrada dentro del cuerpo HTTP.");
            offset += read;
        }
    }

    private static async Task WriteResponseAsync(Stream stream, int status, string reason, string body, CancellationToken token, string contentType = "text/plain; charset=utf-8")
    {
        byte[] bodyBytes = Encoding.UTF8.GetBytes(body);
        string header = $"HTTP/1.1 {status} {reason}\r\nContent-Type: {contentType}\r\nContent-Length: {bodyBytes.Length}\r\nConnection: close\r\n\r\n";
        byte[] headerBytes = Encoding.ASCII.GetBytes(header);
        await stream.WriteAsync(headerBytes, token);
        if (bodyBytes.Length > 0) await stream.WriteAsync(bodyBytes, token);
        await stream.FlushAsync(token);
    }

    private static Dictionary<string, string> ParseHeaders(IEnumerable<string> lines)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (string line in lines)
        {
            if (line.Length == 0) continue;
            if (line[0] is ' ' or '\t') throw new InvalidDataException("Una cabecera HTTP usa continuación obsoleta.");
            int colon = line.IndexOf(':');
            if (colon <= 0) throw new InvalidDataException("Una cabecera HTTP no es válida.");
            string key = line[..colon];
            if (key.Length == 0 || key.Any(c => !IsHttpTokenCharacter(c)))
                throw new InvalidDataException("El nombre de una cabecera HTTP no es válido.");
            string value = line[(colon + 1)..].Trim();
            if (value.Any(c => char.IsControl(c) && c != '\t'))
                throw new InvalidDataException("El valor de una cabecera HTTP no es válido.");
            if (!result.TryAdd(key, value))
                throw new InvalidDataException("La solicitud contiene cabeceras HTTP duplicadas.");
        }
        return result;
    }

    private static bool IsHttpTokenCharacter(char c) =>
        char.IsAsciiLetterOrDigit(c) || "!#$%&'*+-.^_`|~".Contains(c);

    private static async Task<int> ReadWithIdleTimeoutAsync(Stream input, Memory<byte> buffer, CancellationToken token)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(BodyReadTimeout);
        return await input.ReadAsync(buffer, timeout.Token);
    }

    private static Dictionary<string, string> ParseQuery(string query)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (string item in query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            int equal = item.IndexOf('=');
            string key = equal < 0 ? item : item[..equal];
            string value = equal < 0 ? string.Empty : item[(equal + 1)..];
            string decodedKey = Uri.UnescapeDataString(key.Replace('+', ' '));
            string decodedValue = Uri.UnescapeDataString(value.Replace('+', ' '));
            if (!result.TryAdd(decodedKey, decodedValue))
                throw new InvalidDataException("La solicitud contiene parámetros repetidos.");
        }
        return result;
    }

    // NOTA DE SEGURIDAD: la URL usa device.Address sin autenticación (HTTP sin cifrar ni auth).
    // Aceptable en la red local de confianza; no enviar datos sensibles fuera de ella.
    private async Task<HttpResponseMessage> PostFileAsync(DeviceInfo device, string endpoint, string name, string path, CancellationToken token)
    {
        await using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 131072, useAsync: true);
        using var request = new HttpRequestMessage(HttpMethod.Post, $"http://{device.Address}:{device.Port}/{endpoint}?name={Uri.EscapeDataString(name)}");
        var content = new StreamContent(file, 131072);
        content.Headers.ContentLength = file.Length;
        request.Content = content;
        request.Headers.ConnectionClose = true;
        return await _httpClient.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token);
    }

    private static long MeasureFolderContents(string rootPath, CancellationToken token)
    {
        string root = Path.GetFullPath(rootPath);
        if ((File.GetAttributes(root) & FileAttributes.ReparsePoint) != 0)
            throw new IOException("No se pueden enviar carpetas que sean enlaces simbólicos o puntos de montaje.");

        long totalBytes = 0;
        var pending = new Stack<(string Path, int Depth)>();
        pending.Push((root, 0));
        while (pending.Count > 0)
        {
            token.ThrowIfCancellationRequested();
            var (directory, depth) = pending.Pop();
            foreach (string file in Directory.EnumerateFiles(directory))
            {
                token.ThrowIfCancellationRequested();
                if ((File.GetAttributes(file) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("La carpeta contiene un enlace simbólico que no se puede transferir con seguridad.");
                string relative = Path.GetRelativePath(root, file).Replace(Path.DirectorySeparatorChar, '/');
                ValidateRelativeTransferPath(relative);
                long length = new FileInfo(file).Length;
                if (length > MaxFolderUncompressedBytes - totalBytes)
                    throw new IOException("La carpeta supera el límite de 10 GB descomprimidos.");
                totalBytes += length;
            }

            foreach (string child in Directory.EnumerateDirectories(directory))
            {
                token.ThrowIfCancellationRequested();
                if ((File.GetAttributes(child) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("La carpeta contiene un enlace simbólico que no se puede transferir con seguridad.");
                int childDepth = depth + 1;
                string relative = Path.GetRelativePath(root, child).Replace(Path.DirectorySeparatorChar, '/');
                ValidateRelativeTransferPath(relative);
                if (childDepth > MaxZipPathDepth)
                    throw new IOException("La carpeta supera los 64 niveles admitidos.");
                pending.Push((child, childDepth));
            }
        }
        return totalBytes;
    }

    private static void ValidateRelativeTransferPath(string relativePath)
    {
        if (Encoding.UTF8.GetByteCount(relativePath) > MaxZipPathBytes ||
            relativePath.StartsWith("/", StringComparison.Ordinal) || relativePath.Contains(':') || relativePath.Contains("//", StringComparison.Ordinal))
            throw new IOException("La carpeta contiene una ruta que no puede transferirse con seguridad.");

        string[] segments = relativePath.Split('/', StringSplitOptions.RemoveEmptyEntries);
        if (segments.Length is 0 or > MaxZipPathDepth ||
            segments.Any(segment => segment is "." or ".." || Encoding.UTF8.GetByteCount(segment) > MaxZipSegmentBytes))
            throw new IOException("La carpeta contiene un nombre o una profundidad no admitidos.");
    }

    private static long ValidateArchiveForTransfer(ZipArchive archive, CancellationToken token)
    {
        if (archive.Entries.Count > MaxZipEntries)
            throw new IOException("La carpeta contiene más de 20.000 elementos y supera el límite Android.");

        long totalBytes = 0;
        foreach (var entry in archive.Entries)
        {
            token.ThrowIfCancellationRequested();
            string name = entry.FullName.Replace('\\', '/');
            bool isDirectory = name.EndsWith("/", StringComparison.Ordinal);
            string relative = isDirectory ? name[..^1] : name;
            if (relative.Length == 0) continue;
            ValidateRelativeTransferPath(relative);
            if (entry.Length < 0 || entry.Length > MaxFolderUncompressedBytes - totalBytes)
                throw new IOException("La carpeta supera el límite de 10 GB descomprimidos.");
            totalBytes += entry.Length;
            if (isDirectory && entry.Length != 0)
                throw new IOException("La carpeta contiene una entrada ZIP inválida.");
        }
        return totalBytes;
    }

    public async Task SendPathAsync(DeviceInfo device, string path, CancellationToken token = default)
    {
        if (Directory.Exists(path))
        {
            string fullPath = Path.GetFullPath(path);
            string root = Path.GetPathRoot(fullPath) ?? "";
            bool isRootDirectory = string.Equals(
                fullPath.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar),
                root.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar),
                StringComparison.OrdinalIgnoreCase);
            string folderName;
            if (isRootDirectory)
            {
                string driveLetter = root.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar).TrimEnd(':');
                string volumeName = "";
                try
                {
                    var drive = new DriveInfo(root);
                    if (!string.IsNullOrWhiteSpace(drive.VolumeLabel)) volumeName = drive.VolumeLabel;
                }
                catch { }
                folderName = string.IsNullOrWhiteSpace(volumeName) ? $"Unidad {driveLetter}" : volumeName;
            }
            else
            {
                folderName = new DirectoryInfo(fullPath).Name;
            }
            if (string.IsNullOrWhiteSpace(folderName)) folderName = "carpeta";
            string zipPath = Path.Combine(Path.GetTempPath(), $"tanke-{Guid.NewGuid():N}.zip");
            try
            {
                await Task.Run(() =>
                {
                    long sourceBytes = MeasureFolderContents(path, token);
                    ZipFile.CreateFromDirectory(path, zipPath, CompressionLevel.Fastest, includeBaseDirectory: false);
                    using var archive = ZipFile.OpenRead(zipPath);
                    long archivedBytes = ValidateArchiveForTransfer(archive, token);
                    if (archivedBytes != sourceBytes)
                        throw new IOException("El contenido de la carpeta cambió mientras se preparaba para el envío; vuelve a intentarlo.");
                }, token);
                using var response = await PostFileAsync(device, "upload-zip", folderName + ".zip", zipPath, token);
                string responseText = await response.Content.ReadAsStringAsync(token);
                if (!response.IsSuccessStatusCode) throw new IOException(ExtractServerMessage(responseText, response.StatusCode));
            }
            finally
            {
                try { if (File.Exists(zipPath)) File.Delete(zipPath); } catch { }
            }
            return;
        }
        if (!File.Exists(path)) throw new FileNotFoundException("No se encontró el archivo.", path);
        if ((File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0)
            throw new IOException("No se puede enviar un archivo que sea un enlace simbólico o punto de montaje.");
        using (var response = await PostFileAsync(device, "upload", Path.GetFileName(path), path, token))
        {
            string responseText = await response.Content.ReadAsStringAsync(token);
            if (!response.IsSuccessStatusCode) throw new IOException(ExtractServerMessage(responseText, response.StatusCode));
        }
    }

    private static string ExtractServerMessage(string body, HttpStatusCode code)
    {
        try
        {
            using var json = JsonDocument.Parse(body);
            if (json.RootElement.TryGetProperty("error", out var error)) return error.GetString() ?? $"El dispositivo respondió {(int)code}.";
            if (json.RootElement.TryGetProperty("message", out var message)) return message.GetString() ?? $"El dispositivo respondió {(int)code}.";
        }
        catch { }
        return string.IsNullOrWhiteSpace(body) ? $"El dispositivo respondió {(int)code}." : body;
    }

    private static IEnumerable<IPAddress> GetBroadcastAddresses()
    {
        foreach (var adapter in System.Net.NetworkInformation.NetworkInterface.GetAllNetworkInterfaces())
        {
            if (adapter.OperationalStatus != System.Net.NetworkInformation.OperationalStatus.Up || adapter.NetworkInterfaceType == System.Net.NetworkInformation.NetworkInterfaceType.Loopback) continue;
            System.Net.NetworkInformation.IPInterfaceProperties properties;
            try { properties = adapter.GetIPProperties(); } catch { continue; }
            foreach (var unicast in properties.UnicastAddresses)
            {
                if (unicast.Address.AddressFamily != AddressFamily.InterNetwork || unicast.IPv4Mask is null) continue;
                byte[] address = unicast.Address.GetAddressBytes();
                byte[] mask = unicast.IPv4Mask.GetAddressBytes();
                byte[] broadcast = new byte[4];
                for (int i = 0; i < broadcast.Length; i++) broadcast[i] = (byte)((address[i] & mask[i]) | (~mask[i] & 0xff));
                yield return new IPAddress(broadcast);
            }
        }
    }

    private static string GetDeviceId()
    {
        try
        {
            string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (!string.IsNullOrWhiteSpace(localAppData))
            {
                string directory = Path.Combine(localAppData, "Tanke");
                Directory.CreateDirectory(directory);
                string path = Path.Combine(directory, "device-id.txt");
                if (File.Exists(path) && Guid.TryParseExact(File.ReadAllText(path).Trim(), "N", out var existing))
                    return existing.ToString("N");
                string id = Guid.NewGuid().ToString("N");
                File.WriteAllText(path, id, Encoding.ASCII);
                return id;
            }
        }
        catch { }
        return Guid.NewGuid().ToString("N");
    }

    private static string SanitizeDeviceName(string name)
    {
        string cleaned = new string(name.Where(c => c != '|' && !char.IsControl(c)).Take(80).ToArray()).Trim();
        return string.IsNullOrWhiteSpace(cleaned) ? "Tanke Windows" : cleaned;
    }

    private static string SanitizeFileName(string name)
    {
        string cleaned = name.Replace('/', '_').Replace('\\', '_');
        char[] invalid = Path.GetInvalidFileNameChars();
        cleaned = new string(cleaned.Select(c => invalid.Contains(c) || char.IsControl(c) ? '_' : c).ToArray()).Trim().TrimEnd('.', ' ');
        if (cleaned is "." or "..") return "";
        int firstDot = cleaned.IndexOf('.');
        string stem = (firstDot < 0 ? cleaned : cleaned[..firstDot]).TrimEnd(' ', '.');
        if (new[] { "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9", "COM¹", "COM²", "COM³", "LPT¹", "LPT²", "LPT³" }.Contains(stem, StringComparer.OrdinalIgnoreCase))
            cleaned = "_" + cleaned;
        var limited = new StringBuilder();
        int utf8Bytes = 0;
        foreach (Rune rune in cleaned.EnumerateRunes())
        {
            if (utf8Bytes + rune.Utf8SequenceLength > 240) break;
            limited.Append(rune.ToString());
            utf8Bytes += rune.Utf8SequenceLength;
        }
        return limited.ToString().TrimEnd('.', ' ');
    }

    private static string GetUniquePath(string desiredPath, bool isDirectory)
    {
        if (isDirectory ? !Directory.Exists(desiredPath) && !File.Exists(desiredPath) : !File.Exists(desiredPath) && !Directory.Exists(desiredPath)) return desiredPath;
        string directory = Path.GetDirectoryName(desiredPath)!;
        string name = Path.GetFileNameWithoutExtension(desiredPath);
        string extension = isDirectory ? string.Empty : Path.GetExtension(desiredPath);
        for (int i = 1; i < int.MaxValue; i++)
        {
            string candidate = Path.Combine(directory, $"{name} ({i}){extension}");
            if (!File.Exists(candidate) && !Directory.Exists(candidate)) return candidate;
        }
        throw new IOException("No se encontró un nombre libre para guardar el elemento.");
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        try { _stop.Cancel(); } catch { }
        try { _udp?.Dispose(); } catch { }
        try { _httpListener.Stop(); } catch { }
        _httpClient.Dispose();
        _stop.Dispose();
    }
}
}

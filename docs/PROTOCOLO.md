# Protocolo de Tanke

Especificación derivada del código de ambas aplicaciones. Si una implementación y este
documento no coinciden, el documento está mal: abrí un *issue*.

Tanke usa dos cosas, y solo dos:

| Uso | Transporte | Puerto |
|---|---|---|
| Descubrimiento de dispositivos | UDP, difusión | `39876` |
| Transferencia de archivos | TCP, HTTP/1.1 | `39877` |

No hay servicio de nombres, ni mDNS, ni TLS, ni autenticación. Toda la comunicación es
texto/bits planos sobre la LAN.

---

## 1. Identidad del dispositivo

Cada equipo necesita un identificador estable y un nombre visible.

| | Android | Windows |
|---|---|---|
| Origen del `id` | `Settings.Secure.ANDROID_ID`, sin `\|`, recortado a 64 caracteres | GUID en formato `N`, persistido en `%LOCALAPPDATA%\Tanke\device-id.txt` |
| Valor de reserva | `android-<epoch-ms>` | GUID nuevo por ejecución (no se guarda) |
| `name` | `"<MANUFACTURER> <MODEL>"`, sin `\|` ni saltos de línea, máx. 80 caracteres | `Environment.MachineName`, sin `\|` ni caracteres de control, máx. 80 caracteres |

Caracteres permitidos en `id`: letras ASCII, dígitos, `-` y `_`. El mensaje de
descubrimiento usa `|` como separador, por lo que `|` nunca puede aparecer dentro de un campo.

---

## 2. Descubrimiento (UDP 39876)

### 2.1 Sockets

Ambos extremos escuchan en `0.0.0.0:39876` y envían difusiones **desde ese mismo socket**
(el puerto de origen es también `39876`). Se habilita `SO_REUSEADDR`, `SO_BROADCAST` y, en
Android, un `MulticastLock` mientras el descubrimiento está activo.

### 2.2 Consulta (broadcast)

```
TANKE_DISCOVER_V1
```

17 bytes UTF-8 (`TANKE_DISCOVER_V1`), sin terminador. Se envía a:

- `255.255.255.255:39876`, y
- la dirección de difusión de cada interfaz IPv4 activa (calculada con su máscara).

Cadencia:

| | Intervalo |
|---|---|
| Android | cada 2 s |
| Windows | cada 4 s |

El botón **Buscar** de cualquiera de las dos apps fuerza un envío inmediato y, en Android,
además vacía la lista de pares conocidos.

### 2.3 Respuesta (unicast)

Todo equipo que reciba una consulta responde **al `ip:puerto` de origen** del datagrama, con:

```
TANKE_DEVICE_V1|<id>|<name>|<port>
```

- `<port>` es el puerto HTTP del que responde. En la práctica siempre `39877`.
- `|`, `\r` y `\n` se sustituyen por espacio en `<name>`.

Ejemplo:

```
TANKE_DEVICE_V1|a1b2c3d4e5f6|Google Pixel 7|39877
```

### 2.4 Reglas de aceptación

Una respuesta se descarta si:

- `parts.length != 4` (no se pudo dividir en 4 campos),
- `<id>` está vacío, supera 64 caracteres (128 en Windows) o contiene caracteres fuera de `[A-Za-z0-9_-]`,
- `<id>` coincide con el identificador propio,
- `<port>` no es numérico. **Nota de compatibilidad:** Android exige además que `<port>`
  sea exactamente `39877`; Windows acepta cualquier puerto entre 1 y 65535 y envía a ese valor.

Las respuestas repetidas del mismo `id` actualizan la marca de tiempo de último avistamiento.

### 2.5 Caducidad de pares

| | Se olvida un par tras |
|---|---|
| Android | 8 s sin avistamiento (revisión cada 2 s) |
| Windows | 20 s sin avistamiento (revisión cada 5 s) |

---

## 3. Transferencia (HTTP/1.1, TCP 39877)

Servidor HTTP muy acotado, escrito a mano en ambas apps. No soporta keep-alive:
**siempre** responde `Connection: close`.

### 3.1 Endpoints

| Método | Ruta | Cuerpo | Efecto |
|---|---|---|---|
| `GET` | `/info` | — | Devuelve identidad del equipo en JSON |
| `POST` | `/upload?name=<nombre>` | Archivo binario | Guarda el archivo tal cual |
| `POST` | `/upload-zip?name=<nombre>` | ZIP | Extrae el ZIP en una carpeta |

`<nombre>` va codificado en URL (UTF-8). Si falta o está vacío, se usa "archivo"
(Windows) o "Archivo recibido" (Android).

`GET /info` responde:

```json
// Android
{ "id": "...", "name": "...", "platform": "Android 14" }

// Windows
{ "id": "...", "name": "...", "platform": "windows" }
```

> `/info` no requiere autenticación. Es información de identificación, no de contenido.

### 3.2 Reglas de la petición

- La línea de petición debe tener 3 campos y terminar en `HTTP/1.0` o `HTTP/1.1`.
- La ruta debe empezar con `/` y no con `//`.
- Cabeceras: `Clave: Valor`, sin continuación obsoleta (líneas que empiezan con espacio),
  sin claves repetidas. Total ≤ **32 KB** y ≤ **100** cabeceras. Línea ≤ **8192** bytes.
- Longitud del cuerpo: **o** `Content-Length` **o** `Transfer-Encoding: chunked`,
  nunca ambos. Cualquier otra codificación se rechaza.
- `Expect: 100-continue` está soportado: se responde `HTTP/1.1 100 Continue` antes del cuerpo.

### 3.3 Respuestas

| Código | Cuándo |
|---|---|
| `200 OK` | Transferencia completada |
| `400 Bad Request` | Petición mal formada, ruta no permitida, cuerpo inconsistente |
| `404 Not Found` | Endpoint o método desconocido |
| `411 Length Required` | Sin `Content-Length` ni `chunked` |
| `417 Expectation Failed` | `Expect` distinto de `100-continue` |
| `431 Request Header Fields Too Large` | Cabeceras o cantidad excedida |
| `501 Not Implemented` | Codificación de transferencia no soportada (solo Android) |
| `503 Service Unavailable` | Receptor saturado (solo Android, cola de trabajos llena) |

Cuerpo de éxito:

```json
// POST /upload        (Android)
{ "ok": true, "saved": "informe.pdf" }

// POST /upload-zip    (Android)
{ "ok": true, "saved": "Vacaciones 2026" }

// Ambas rutas (Windows)
{ "ok": true, "name": "informe.pdf" }
```

Cuerpo de error: texto plano en UTF-8 con el motivo.

### 3.4 Tiempos de espera

| | Android (cliente) | Windows (cliente) |
|---|---|---|
| Conexión | 10 s | 15 s |
| Lectura | 120 s | 2 min por lectura (idle) |
| Cabeceras | 120 s (socket) | 20 s |

Del lado receptor, Android fija `soTimeout` de 120 s por socket.

### 3.5 Concurrencia

- **Android:** grupo de 2–4 hilos con cola de 8. Si la cola se llena, responde `503`.
- **Windows:** 4 conexiones simultáneas como máximo, controladas por semáforo.

---

## 4. Carpetas y ZIP

Las carpetas no se envían como tales: el emisor las comprime en un ZIP temporal y lo manda
por `/upload-zip`. El receptor crea una carpeta con el nombre del ZIP (sin `.zip`).

### 4.1 Límites

| Límite | Valor |
|---|---|
| Entradas por ZIP | 20 000 |
| Tamaño descomprimido total | 10 GB |
| Tamaño comprimido total | 10 GB |
| Profundidad de carpetas | 64 niveles |
| Ruta completa | 4096 bytes UTF-8 |
| Nombre de cada segmento | 240 bytes UTF-8 |

Superar cualquiera de ellos aborta la recepción y se limpia lo parcialmente escrito.

### 4.2 Validación de rutas (anti *zip slip*)

Se rechaza el ZIP completo si alguna entrada:

- empieza con `/` o `\`, o es una ruta absoluta (`C:`),
- contiene segmentos `.` o `..`,
- contiene `//`,
- excede los límites de longitud o profundidad,
- en Windows: produce rutas duplicadas al normalizarlas, o una entrada de carpeta con datos.

Además, en Windows se verifica que cada ruta resuelta quede dentro de la carpeta de
extracción (`Path.GetFullPath` + prefijo), y en Android se comprueba lo mismo con
`canonicalPath` antes de escribir.

### 4.3 Nombres

- Se reemplazan `\ / : * ? " < > |` y los caracteres de control por `_`.
- Se recortan puntos y espacios finales.
- En Windows se evitan los nombres reservados (`CON`, `PRN`, `AUX`, `NUL`, `COM1`…`COM9`,
  `LPT1`…`LPT9`, `COM¹`…`COM³`).
- Si el nombre ya existe en el destino se agrega un sufijo numérico:
  **Windows empieza en ` (1)`; Android empieza en ` (2)`**.
  (Inconsistencia conocida, cosmética: el resultado final es el mismo tipo de nombre.)

### 4.4 Enlaces simbólicos

No se transfieren. El emisor de Windows rechaza archivos y carpetas con
`FileAttributes.ReparsePoint`; el receptor de Windows rechaza que la carpeta de recepción
sea un punto de montaje.

---

## 5. Flujo completo

```
Emisor                                        Receptor
  │                                              │
  │  POST /upload-zip?name=Carpeta.zip           │
  │  Content-Length: 12345678                    │
  │ ───────────────────────────────────────────► │  valida cabeceras
  │                                              │  escribe .tanke-*.part
  │                                              │  valida y extrae ZIP
  │ ◄─────────────────────────────────────────── │  200 {"ok":true,...}
  │                                              │
```

1. El emisor resuelve el dispositivo por su `id` en la lista de descubrimiento.
2. Si es una carpeta, la comprime en un ZIP temporal.
3. Hace `POST` a `http://<ip>:<puerto>/<endpoint>?name=<nombre>`.
4. El receptor escribe primero en un archivo temporal `.tanke-<guid>.part` y solo al
   terminar lo mueve al nombre definitivo (Windows) o lo escribe en el árbol elegido (Android).
5. Ante error, el receptor borra lo parcial y devuelve un código distinto de 2xx con el motivo.

---

## 6. Compatibilidad

- Ambas apps hablan el mismo protocolo en su versión `V1`; no hay negociación de versión.
  Cualquier cambio incompatible debe introducir un sufijo nuevo (`TANKE_DISCOVER_V2`).
- La lista de plataformas descubiertas en la app de Windows se marca siempre como
  `windows`, por lo que el icono de plataforma no distingue un móvil de una PC.
- El protocolo no transporta marcas de tiempo, permisos ni atributos: solo nombres y contenido.

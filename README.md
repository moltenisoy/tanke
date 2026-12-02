# Tanke

Transferencia de archivos y carpetas entre **Android y Windows** a través de la red Wi-Fi local.
Sin Internet, sin cuentas, sin servidores intermedios y sin nube: los datos van de dispositivo a dispositivo.

| | |
|---|---|
| **Versión** | 1.0.0 |
| **Plataformas** | Android 8.0 o superior (API 26+) · Windows 10/11 x64 |
| **Protocolo** | Propio sobre UDP + HTTP local (ver [`docs/PROTOCOLO.md`](docs/PROTOCOLO.md)) |
| **Estado** | Funcional; sin autenticación ni cifrado (ver [`docs/SEGURIDAD.md`](docs/SEGURIDAD.md)) |

---

## Qué hace

- **Descubre** automáticamente los dispositivos Tanke en la misma Wi-Fi, por difusión UDP.
- **Envía archivos** sueltos, varios a la vez, o **carpetas completas** (se comprimen en ZIP al vuelo y se reconstruyen al recibirlas).
- **Recibe** en la carpeta que elijas, sin pisar archivos existentes: agrega sufijos ` (1)`, ` (2)`, etc.
- **Arrastra y suelta** archivos o carpetas en la app de Windows.
- Funciona **sin Internet** y sin abrir puertos en el router.

## Cómo funciona, en una frase

Cada dispositivo se anuncia por **UDP 39876** y queda a la escucha de transferencias por **HTTP en TCP 39877**.
El emisor hace un `POST` con el contenido; el receptor lo valida y lo guarda.

```
┌──────────────┐   UDP 39876 (descubrimiento, broadcast)   ┌──────────────┐
│   Android    │ ────────────────────────────────────────► │   Windows    │
│              │ ◄──────────────────────────────────────── │              │
│              │   POST /upload  ·  POST /upload-zip       │              │
│              │   TCP 39877 (HTTP, cuerpo binario)        │              │
└──────────────┘ ────────────────────────────────────────► └──────────────┘
```

El detalle exacto de mensajes, cabeceras, límites y códigos de error está en
[`docs/PROTOCOLO.md`](docs/PROTOCOLO.md).

## Requisitos para usarlo

1. Ambos dispositivos conectados a la **misma red Wi-Fi**.
2. La red debe permitir comunicación y difusión entre clientes. Las redes de invitados,
   los hoteles y las Wi-Fi corporativas con aislamiento de clientes suelen bloquearla.
3. Permitir a Tanke en el **firewall de Windows** para redes privadas la primera vez.

## Uso rápido

### Windows

1. Ejecutá `Tanke.exe`.
2. Aceptá el aviso del firewall para redes privadas.
3. En **Dispositivos** aparece el móvil con Tanke abierto. Seleccionalo.
4. Usá **Elegir archivos**, **Elegir carpeta** o arrastrá elementos a la zona de envío.

Lo recibido se guarda en `Descargas\Tanke`; se puede cambiar desde **Cambiar**.

### Android

1. Instalá el APK.
2. Abrí Tanke y, si lo pedís, concedé el acceso al almacenamiento.
3. En **Dispositivos cercanos** aparece la PC. Tocá **Enviar archivos** o **Enviar carpeta**.

La recepción funciona **mientras la app está abierta** en primer plano o en segundo plano
reciente; si el sistema la cierra, deja de escuchar.

## Estructura del repositorio

```
tanke/
├── android/                        App Android (Kotlin, sin dependencias externas)
│   ├── app/src/main/java/com/tanke/app/
│   │   ├── MainActivity.kt         Interfaz y flujo de usuario
│   │   ├── DiscoveryService.kt     Descubrimiento UDP de dispositivos
│   │   ├── LanTransferServer.kt    Servidor HTTP receptor
│   │   ├── TransferSender.kt       Envío y compresión ZIP
│   │   └── ReceiveStorage.kt       Guardado y extracción segura de ZIP
│   └── README.md                   Detalle de la app Android
├── windows/                        App Windows (WPF, .NET 10)
│   ├── Tanke.Windows/
│   │   ├── MainWindow.xaml(.cs)    Interfaz y flujo de usuario
│   │   ├── TankeNetworkService.cs  Descubrimiento + servidor HTTP + envío
│   │   └── App.xaml(.cs)           Arranque y registro de errores
│   └── README.md                   Detalle de la app Windows
├── docs/
│   ├── PROTOCOLO.md                Especificación del protocolo
│   ├── SEGURIDAD.md                Modelo de seguridad, límites y riesgos
│   └── COMPILAR.md                 Compilación y publicación de ambas apps
├── CHANGELOG.md
└── LICENSE
```

## Descargas

Los ejecutables listos para usar están en **[Releases](https://github.com/moltenisoy/tanke/releases/latest)**:

| Archivo | Plataforma | Requisitos |
|---|---|---|
| `Tanke.exe` | Windows 10/11 x64 | Ninguno (autocontenido) |
| `Tanke.apk` | Android 8.0 o superior | Permitir instalar desde esta fuente |

> El APK de la release está firmado con la clave *debug*: sirve para uso personal, no para
> publicar en Google Play. Para distribuir de verdad, firmalo con tu propia clave
> ([`docs/COMPILAR.md`](docs/COMPILAR.md)).

## Compilar

Resumen (instrucciones completas en [`docs/COMPILAR.md`](docs/COMPILAR.md)):

```powershell
# Android (requiere JDK 17 o 21 y Android SDK 35)
cd android
.\gradlew.bat assembleDebug

# Windows (requiere .NET SDK 10)
cd windows
dotnet publish .\Tanke.Windows\Tanke.Windows.csproj -c Release -r win-x64 `
  --self-contained true /p:PublishSingleFile=true `
  /p:IncludeNativeLibrariesForSelfExtract=true -o ..
```

> Los ejecutables (`.exe`, `.apk`) **no se versionan** en este repositorio: son artefactos
> de compilación y se distribuyen como *Releases*.

## Límites conocidos

- Máximo **10 GB** por carpeta enviada o recibida (sin comprimir) y 10 GB por cuerpo HTTP.
- Máximo **20 000 entradas** por ZIP y **64 niveles** de carpetas.
- Un archivo suelto no tiene tope propio más allá del límite de cuerpo (10 GB).
- No se transfieren enlaces simbólicos, puntos de montaje ni reparse points: se rechazan.
- No hay reanudación de transferencias interrumpidas.
- No hay autenticación, cifrado ni verificación de identidad del otro extremo.

## Seguridad

Tanke está pensado para **redes locales de confianza**. Cualquier equipo en la misma red
puede enviar archivos al receptor mientras la app esté abierta. Leé
[`docs/SEGURIDAD.md`](docs/SEGURIDAD.md) antes de usarlo en una red compartida.

## Licencia

Ver [`LICENSE`](LICENSE).

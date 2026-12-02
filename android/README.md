# Tanke para Android

Cliente Android de Tanke: descubre equipos Tanke en la misma Wi-Fi y permite enviar y
recibir archivos y carpetas.

| | |
|---|---|
| Paquete | `com.tanke.app` |
| Versión | 1.0.0 |
| Android mínimo | 8.0 (API 26) |
| Android objetivo | 15 (API 35) |
| Lenguaje | Kotlin 2.0.21 |
| Dependencias externas | **ninguna** (solo Android SDK y `org.json`) |

---

## Qué hace

- **Descubrimiento** por difusión UDP en el puerto `39876`.
- **Recepción** por HTTP local en TCP `39877`, mientras la app está abierta.
- **Envío** de uno o varios archivos elegidos con el selector del sistema.
- **Envío de carpetas completas** como ZIP, conservando la estructura interna.
- **Recepción de carpetas**: extrae el ZIP en una carpeta nueva con el nombre del ZIP.
- **Límite de 10 GB** de contenido sin comprimir por carpeta enviada o recibida.
- **Carpeta de recepción configurable** con el selector del sistema (SAF).

## Pantalla principal

- **Carpeta de recepción**: muestra dónde se va a guardar y permite cambiarla.
- **Dispositivos cercanos**: lista de equipos Tanke detectados, con botones para enviar
  archivos o una carpeta a cada uno.
- **Barra de estado**: progreso y resultado de la última operación.

---

## Dónde se guardan los archivos recibidos

Hay dos modos, y la app **no** crea una carpeta propia oculta:

1. **Carpeta elegida por el usuario** (recomendado). Con **Elegir carpeta** se abre el
   selector del sistema y se guarda ahí, con permiso persistente. No requiere permisos
   especiales.
2. **Raíz del almacenamiento interno**. Es el modo por defecto y necesita el permiso
   *Acceso a todos los archivos* (`MANAGE_EXTERNAL_STORAGE`). Si no está concedido, la app
   lo pide y, mientras tanto, no puede recibir en ese modo.

> No existe una carpeta `Descargas/Tanke Received` ni almacenamiento privado de la app:
> el texto de la sección anterior describe el comportamiento real del código actual.

Si ya existe un elemento con el mismo nombre, Tanke **no lo pisa**: agrega ` (2)`, ` (3)`, etc.

---

## Permisos

| Permiso | Motivo |
|---|---|
| `INTERNET`, `ACCESS_WIFI_STATE` | Transferencias y difusión en la red local |
| `CHANGE_WIFI_MULTICAST_STATE` | Recibir difusiones UDP (bloqueo multicast) |
| `MANAGE_EXTERNAL_STORAGE` | Escribir en la raíz del almacenamiento (opcional) |
| `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion=29`) | Lo mismo en Android 10 o anterior |

`MANAGE_EXTERNAL_STORAGE` es un permiso sensible: Google Play exige justificarlo y suele
rechazarlo. Si vas a publicar en la tienda, usá solo el modo de carpeta elegida.

---

## Cómo está organizado el código

```
app/src/main/java/com/tanke/app/
├── MainActivity.kt         Interfaz (construida en código, sin XML) y flujo de usuario
├── DiscoveryService.kt     Difusión/escucha UDP y tabla de pares
├── LanTransferServer.kt    Servidor HTTP receptor (sockets, parser, chunked, cuerpo)
├── TransferSender.kt       Envío por HTTP y compresión ZIP de carpetas
└── ReceiveStorage.kt       Destino de guardado, nombres únicos y extracción segura de ZIP
```

Puntos de diseño:

- La interfaz se arma en Kotlin, sin layouts XML, para mantener el APK chico.
- El servidor HTTP está escrito a mano (sin frameworks) con validación estricta de
  cabeceras y límites de tamaño. Ver [`../docs/PROTOCOLO.md`](../docs/PROTOCOLO.md).
- La extracción de ZIP valida rutas (`../`, rutas absolutas, profundidad, duplicados)
  y usa un presupuesto de bytes para evitar bombas de compresión.
- El identificador del dispositivo es `Settings.Secure.ANDROID_ID`; se difunde por la LAN.
  Ver [`../docs/SEGURIDAD.md`](../docs/SEGURIDAD.md).

---

## Compilar

Requiere **JDK 17 o 21** (no 22+) y Android SDK 35. El proyecto trae el Gradle Wrapper:

```powershell
cd android
.\gradlew.bat assembleDebug
```

El APK queda en `app\build\outputs\apk\debug\app-debug.apk`.

Para copiarlo a la raíz del repositorio:

```powershell
Copy-Item .\app\build\outputs\apk\debug\app-debug.apk ..\Tanke.apk -Force
```

Instalación directa:

```powershell
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

El APK de desarrollo se firma con la clave *debug* local de Gradle: sirve para probar, no
para publicar. Firma de release y pasos completos en [`../docs/COMPILAR.md`](../docs/COMPILAR.md).

---

## Requisitos de red

- Windows y Android en la **misma red Wi-Fi**.
- La red debe permitir comunicación entre clientes y difusión local. Las redes de invitados
  y las corporativas con aislamiento de clientes no funcionan.
- No hace falta Internet ni abrir puertos en el router.

---

## Limitaciones conocidas

- La recepción funciona solo mientras la app está abierta.
- Máximo 10 GB por carpeta y 20 000 entradas por ZIP.
- No se reanudan transferencias interrumpidas.
- Sin autenticación ni cifrado: solo para redes de confianza.

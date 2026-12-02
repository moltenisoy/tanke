# Historial de cambios

Formato basado en [Keep a Changelog](https://keepachangelog.com/es-ES/1.1.0/).
Versionado según [SemVer](https://semver.org/lang/es/).

## [1.0.0] — 2026-11-25

Primera versión documentada y publicada. Estado funcional en Android y Windows.

### Añadido

- Descubrimiento automático de dispositivos en la red local por difusión UDP (`39876`),
  con caducidad de pares y botón de búsqueda manual.
- Transferencia de archivos por HTTP local (`39877`) mediante `POST /upload`.
- Envío y recepción de carpetas completas: compresión ZIP al enviar y extracción al recibir
  (`POST /upload-zip`), conservando la estructura interna.
- Endpoint `GET /info` con identidad del dispositivo.
- Recepción en carpeta configurable:
  - Windows: `Descargas\Tanke` por defecto, cambiable desde la interfaz.
  - Android: raíz del almacenamiento interno o carpeta elegida con el selector del sistema.
- Nombres únicos sin sobrescritura: sufijos ` (1)`, ` (2)`…
- Arrastrar y soltar archivos y carpetas en la app de Windows.
- Barra de estado y progreso en ambas apps.
- Registro de errores de arranque en `%LOCALAPPDATA%\Tanke\startup.log` (Windows).
- Gradle Wrapper (`8.10.2`) en el proyecto Android, para compilar sin instalar Gradle.
- Documentación: `README.md`, `docs/PROTOCOLO.md`, `docs/SEGURIDAD.md`, `docs/COMPILAR.md`,
  y un README por plataforma.

### Seguridad

- Validación estricta de cabeceras HTTP: tamaño total, cantidad, líneas, claves duplicadas.
- Límite de cuerpo por `Content-Length` o `chunked`, con tope de 10 GB en ambos casos.
- Protección contra *zip slip*: se rechazan rutas absolutas, `..`, `.` y `//`, y se verifica
  que cada ruta resuelta quede dentro de la carpeta de destino.
- Protección contra *zip bomb*: 20 000 entradas, 10 GB descomprimidos y 10 GB comprimidos,
  64 niveles de profundidad y 4096 bytes de ruta.
- Rechazo de enlaces simbólicos, puntos de montaje y reparse points.
- Saneado de nombres y bloqueo de nombres reservados de Windows (`CON`, `NUL`, `COM1`…).
- Escritura en archivo temporal y movimiento final, con limpieza ante error.
- Tiempos de espera de conexión, cabeceras y lectura; límite de conexiones concurrentes.

### Limitaciones conocidas

- Sin autenticación, cifrado ni verificación de identidad del otro extremo.
- Sin reanudación de transferencias interrumpidas.
- La recepción requiere que la app esté abierta.
- `MANAGE_EXTERNAL_STORAGE` en Android limita la publicación en Google Play.

# Tanke para Windows

Cliente Windows de Tanke: descubre móviles Tanke en la misma Wi-Fi y permite enviar y
recibir archivos y carpetas.

| | |
|---|---|
| Ejecutable | `Tanke.exe` (WPF, .NET 10, autocontenido) |
| Arquitectura | `win-x64` |
| Proyecto | `Tanke.Windows/Tanke.Windows.csproj` |
| Dependencias externas | **ninguna** (solo .NET 10) |

---

## Uso

1. Abrí `Tanke.exe`. La primera vez, Windows puede preguntar si se permite el acceso a
   redes privadas: aceptá **solo** para la red de confianza.
2. Abrí Tanke en el móvil y conectá ambos a la misma Wi-Fi.
3. En **Dispositivos** aparece el móvil. Seleccionalo.
4. Enviá con **Elegir archivos**, **Elegir carpeta**, o arrastrando archivos y carpetas a
   la zona de envío.

Lo recibido se guarda inicialmente en `Descargas\Tanke` (dentro de tu perfil de usuario).
Se puede cambiar con **Cambiar**; la app crea la carpeta si no existe.

## Comportamiento de las transferencias

- Las carpetas se comprimen en un ZIP temporal durante el envío y se reconstruyen como
  carpetas al recibirlas.
- Si ya existe un elemento con ese nombre, Tanke **conserva el existente** y guarda el nuevo
  con un sufijo: `nombre (1).ext`, `nombre (2).ext`…
- La recepción está activa **mientras la app está abierta**.

---

## Red local

- Descubrimiento: UDP IPv4 en el puerto `39876` (difusión).
- Transferencia: HTTP en TCP `39877`.
- No hace falta Internet ni abrir puertos en el router.

Firewall: si Windows bloquea la app, habilitá `Tanke.exe` para redes **privadas**, o creá
reglas de entrada para UDP 39876 y TCP 39877.

> No uses una red Wi-Fi pública o compartida para transferir archivos privados: Tanke no
> cifra ni autentica. Ver [`../docs/SEGURIDAD.md`](../docs/SEGURIDAD.md).

---

## Cómo está organizado el código

```
Tanke.Windows/
├── App.xaml, App.xaml.cs           Arranque; si falla, escribe startup.log y muestra un aviso
├── MainWindow.xaml                 Interfaz (XAML)
├── MainWindow.xaml.cs             Lista de dispositivos, selección, envío y carpeta de destino
├── TankeNetworkService.cs         UDP + servidor HTTP + cliente HTTP + ZIP
├── Tanke.Windows.csproj           Proyecto WPF, net10.0-windows, salida "Tanke"
└── app.manifest                   Ejecución como usuario normal (asInvoker)
```

Puntos de diseño:

- Toda la red vive en `TankeNetworkService.cs`: es la pieza a revisar si algo no conecta.
- El servidor HTTP está escrito sobre `TcpListener`, con validación estricta de cabeceras,
  límites de tamaño y escritura en archivo temporal antes de mover al destino final.
- Los ZIP se extraen primero en una carpeta de *staging* y se validan contra la raíz de
  destino antes de mover: nada queda a medio extraer si el archivo es malicioso.
- No se transfieren enlaces simbólicos ni puntos de montaje (se rechazan con un error claro).

Si la app no arranca, el detalle queda en:

```
%LOCALAPPDATA%\Tanke\startup.log
```

---

## Compilar el ejecutable

Requiere **.NET SDK 10**. Desde esta carpeta:

```powershell
dotnet publish .\Tanke.Windows\Tanke.Windows.csproj -c Release -r win-x64 `
  --self-contained true `
  /p:PublishSingleFile=true `
  /p:IncludeNativeLibrariesForSelfExtract=true `
  -o ..
```

El resultado principal es `Tanke.exe` en la raíz del repositorio (~173 MB, autocontenido:
no necesita .NET instalado en el equipo de destino). También se genera `Tanke.pdb`, que no
hace falta distribuir.

Pasos detallados, firma y publicación de releases en [`../docs/COMPILAR.md`](../docs/COMPILAR.md).

---

## Limitaciones conocidas

- Solo Windows x64.
- Máximo 10 GB por carpeta y 20 000 entradas por ZIP.
- No hay reanudación de transferencias interrumpidas.
- Sin autenticación ni cifrado: solo para redes de confianza.
- El icono de plataforma en la lista de dispositivos no distingue Android de Windows.

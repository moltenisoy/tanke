# Seguridad de Tanke

Este documento describe **qué protege Tanke, qué no protege y por qué**. Está pensado para
que puedas decidir en qué redes usarlo.

Resumen en una línea: Tanke es una herramienta de red local de confianza. **No** es un
sistema de intercambio seguro y **no** debe exponerse a Internet.

---

## 1. Modelo de confianza

Tanke asume que:

1. La red Wi-Fi es de confianza (tu casa, tu oficina).
2. No hay atacantes con acceso a esa red.
3. El usuario elige a qué dispositivo envía.

Bajo esas tres suposiciones, cualquier persona en la misma red puede:

- **ver** que existe un dispositivo Tanke (`/info`, difusión UDP),
- **enviar** archivos al receptor mientras la app esté abierta,
- **leer** el contenido de una transferencia en curso si puede capturar tráfico.

Si alguna de esas suposiciones no se cumple, Tanke no es la herramienta adecuada.

---

## 2. Qué NO tiene

| Ausencia | Consecuencia |
|---|---|
| Autenticación | Cualquier equipo de la LAN puede hacer `POST /upload` |
| Cifrado (TLS/HTTPS) | El contenido viaja en claro; se puede leer con `tcpdump`/Wireshark |
| Verificación de identidad | Un atacante puede anunciarse con el `id` o el nombre de otro equipo |
| Control de acceso por IP | No hay lista blanca de orígenes |
| Firma de código | El `.exe` no está firmado → SmartScreen puede advertir |
| Firma de release | El APK se firma con la clave **debug** de Gradle |

Por diseño: el objetivo es que funcione sin configuración, sin cuentas y sin Internet.
Ese objetivo es incompatible con un modelo de seguridad fuerte.

---

## 3. Superficie expuesta

### 3.1 UDP 39876 (descubrimiento)

- Acepta `TANKE_DISCOVER_V1` de cualquiera y responde con `id`, nombre y puerto HTTP.
- Un tercero puede **enumerar** los dispositivos Tanke de la red.
- Un tercero puede **suplantar** un dispositivo enviando respuestas con otro `id`.
- No procesa datos: un mensaje malformado se descarta sin efecto.

### 3.2 TCP 39877 (transferencia)

- Escucha en `0.0.0.0` (todas las interfaces), no solo en la Wi-Fi.
- `GET /info`: sin autenticación, revela nombre del equipo y plataforma.
- `POST /upload` y `/upload-zip`: sin autenticación, **escriben en disco**.
- Un atacante puede llenar el disco: hasta 10 GB por petición, con 4 en paralelo en
  Windows y hasta 12 en cola en Android.

### 3.3 Salida (envío)

- El emisor se conecta a `http://<ip>:<puerto>` **sin proxy** y sin validar el certificado
  (no hay certificado que validar).
- Si un atacante responde con el `id` de un dispositivo real, el emisor le enviará los
  archivos a él.

---

## 4. Mitigaciones implementadas

Aunque no hay autenticación, el código sí se defiende de los abusos más comunes:

| Riesgo | Mitigación |
|---|---|
| *Zip slip* (rutas `../`) | Rutas absolutas, `..`, `.` y `//` rechazadas; verificación de prefijo canónico antes de escribir |
| *Zip bomb* | Límite de 10 GB descomprimidos **y** 10 GB comprimidos, 20 000 entradas, 64 niveles |
| Enlaces simbólicos | Rechazados en origen (Windows) y en el destino de recepción |
| Nombres peligrosos | Saneado de caracteres inválidos + lista de nombres reservados de Windows |
| Sobrescritura silenciosa | Nunca se pisa un archivo: sufijo ` (n)` |
| Escritura parcial | Archivo temporal `.tanke-*.part` y movimiento final; limpieza ante error |
| Cabeceras abusivas | Máx. 32 KB, 100 cabeceras, 8192 bytes por línea, sin duplicados |
| Cuerpo infinito | `Content-Length` obligatorio o `chunked` con tope de 10 GB |
| Conexiones colgadas | Tiempos de espera de conexión, cabeceras y lectura |
| Saturación | Límite de conexiones simultáneas (4 en Windows, 4+cola en Android) |
| Rutas de salida | Toda ruta del ZIP se reconstruye y se valida contra la raíz de destino |

---

## 5. Datos que guarda en el dispositivo

| Dato | Dónde | Para qué |
|---|---|---|
| Identificador de dispositivo | Android: `ANDROID_ID` (leído, no modificado). Windows: `%LOCALAPPDATA%\Tanke\device-id.txt` | Que la otra app muestre un peer estable |
| Carpeta de recepción elegida | `SharedPreferences` (`tanke_settings`) en Android | Recordar la elección |
| Registro de arranque | `%LOCALAPPDATA%\Tanke\startup.log` (solo si falla el arranque en Windows) | Diagnóstico |

No hay telemetría, ni analítica, ni conexiones a servidores externos. Tanke no abre
conexiones a Internet: solo habla con direcciones de la LAN.

> Nota: en Android se usa `ANDROID_ID` como identificador y ese valor se difunde por la red
> local. No es un dato personal, pero es estable por instalación y dispositivo.

---

## 6. Permisos sensibles

### Android

- `INTERNET`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`: necesarios para descubrir y transferir.
- `MANAGE_EXTERNAL_STORAGE` (**acceso a todos los archivos**): se pide solo para poder
  escribir en la raíz del almacenamiento. Si no lo concedés, Tanke funciona igual eligiendo
  una carpeta con el selector del sistema (SAF), que es la vía recomendada.
- `WRITE_EXTERNAL_STORAGE` con `maxSdkVersion=29`: solo para Android 10 o anterior.

**Para publicar en Google Play**, `MANAGE_EXTERNAL_STORAGE` requiere una declaración
justificada y suele ser rechazada para apps que no son de administración de archivos. Para
distribuir el APK fuera de la tienda no hay problema.

### Windows

- La app escucha en los puertos 39876/UDP y 39877/TCP. El firewall puede pedir permiso la
  primera vez; hay que permitirlo **solo para redes privadas**.
- No requiere privilegios de administrador (`asInvoker`).

---

## 7. Recomendaciones de uso

1. Usá Tanke solo en redes propias o de confianza.
2. En Windows, permití la app únicamente en el perfil **Privada** del firewall.
3. No abras los puertos 39876/39877 en el router ni hagas *port forwarding*.
4. Cerrá la app cuando no la estés usando: sin app abierta no hay nada escuchando.
5. Evitá redes de invitados, hoteles, aeropuertos y Wi-Fi públicas.
6. Si tu router permite *aislamiento de clientes*, activalo cuando no transfieras.
7. Para distribuir el APK, firmalo con una clave de release propia (ver `docs/COMPILAR.md`).

---

## 8. Mejoras posibles (no implementadas)

En orden de impacto, si algún día se quiere endurecer:

1. **Token compartido**: un PIN de 6 dígitos mostrado en el receptor; el emisor debe
   incluirlo en una cabecera. Corta el 90 % de los abusos con muy poco código.
2. **Confirmación en el receptor**: aceptar cada transferencia entrante de forma explícita.
3. **TLS con certificado autofirmado + huella verificada por descubrimiento**.
4. **Lista blanca de dispositivos** por `id` tras la primera aceptación.
5. **Límite de tasa por IP** y cuota de disco.
6. **Firma de código** del ejecutable y de release del APK.

---

## 9. Reportar un problema

Si encontrás una vulnerabilidad, no abras un *issue* público con los pasos de explotación.
Describí el impacto y un canal de contacto en un *issue* privado o por mensaje directo al
mantenedor del repositorio.

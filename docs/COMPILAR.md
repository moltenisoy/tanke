# Compilar y publicar Tanke

Instrucciones verificadas sobre el código de este repositorio.

---

## 1. Requisitos comunes

| Herramienta | Versión | Para qué |
|---|---|---|
| Git | cualquiera reciente | Clonar el repositorio |
| **JDK** | **17 o 21** | Compilar Android. **No uses 22 o superior** |
| Android SDK | plataforma **35** + build-tools | Compilar Android |
| **.NET SDK** | **10.0** | Compilar Windows |

> ⚠️ **JDK 22, 23 o superior rompen la compilación de Android.** El *Android Gradle Plugin*
> 8.7.3 no los soporta y el error que muestra Gradle no lo dice: solo imprime
> `What went wrong: 27` (el número de la versión). Si `java -version` te da 22 o más,
> apuntá `JAVA_HOME` a un JDK 17 o 21 antes de compilar.

Instalación del JDK correcto (Windows, con `winget`):

```powershell
winget install EclipseAdoptium.Temurin.21.JDK
```

---

## 2. Android

### 2.1 Dependencias

El proyecto **incluye el Gradle Wrapper** (`android/gradlew.bat`), que descarga
Gradle 8.10.2 automáticamente. No hace falta instalar Gradle a mano.

Necesitás:

- JDK 17 o 21 en `JAVA_HOME` (o en el `PATH` delante del JDK del sistema).
- Android SDK con la plataforma 35 instalada.
- La ubicación del SDK en la variable `ANDROID_HOME`, o en `android/local.properties`:

  ```properties
  sdk.dir=C\:\\Users\\<usuario>\\AppData\\Local\\Android\\Sdk
  ```

  `local.properties` **no se versiona** (está en `.gitignore`) porque la ruta es de cada equipo.

Comprobación rápida del entorno:

```powershell
java -version      # debe decir 17.x o 21.x
echo $env:JAVA_HOME
echo $env:ANDROID_HOME
```

### 2.2 Compilar

```powershell
cd android
.\gradlew.bat assembleDebug
```

Resultado:

```
android\app\build\outputs\apk\debug\app-debug.apk
```

El APK de desarrollo se firma con la clave *debug* local de Gradle: sirve para instalar
por `adb` o por archivo, **no** para publicar en una tienda.

### 2.3 Tareas útiles

```powershell
.\gradlew.bat clean            # borra build/
.\gradlew.bat assembleRelease  # requiere configurar firma (ver 2.4)
.\gradlew.bat lint             # análisis estático
.\gradlew.bat --stop           # detiene el daemon de Gradle
```

Si Gradle se queda sin memoria, ajustá `android/gradle.properties`
(`org.gradle.jvmargs=-Xmx3g` es el valor actual).

### 2.4 Firmar un APK de release

1. Generá una clave (guardala fuera del repositorio):

   ```powershell
   keytool -genkeypair -v -keystore tanke-release.jks -alias tanke `
     -keyalg RSA -keysize 4096 -validity 10000
   ```

2. Creá `android/keystore.properties` (ya está en `.gitignore`):

   ```properties
   storeFile=C:/ruta/segura/tanke-release.jks
   storePassword=...
   keyAlias=tanke
   keyPassword=...
   ```

3. Agregá la configuración de firma en `app/build.gradle.kts` y ejecutá
   `.\gradlew.bat assembleRelease`.

Nunca subas el `.jks` ni `keystore.properties` al repositorio. Si perdés la clave, no vas a
poder actualizar la app publicada.

### 2.5 Instalar en el teléfono

```powershell
adb install -r android\app\build\outputs\apk\debug\app-debug.apk
```

O copiá el APK al teléfono y abrilo (Android pedirá permitir la instalación de esa fuente).

---

## 3. Windows

### 3.1 Dependencias

- .NET SDK 10. Comprobalo con:

  ```powershell
  dotnet --version    # debe empezar con 10.
  ```

  Si falta: `winget install Microsoft.DotNet.SDK.10`

### 3.2 Compilar

```powershell
cd windows
dotnet build .\Tanke.Windows\Tanke.Windows.csproj -c Release
```

### 3.3 Publicar el ejecutable único

```powershell
cd windows
dotnet publish .\Tanke.Windows\Tanke.Windows.csproj -c Release -r win-x64 `
  --self-contained true `
  /p:PublishSingleFile=true `
  /p:IncludeNativeLibrariesForSelfExtract=true `
  -o ..
```

Resultado en la raíz del repositorio:

```
Tanke.exe     (~173 MB, autocontenido: no requiere .NET instalado en el equipo destino)
Tanke.pdb     (símbolos de depuración; no hace falta distribuirlo)
```

`-o ..` deja el ejecutable en la raíz; si preferís una carpeta aparte, cambiá el destino
(por ejemplo `-o ..\publish_output`, que ya está en `.gitignore`).

El ejecutable es autocontenido y de archivo único: al arrancar se descomprime en la carpeta
temporal del usuario, por eso el primer inicio puede tardar un par de segundos.

### 3.4 Ejecutar sin publicar

```powershell
dotnet run --project .\Tanke.Windows\Tanke.Windows.csproj
```

---

## 4. Verificación rápida

Después de compilar, comprobá que las dos apps se ven:

1. Abrí `Tanke.exe` en la PC y Tanke en el teléfono, con la misma Wi-Fi.
2. En pocos segundos cada uno debe listar al otro.
3. Enviá un archivo chico en ambos sentidos.
4. Enviá una carpeta con subcarpetas y verificá que se reconstruya igual.
5. Revisá que un archivo repetido llegue como `nombre (1).ext` sin pisar el anterior.

Si no se ven entre sí: revisá el perfil del firewall de Windows (debe permitir redes
privadas) y que la Wi-Fi no tenga aislamiento de clientes.

---

## 5. Artefactos y versiones

Los binarios **no se versionan** en el repositorio:

```
*.apk, *.exe, *.pdb, publish_output/
```

Se distribuyen como *Releases* de GitHub. Para publicar una versión:

1. Actualizá `versionCode` y `versionName` en `android/app/build.gradle.kts`.
2. Anotá el cambio en `CHANGELOG.md`.
3. Compilá ambos artefactos con los comandos de arriba.
4. Creá el tag y la release:

   ```powershell
   git tag -a v1.0.0 -m "Tanke 1.0.0"
   git push origin v1.0.0
   ```

5. Adjuntá `Tanke.exe` y `Tanke.apk` a la release.

> GitHub rechaza archivos de más de 100 MB por push normal. El `.exe` pesa ~173 MB:
> por eso va como adjunto de release y no dentro del historial de Git.

---

## 6. Estructura de compilación

```
android/
├── gradlew, gradlew.bat          Wrapper (sí se versiona)
├── gradle/wrapper/               gradle-wrapper.jar + properties (sí se versionan)
├── local.properties              Ruta del SDK (NO se versiona)
└── app/build/                    Salida de compilación (NO se versiona)

windows/
└── Tanke.Windows/bin, obj/       Salida de compilación (NO se versiona)
```

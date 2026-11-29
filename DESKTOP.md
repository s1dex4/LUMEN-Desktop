# LUMEN Desktop

LUMEN Desktop is the Windows-first desktop target of this repository. It uses Kotlin, Compose Multiplatform and the JVM target.

## Requirements

- JDK 21
- On Windows, WiX Toolset 3 on `PATH` to build the installer or MSI
- CMake and a working C/C++ toolchain if rebuilding native Automix components

## Run on Windows

```bat
gradlew.bat :desktopApp:run
```

## Build

Packaged application folder (includes a bundled Java runtime):

```bat
gradlew.bat :desktopApp:createDistributable
```

Windows installer:

```bat
gradlew.bat :desktopApp:packageExe
```

MSI:

```bat
gradlew.bat :desktopApp:packageMsi
```

The packaged application is staged under:

```text
desktopApp/build/compose/binaries/main/app/LUMEN/
```

## Yandex Music connection

The account dialog uses Yandex OAuth Device Flow: LUMEN displays a one-time code, opens the Yandex verification page, and polls until the user approves the device. Manual OAuth-token entry is also available as a fallback. The token is validated before saving and protected with Windows DPAPI on Windows. Do not commit the token, paste it into an issue, or share it.

The Yandex Music integration is unofficial and has not yet been declared stable. A successful compilation does not guarantee that every catalogue, playback, lyrics or My Wave endpoint is available for every account.

## Other platforms

The Compose Desktop target can also be built on Linux and macOS with JDK 21. Packaging uses the native tooling for the target operating system; see `.github/workflows/release.yml` for the current CI packaging jobs.

# LUMEN Desktop

LUMEN is a Windows-first desktop music player built on the RamBox desktop application architecture, with Yandex Music as its primary catalogue and streaming provider.

## Current migration

This repository is the LUMEN fork of [RamBox](https://github.com/raihan-dev404/RamBox). It retains the upstream project's GPL-3.0 licensing and applicable copyright notices. See [LICENSE](LICENSE) and [NOTICE.md](NOTICE.md).

- Windows desktop application built with Kotlin and Compose Multiplatform.
- Yandex Music account connection using an OAuth token stored with Windows DPAPI.
- Yandex Music search, artist and album pages, saved tracks, playlists and history adapter.
- Yandex Music stream resolution and My Wave radio.
- Yandex Music LRC lyrics with plain-text fallback.
- Existing desktop queue, playback UI, lyrics panel, tray and system media controls.

The Yandex Music integration is unofficial and uses endpoints that may change without notice. It requires an eligible Yandex Music account and applicable playback access. No music files are hosted by LUMEN.

## Build on Windows

Install JDK 21 and WiX Toolset 3, then run:

    gradlew.bat :desktopApp:packageExe

For a portable package:

    gradlew.bat :desktopApp:createDistributable

See [DESKTOP.md](DESKTOP.md) for platform packaging details.

## Upstream attribution

RamBox is a modified GPL-3.0 version of BitChord. This fork preserves the upstream license and notices; see [NOTICE.md](NOTICE.md) for the original project attribution.
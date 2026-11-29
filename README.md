# LUMEN

**LUMEN** is a Windows-first desktop music player built on the Compose Multiplatform desktop foundation from [RamBox](https://github.com/raihan-dev404/RamBox), adapted to use **Yandex Music** as its primary catalogue and playback service.

> **Development status:** this repository is in active migration. No stable LUMEN installer is published yet. The Yandex integration and Windows packaging must pass CI and real-account playback testing before a release is declared.

## Direction

- Yandex Music search and catalogue browsing
- Playback using Yandex Music stream metadata
- Personalised **Моя волна** station
- Liked tracks, saved playlists and playlist editing
- Synced LRC lyrics with plain-text fallback
- Desktop queue, Now Playing, lyrics panel, audio controls and local music support
- Windows-native window chrome, media controls and system tray inherited from the desktop foundation

Some features are still being adapted or verified against a real Yandex Music account. An item in the list does not mean every API endpoint has been runtime-tested in this fork.

## Windows development build

The desktop target uses **JDK 21**.

Run the desktop application:

```bat
gradlew.bat :desktopApp:run
```

Build the packaged application folder:

```bat
gradlew.bat :desktopApp:createDistributable
```

Build the Windows installer (WiX Toolset 3 must be available on `PATH`):

```bat
gradlew.bat :desktopApp:packageExe
```

Build the MSI:

```bat
gradlew.bat :desktopApp:packageMsi
```

The packaged application includes its Java runtime and native audio dependencies. See [DESKTOP.md](DESKTOP.md) for platform-specific notes.

## Yandex Music account

LUMEN connects through Yandex OAuth Device Flow: the app shows a short one-time code, opens Yandex's verification page, and waits for account approval. A manually supplied OAuth token is available as a fallback. The account is checked before the access token is saved. On Windows it is protected with **Windows DPAPI** and is not stored in the repository or a plaintext preferences file.

Treat OAuth codes and tokens like passwords. Do not paste them into public issues, commit them, or send them to other people.

The Yandex Music API used by this project is unofficial and may change without notice. LUMEN is an independent third-party client and is not affiliated with or endorsed by Yandex. Use of Yandex Music remains subject to Yandex's terms and the laws that apply where you live.

## Upstream and attribution

This repository is a fork/adaptation of [RamBox](https://github.com/raihan-dev404/RamBox), which itself includes work from [BitChord](https://github.com/Kushagra-Singh/BitChord) and other open-source projects. Original source notices and third-party credits are retained; see [NOTICE.md](NOTICE.md).

LUMEN-specific changes include replacing the built-in YouTube Music catalogue path with the Yandex Music integration, adapting account handling, playback resolution, library/playlist access and lyrics lookup, and renaming the desktop product.

## License

LUMEN is distributed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE). If you distribute a modified build, you must comply with the GPL-3.0 terms, including making the corresponding source available under the same license and retaining applicable copyright and attribution notices.

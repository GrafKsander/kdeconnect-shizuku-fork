# KDE Connect for Android — Shizuku fork

KDE Connect lets your phone communicate with other devices over your local network. This unofficial Android fork retains the core KDE Connect functionality and adds clipboard features described below.

## Features

The standard KDE Connect features include:

- **Shared text clipboard** — copy and paste text between your phone and compatible devices.
- **Notification sync** — receive Android notifications on connected devices.
- **File and URL sharing** between devices.
- **Multimedia remote control** and other KDE Connect integrations.

Communication takes place over the local network and uses TLS encryption.

## What this fork adds

- **Image clipboard synchronization** — a separate plugin for sending and receiving clipboard images with compatible devices. This is an extension; standard KDE Connect clients do not implement this image clipboard plugin.
- **Local clipboard history** — keeps copied text and images on the Android device, with filters, pinned entries, and configurable history limits and retention.

The original KDE Connect text clipboard plugin and its standard protocol are retained. Image clipboard synchronization is an independent plugin and does not replace the standard text clipboard functionality.

### Image clipboard sync with Windows

To synchronize clipboard images with a Windows PC, install [Clipboard Mini Bridge](https://github.com/GrafKsander/clipboard-mini-bridge). It is a lightweight companion app for this Android fork. The standard KDE Connect desktop client does not support this fork's image clipboard extension.

### About Shizuku

This project is based on an earlier Shizuku-enabled KDE Connect fork. Shizuku support was already present in that base project; it is not a feature originally introduced by this fork.

## Installation

Check the repository's [Releases](https://github.com/GrafKsander/kdeconnect-shizuku-fork/releases) page for available APK builds. You will also need KDE Connect on the device you want to connect to. Image clipboard synchronization requires a peer that supports this fork's image clipboard extension.

## Building

Requirements: JDK 21 and Android SDK 37.

To build and run the standard debug checks:

```sh
./gradlew --no-daemon --console=plain assembleDebug lintDebug testDebugUnitTest
```

The debug APK is generated under `build/outputs/apk/debug/`.

Release signing is configured through environment variables in the build and is intended to be supplied by the maintainer's build environment or CI secrets. Do not commit personal release keystores or passwords.

## Credits

- [KDE Connect](https://github.com/KDE/kdeconnect-android) and its contributors for the original Android application.
- [Batestinha](https://github.com/Batestinha/kdeconnect-android-shizuku) for the Shizuku-enabled base fork.
- [Shoukaku39](https://github.com/Shoukaku39/kdeconnect-android-shizuku) for the earlier Shizuku clipboard work.

## License

KDE Connect is free software. See [COPYING](COPYING) and the files in [LICENSES](LICENSES) for the applicable license texts.

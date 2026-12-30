# RemoteDeskHub Android (v1.0.5)

The Android companion to [RemoteDeskHub](https://github.com/pluser007/RemoteDeskHub) — an integrated remote maintenance client for **SSH / VNC / RDP** sessions, targeting Android 7.0+ (`arm64-v8a`).

> **Motivation**: The built-in remote desktop client on Loongson laptops freezes during RDP sessions, so this tool was written from scratch for daily use. This repository hosts the Android edition.

[Gitee 镜像 / Chinese documentation](https://gitee.com/keyi-wong/RemoteDeskHubAndroid)

---

## Features

- **Unified session management**: grouping, search, connection history (up to 50), swipe between Sessions/History, quick connect, 1Remote / backup JSON import & export, credentials encrypted with AndroidKeyStore AES-256-GCM
- **SSH**: JSch ANSI 256-color terminal with scrollbar & two-finger history scrolling, SFTP file browser
- **VNC**: embedded pure-Kotlin RFB client (ZRLE/Tight/Zlib/Hextile/RRE/CoRRE/CopyRect/RAW), cursor shapes, optional SSH tunnel, touch & touchpad modes, pinch zoom centered on cursor, auto reconnect
- **RDP**: fully embedded FreeRDP 3 native libraries (`arm64-v8a`), no external RDP client needed; Touch / Touchpad input modes (Microsoft Remote Desktop style), common resolution presets, adaptive resolution, server cursor rendering, pinch zoom, virtual keys & Unicode/CJK input
- **UI**: temporary landscape/portrait toggle, fullscreen toolbar with Reset Zoom, per-protocol "Pinch to Zoom" and landscape options, grouped global settings (RDP/VNC/SSH/Debug), shareable debug log

## Installation

Download `RemoteDeskHub-Android-1.0.5.apk` from this repository's **[Releases](https://github.com/pluser007/RemoteDeskHubAndroid/releases)** and install it on an `arm64-v8a` Android 7.0+ device.

Data formats are compatible with the desktop `sessions.db` schema, 1Remote JSON and RemoteDeskHub full backup JSON, so sessions can be imported/exported between desktop and Android.

## Build from source

Requires JDK 17, Android SDK 35 and NDK (for rebuilding the bundled native libraries); the prebuilt `app/src/main/jniLibs/arm64-v8a/*.so` are already included.

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Related projects

| Platform | Repository |
|---|---|
| Desktop (LoongArch64 / UOS 20, C86 & ARM64 / Kylin V10 SP1) | [GitHub](https://github.com/pluser007/RemoteDeskHub) · [Gitee](https://gitee.com/keyi-wong/remote-desk-hub) |
| Android | This repository · [Gitee](https://gitee.com/keyi-wong/RemoteDeskHubAndroid) |

## License

GPL-3.0 — see [LICENSE](LICENSE). The bundled FreeRDP 3 / OpenSSL / cJSON / uriparser native libraries retain their respective upstream licenses.

---

## 中文简介

RemoteDeskHub 的 Android 端，用于在同一应用内管理 **SSH / VNC / RDP** 会话，支持会话分组、历史记录（最多 50 条）、1Remote 配置导入导出、AndroidKeyStore 加密保存凭据；SSH 终端与 SFTP、纯 Kotlin 实现的 VNC（可走 SSH 隧道）、以及内嵌 FreeRDP 3 原生库的 RDP（无需外部客户端），适配 `arm64-v8a` / Android 7.0+。

从本仓库 **Releases** 下载 `RemoteDeskHub-Android-1.0.5.apk` 安装即可；会话数据格式与桌面版 `sessions.db`、1Remote JSON、完整备份格式兼容，可在桌面端与 Android 端之间导入导出。

缘起：龙芯笔记本自带远程桌面在 RDP 时会卡死，因此自研此工具供日常使用。

完整变更见 [CHANGELOG.md](CHANGELOG.md)。

# RemoteDeskHub Android

The Android companion to [RemoteDeskHub](https://github.com/pluser007/RemoteDeskHub) — an integrated remote maintenance client for **SSH / VNC / RDP** sessions, targeting Android 7.0+ (`arm64-v8a`).

> **Motivation**: The built-in remote desktop client on Loongson laptops freezes during RDP sessions, so this tool was written from scratch for daily use. This repository hosts the Android edition.

[Gitee 镜像 / Chinese documentation](https://gitee.com/keyi-wong/RemoteDeskHubAndroid)

---

## Status

Repository initialization — source code and the first APK release (`v1.0.3-android`) will be published here shortly.

## Features

- Unified session management: grouping, search, history, quick connect, 1Remote / backup JSON import & export
- **SSH**: ANSI color terminal and SFTP file browser (JSch)
- **VNC**: embedded canvas, keyboard/mouse forwarding, cursor handling, optional SSH tunnel, password case-variant retry
- **RDP**: embedded canvas based on FreeRDP 3 native libraries (`arm64-v8a`), adaptive scaling, fullscreen
- Credentials encrypted with a device-bound AES-256 key in AndroidKeyStore

## Related projects

| Platform | Repository |
|---|---|
| Desktop (LoongArch64 / UOS 20, C86 & ARM64 / Kylin V10 SP1) | [GitHub](https://github.com/pluser007/RemoteDeskHub) · [Gitee](https://gitee.com/keyi-wong/remote-desk-hub) |
| Android | This repository · [Gitee](https://gitee.com/keyi-wong/RemoteDeskHubAndroid) |

## License

GPL-3.0 (to be included with the source release)

---

## 中文简介

RemoteDeskHub 的 Android 端，用于在同一应用内管理 **SSH / VNC / RDP** 会话，支持会话分组、历史记录、1Remote 配置导入导出、AndroidKeyStore 加密保存凭据，以及 SSH 终端与 SFTP、VNC（可走 SSH 隧道）、基于 FreeRDP 3 的 RDP 连接，适配 `arm64-v8a` / Android 7.0+。

缘起：龙芯笔记本自带远程桌面在 RDP 时会卡死，因此自研此工具供日常使用。

目前仓库初始化中，源码与首个 APK 版本（`v1.0.3-android`）稍后发布。

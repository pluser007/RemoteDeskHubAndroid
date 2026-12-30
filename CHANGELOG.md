# Changelog

All notable changes to RemoteDeskHub Android are documented in this file.

> **Note**: The Chinese-language documentation is maintained on the [Gitee mirror](https://gitee.com/keyi-wong/RemoteDeskHubAndroid).

## 1.0.5

- **Global options reorganized into four groups**: RDP / VNC / SSH / Debug, reachable from the "Global Options" menu
- **Independent RDP & VNC pinch-zoom and landscape switches**: `rdp_pinch_zoom` and `vnc_pinch_zoom` are stored separately (older `pinch_zoom` preference is migrated automatically); each protocol also has its own touch/touchpad input mode and landscape setting
- **SSH font size option** (sp) and **Debug log on/off + export** in the Debug group; removed the duplicate "Share Debug Log" menu entry
- **Group chip height fix**: chips no longer clip Chinese labels

## 1.0.4

- **Connection history raised to 50 entries** (was 10); long-pressing a history card offers "Save as Session" (named `host:port`) and "Delete History"; session names may be left blank and default to `host:port`
- **Main screen refinements**: compact toolbar, search toggled by a button next to the overflow menu, white overflow icon, IPv4 addresses masked as `a.b.*.*` with the port hidden in lists, swipe left/right between Sessions and History with slide animation, uniform card height
- **RDP / VNC touch & display**: one-tap temporary landscape/portrait switch without interrupting the connection, "Reset Zoom" button in fullscreen toolbar, pinch zoom centered on the remote cursor with cursor bitmaps scaled accordingly, server cursor rendering in touchpad mode, global "Pinch to Zoom" toggle, touchpad double-tap-and-hold drag sending button state with every move, common resolution presets with greyed-out inputs when "Adapt resolution to window" is checked, dedicated Touch / Touchpad mode toggle button
- **SSH terminal**: scrollbar and two-finger scrolling through history, auto-scroll to bottom after sending a command
- **Stability**: credential/certificate dialogs use the Activity context instead of the application context (fixes `BadTokenException` crash on RDP authentication), debug log appends immediately and can be shared from the main menu

## 1.0.3

- Initial Android edition: Kotlin + Gradle, `com.remotedeskhub.android`, Android 7.0+ (`arm64-v8a`)
- Compatible with the desktop `sessions.db` schema, 1Remote JSON and RemoteDeskHub backup formats; credentials encrypted with a device-bound AES-256-GCM key in AndroidKeyStore
- Embedded pure-Kotlin RFB/VNC client (ZRLE/Tight/Zlib/Hextile/RRE/CoRRE/CopyRect/RAW, cursor shapes, SSH tunnel, touch gestures, auto reconnect) and JSch SSH terminal + SFTP (ANSI 256-color)
- Fully embedded RDP via FreeRDP 3 native libraries (`arm64-v8a`), no external RDP client required
- Built-in debug log and 1Remote / full backup import & export

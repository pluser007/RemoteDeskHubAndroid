package com.remotedeskhub.android

/** Protocol identifiers, matching RemoteDeskHub desktop's protocolName(). */
enum class Protocol(val wire: String) {
    SSH("SSH"),
    VNC("VNC"),
    RDP("RDP");

    companion object {
        fun fromWire(s: String?): Protocol = when (s?.trim()?.uppercase()) {
            "VNC" -> VNC
            "RDP" -> RDP
            else -> SSH
        }
    }
}

/**
 * Session model mirroring desktop `struct Session` (v1.0.3) field-for-field so
 * backups and 1Remote JSON files stay interchangeable with the desktop app.
 */
data class Session(
    var id: Int = 0,
    var name: String = "",
    var protocol: Protocol = Protocol.SSH,
    var host: String = "",
    var port: Int = 22,
    var username: String = "",
    var password: String = "",      // plaintext in memory only
    var group: String = "默认分组",
    var tags: String = "",
    var notes: String = "",
    var width: Int = 1280,
    var height: Int = 800,
    var colorDepth: Int = 32,
    var fullScreen: Boolean = false,
    var sshTunnel: Boolean = false,
    var sshTunnelPort: Int = 22,
    var vncPassword: String = "",
    var vncEncoding: Int = 0,       // 0 auto, 1 tight, 2 ultra, 3 zrle, 4 zlib, 5 hextile, 6 raw
    var vncCompressLevel: Int = -1,
    var vncQualityLevel: Int = -1,
    var vncCursorMode: Int = 1,     // 0 server, 1 local, 2 both
    var domain: String = "",
    var rdpAdaptWindow: Boolean = false,
    var rdpAutoFullScreen: Boolean = false,
    var rdpDesktopScale: Int = 100,
    var rdpInputMode: Int = 0,       // 0 = direct touch (MS Touch), 1 = mouse pointer / trackpad
    var sshFontSize: Int = 0,        // 0 = follow global AppPrefs.sshFontSize; 10..28 = per-session sp
    var keyFile: String = "",
    var createdAt: String = "",
    var updatedAt: String = ""
) : java.io.Serializable {
    fun defaultPort(): Int = when (protocol) {
        Protocol.SSH -> 22
        Protocol.VNC -> 5900
        Protocol.RDP -> 3389
    }

    fun isValid(): Boolean = name.isNotBlank() && host.isNotBlank() && port in 1..65535

    /** Fill blank names with the full host:port so a name is never required. */
    fun ensureName() {
        if (name.isBlank() && host.isNotBlank()) name = "${host.trim()}:$port"
    }

    fun identity(): String = "${protocol.wire}|${name.trim().lowercase()}|${host.trim().lowercase()}|$port"

    fun copyForEdit(): Session = copy()
}

data class ConnectionHistory(
    var sessionId: Int = 0,
    var name: String = "",
    var protocol: String = "SSH",
    var host: String = "",
    var port: Int = 0,
    var username: String = "",
    var password: String = "",
    var connectedAt: String = ""
)

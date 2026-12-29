package com.remotedeskhub.android

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * JSON formats identical to desktop RemoteDeskHub v1.0.3:
 *  - 1Remote compatible connection array
 *  - RemoteDeskHubBackup full backup object
 * Files can be exchanged freely between desktop and Android.
 */
object DataIO {
    private const val BACKUP_FORMAT = "RemoteDeskHubBackup"
    private fun nowIso(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())

    private fun jBool(o: JSONObject, key: String, def: Boolean = false): Boolean =
        if (o.isNull(key)) def else o.optBoolean(key, def)

    private fun jInt(o: JSONObject, key: String, def: Int = 0): Int {
        if (o.isNull(key)) return def
        val v = o.opt(key) ?: return def
        return if (v is String) v.trim().toIntOrNull() ?: def else o.optInt(key, def)
    }

    private fun jStr(o: JSONObject, key: String, def: String = ""): String =
        if (o.isNull(key)) def else o.optString(key, def)

    private fun splitTags(v: Any?): List<String> {
        val out = ArrayList<String>()
        when (v) {
            is JSONArray -> for (i in 0 until v.length()) {
                val s = v.optString(i).trim()
                if (s.isNotEmpty()) out.add(s)
            }
            is String -> v.split(Regex("[,;，；]")).map { it.trim() }.filter { it.isNotEmpty() }
        }
        return out
    }

    // ---------- 1Remote ----------

    fun to1Remote(s: Session): JSONObject = JSONObject().apply {
        put("IsAdministrativePurposes", false)
        put("Domain", s.domain)
        put("LoadBalanceInfo", "")
        put("RdpFullScreenFlag", 1)
        put("IsConnWithFullScreen", s.rdpAutoFullScreen || s.fullScreen)
        put("IsFullScreenWithConnectionBar", true)
        put("IsPinTheConnectionBarByDefault", false)
        put("RdpWindowResizeMode", 0)
        put("RdpWidth", if (s.width > 0) s.width else 1280)
        put("RdpHeight", if (s.height > 0) s.height else 800)
        put("IsScaleFactorFollowSystem", s.rdpDesktopScale == 100)
        put("ScaleFactorCustomValue", if (s.rdpDesktopScale > 0) s.rdpDesktopScale else 100)
        put("DisplayPerformance", 0)
        put("EnableClipboard", true)
        put("EnableDiskDrives", false)
        put("EnableRedirectDrivesPlugIn", false)
        put("EnableRedirectCameras", false)
        put("EnableKeyCombinations", true)
        put("AudioRedirectionMode", 0)
        put("AudioQualityMode", 0)
        put("EnableAudioCapture", false)
        put("EnablePorts", false)
        put("EnablePrinters", false)
        put("EnableSmartCardsAndWinHello", false)
        put("MstscModeEnabled", false)
        put("RdpFileAdditionalSettings", "")
        put("RdpControlAdditionalSettings", "")
        put("GatewayMode", 2)
        put("GatewayBypassForLocalAddress", true)
        put("GatewayHostName", "")
        put("GatewayLogonMethod", 0)
        put("GatewayUserName", "")
        put("GatewayPassword", "")
        put("UserName", s.username)
        put("AskPasswordWhenConnect", false)
        put("Password", s.password)
        put("UsePrivateKeyForConnect", s.keyFile.isNotEmpty())
        put("PrivateKey", s.keyFile)
        put("Address", s.host)
        put("Port", s.port.toString())
        put("AlternateCredentials", JSONArray())
        put("IsPingBeforeConnect", true)
        put("IsAutoAlternateAddressSwitching", true)
        put("Protocol", s.protocol.wire)
        put("ClassVersion", s.protocol.wire + ".V1")
        put("DisplayName", s.name)
        put("AlwaysOpenInNewTabWindow", false)
        put("Tags", JSONArray(splitTags(s.tags)))
        put("IconBase64", "")
        put("ColorHex", "#00000000")
        put("CommandBeforeConnected", "")
        put("HideCommandBeforeConnectedWindow", false)
        put("CommandAfterDisconnected", "")
        put("Note", s.notes)
        put("SelectedRunnerName", "")
        put("Group", s.group.ifBlank { "默认分组" })
        put("RdpAdaptWindow", s.rdpAdaptWindow)
    }

    fun from1Remote(o: JSONObject): Session? {
        val proto = jStr(o, "Protocol", "RDP").trim().uppercase()
        if (proto != "RDP" && proto != "VNC" && proto != "SSH") return null
        val s = Session()
        s.name = jStr(o, "DisplayName", jStr(o, "Name")).trim()
        if (s.name.isEmpty()) s.name = jStr(o, "Address", "未命名连接")
        s.protocol = Protocol.fromWire(proto)
        s.host = jStr(o, "Address", jStr(o, "Host")).trim()
        s.port = jInt(o, "Port", s.defaultPort())
        s.username = jStr(o, "UserName", jStr(o, "Username"))
        s.password = jStr(o, "Password")
        s.domain = jStr(o, "Domain")
        s.keyFile = jStr(o, "PrivateKey")
        s.width = jInt(o, "RdpWidth", 0).let { if (it > 0) it else 1280 }
        s.height = jInt(o, "RdpHeight", 0).let { if (it > 0) it else 800 }
        s.colorDepth = 32
        val followSystem = jBool(o, "IsScaleFactorFollowSystem", true)
        var scale = jInt(o, "ScaleFactorCustomValue", 100)
        if (followSystem || scale <= 0) scale = 100
        if (scale !in setOf(100, 125, 150, 200, 250, 300)) scale = 100
        s.rdpDesktopScale = scale
        val full = jBool(o, "IsConnWithFullScreen")
        s.fullScreen = full
        s.rdpAutoFullScreen = full
        s.rdpAdaptWindow = jBool(o, "RdpAdaptWindow")
        s.tags = splitTags(o.opt("Tags")).joinToString(", ")
        s.notes = jStr(o, "Note", jStr(o, "Notes"))
        s.group = jStr(o, "Group", jStr(o, "GroupName", "默认分组")).trim().ifBlank { "默认分组" }
        return if (s.isValid()) s else null
    }

    fun export1RemoteJson(sessions: List<Session>): String {
        val arr = JSONArray()
        sessions.forEach { arr.put(to1Remote(it)) }
        return arr.toString(2)
    }

    fun import1RemoteJson(text: String): List<Session> {
        val content = stripBom(text).trimStart()
        val arr = if (content.startsWith("[")) {
            JSONArray(content)
        } else {
            val root = JSONObject(content)
            listOf("Connections", "Sessions", "Items", "Data")
                .firstNotNullOfOrNull { key -> root.optJSONArray(key) }
                ?: JSONArray()
        }
        val out = ArrayList<Session>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            from1Remote(o)?.let { out.add(it) }
        }
        return out
    }

    // ---------- Full backup ----------

    fun toBackupObject(s: Session): JSONObject = JSONObject().apply {
        put("name", s.name)
        put("protocol", s.protocol.wire)
        put("host", s.host)
        put("port", s.port)
        put("username", s.username)
        put("password", s.password)
        put("group", s.group)
        put("tags", s.tags)
        put("notes", s.notes)
        put("width", s.width)
        put("height", s.height)
        put("colorDepth", s.colorDepth)
        put("fullScreen", s.fullScreen)
        put("sshTunnel", s.sshTunnel)
        put("sshTunnelPort", s.sshTunnelPort)
        put("vncPassword", s.vncPassword)
        put("vncEncoding", s.vncEncoding)
        put("vncCompressLevel", s.vncCompressLevel)
        put("vncQualityLevel", s.vncQualityLevel)
        put("vncCursorMode", s.vncCursorMode)
        put("domain", s.domain)
        put("rdpAdaptWindow", s.rdpAdaptWindow)
        put("rdpAutoFullScreen", s.rdpAutoFullScreen)
        put("rdpDesktopScale", s.rdpDesktopScale)
        put("rdpInputMode", s.rdpInputMode)
        put("sshFontSize", s.sshFontSize)
        put("keyFile", s.keyFile)
        if (s.createdAt.isNotEmpty()) put("createdAt", s.createdAt)
        if (s.updatedAt.isNotEmpty()) put("updatedAt", s.updatedAt)
    }

    fun fromBackupObject(o: JSONObject): Session? {
        val s = Session()
        s.name = jStr(o, "name").trim()
        s.protocol = Protocol.fromWire(jStr(o, "protocol", "SSH"))
        s.host = jStr(o, "host").trim()
        s.port = jInt(o, "port", s.defaultPort())
        s.username = jStr(o, "username")
        s.password = jStr(o, "password")
        s.group = jStr(o, "group", "默认分组").ifBlank { "默认分组" }
        s.tags = jStr(o, "tags")
        s.notes = jStr(o, "notes")
        s.width = jInt(o, "width", 1280)
        s.height = jInt(o, "height", 800)
        s.colorDepth = jInt(o, "colorDepth", 32)
        s.fullScreen = jBool(o, "fullScreen")
        s.sshTunnel = jBool(o, "sshTunnel")
        s.sshTunnelPort = jInt(o, "sshTunnelPort", 22)
        s.vncPassword = jStr(o, "vncPassword")
        s.vncEncoding = jInt(o, "vncEncoding", 0)
        s.vncCompressLevel = if (o.has("vncCompressLevel")) jInt(o, "vncCompressLevel", -1) else -1
        s.vncQualityLevel = if (o.has("vncQualityLevel")) jInt(o, "vncQualityLevel", -1) else -1
        s.vncCursorMode = jInt(o, "vncCursorMode", 1).coerceIn(0, 2)
        s.domain = jStr(o, "domain")
        s.rdpAdaptWindow = jBool(o, "rdpAdaptWindow")
        s.rdpAutoFullScreen = jBool(o, "rdpAutoFullScreen")
        s.rdpDesktopScale = jInt(o, "rdpDesktopScale", 100).let { if (it > 0) it else 100 }
        s.rdpInputMode = jInt(o, "rdpInputMode", 0).coerceIn(0, 1)
        s.sshFontSize = jInt(o, "sshFontSize", 0) // 0 = follow global; 10..28 = per-session
        s.keyFile = jStr(o, "keyFile")
        s.createdAt = jStr(o, "createdAt")
        s.updatedAt = jStr(o, "updatedAt")
        return if (s.isValid()) s else null
    }

    fun exportBackupJson(sessions: List<Session>): String {
        val arr = JSONArray()
        sessions.forEach { arr.put(toBackupObject(it)) }
        val root = JSONObject().apply {
            put("format", BACKUP_FORMAT)
            put("version", 1)
            put("app", "RemoteDeskHub")
            put("createdAt", nowIso())
            put("count", sessions.size)
            put("sessions", arr)
        }
        return root.toString(2)
    }

    /** Returns sessions for both backup and 1Remote formats, or throws IllegalArgumentException. */
    fun importAnyJson(text: String): List<Session> {
        val content = stripBom(text)
        if (content.trim().startsWith("[")) return import1RemoteJson(content)
        val root = JSONObject(content)
        val fmt = root.optString("format")
        if (fmt == BACKUP_FORMAT || fmt == "RemoteHubBackup") {
            val arr = root.optJSONArray("sessions") ?: JSONArray()
            val out = ArrayList<Session>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                fromBackupObject(o)?.let { out.add(it) }
            }
            return out
        }
        return import1RemoteJson(content)
    }

    private fun stripBom(s: String): String =
        if (s.isNotEmpty() && s[0] == '\uFEFF') s.substring(1) else s

    fun readUri(context: Context, uri: Uri): String =
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        } ?: throw IllegalStateException("无法读取所选文件")

    fun writeUri(context: Context, uri: Uri, text: String) {
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        } ?: throw IllegalStateException("无法写入所选文件")
    }

    fun defaultBackupName(): String =
        "RemoteDeskHub-backup-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json"
}

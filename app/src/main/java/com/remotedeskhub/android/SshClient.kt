package com.remotedeskhub.android

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.Session as JschSession
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties
import java.util.Vector
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** JSch based SSH shell + SFTP client and VNC local port-forwarding tunnel. */
class SshClient(private val cfg: Session) {
    private val jsch = JSch()
    private var session: JschSession? = null
    private var shell: ChannelShell? = null
    @Volatile private var connected = false
    // JSch ChannelOutputStream.write / setPtySize perform socket I/O and must never run
    // on the main thread (NetworkOnMainThreadException). A single daemon thread keeps all
    // outbound channel writes and PTY resizes strictly ordered.
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SSH-Shell-Writer").apply { isDaemon = true }
    }
    @Volatile private var writerOut: OutputStream? = null
    @Volatile private var writerActive = false
    @Volatile private var writeErrorHandler: ((Exception) -> Unit)? = null

    private fun prepareSession(): JschSession {
        if (cfg.keyFile.isNotBlank()) {
            try {
                jsch.addIdentity("inline-key", cfg.keyFile.toByteArray(Charsets.UTF_8), null, null)
            } catch (e: JSchException) {
                throw IllegalStateException("私钥解析失败：${e.message}")
            }
        }
        val s = jsch.getSession(cfg.username.ifBlank { "root" }, cfg.host, cfg.port)
        if (cfg.password.isNotEmpty()) s.setPassword(cfg.password)
        val props = Properties().apply {
            put("StrictHostKeyChecking", "no")
            put("PreferredAuthentications", "publickey,password,keyboard-interactive")
            put("serveraliveinterval", "30")
            put("serveralivecountmax", "3")
        }
        s.setConfig(props)
        // Some sshd builds reject the first password attempt; retry like the desktop client.
        var lastEx: JSchException? = null
        for (attempt in 0 until 3) {
            try {
                s.connect(15000)
                AppLogger.i("SshClient", "session connected ${cfg.host}:${cfg.port} attempt=$attempt")
                return s
            } catch (e: JSchException) {
                lastEx = e
                AppLogger.w("SshClient", "session connect attempt=$attempt failed: ${e.message}")
                if (attempt < 2) Thread.sleep(400)
            }
        }
        throw lastEx ?: JSchException("SSH 连接失败")
    }

    fun connectShell(
        cols: Int, rows: Int, widthPx: Int, heightPx: Int,
        onData: (ByteArray) -> Unit,
        onExit: () -> Unit
    ) {
        val s = prepareSession().also { session = it }
        var ch: ChannelShell? = null
        var lastErr: JSchException? = null
        for (attempt in 0 until 3) {
            val candidate = s.openChannel("shell") as ChannelShell
            candidate.setPtyType("xterm-256color", cols, rows, widthPx, heightPx)
            try {
                candidate.connect(15000)
                ch = candidate
                lastErr = null
                break
            } catch (e: JSchException) {
                lastErr = e
                AppLogger.w("SshClient", "shell channel attempt=$attempt failed: ${e.message}")
                try { candidate.disconnect() } catch (_: Exception) {}
                if (attempt < 2) Thread.sleep(400)
            }
        }
        if (ch == null) throw lastErr ?: JSchException("无法打开 SSH Shell 通道")
        shell = ch
        // Streams must be acquired only after the channel is connected, otherwise
        // ChannelOutputStream.write() fails with "write failed"; and the reader
        // thread must start with connected=true or it exits immediately and fires onExit().
        val ins = ch.inputStream
        val outs = ch.outputStream
        connected = true
        AppLogger.i("SshClient", "shell channel connected pty=${cols}x${rows}")
        Thread({
            val buf = ByteArray(8192)
            try {
                while (connected) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n > 0) onData(buf.copyOfRange(0, n))
                }
                AppLogger.i("SshClient", "shell reader EOF")
            } catch (e: Exception) {
                AppLogger.w("SshClient", "shell reader error: ${e.message}")
            } finally {
                connected = false
                onExit()
            }
        }, "SSH-Shell-Reader").start()
        writerOut = outs
        writerActive = true
    }

    /** Register the callback fired when an outbound channel write fails on the I/O thread. */
    fun onWriteFailed(handler: (Exception) -> Unit) {
        writeErrorHandler = handler
    }

    /** Queue bytes on the background I/O thread; safe to call from the UI thread. */
    fun send(bytes: ByteArray) {
        if (!writerActive) return
        val outs = writerOut ?: return
        try {
            ioExecutor.execute {
                if (!writerActive) return@execute
                try {
                    outs.write(bytes)
                    outs.flush()
                } catch (e: Exception) {
                    if (writerActive) {
                        AppLogger.w("SshClient", "shell write error: ${e.message}")
                        writerActive = false
                        writeErrorHandler?.invoke(e)
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    fun resize(cols: Int, rows: Int, widthPx: Int, heightPx: Int) {
        val ch = shell ?: return
        try {
            ioExecutor.execute {
                if (!connected) return@execute
                try {
                    ch.setPtySize(cols, rows, widthPx, heightPx)
                    AppLogger.i("SshClient", "setPtySize ${cols}x${rows} px=${widthPx}x${heightPx}")
                } catch (e: Exception) {
                    AppLogger.w("SshClient", "setPtySize error: ${e.message}")
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    fun exec(command: String, onData: (ByteArray) -> Unit) {
        val s = session ?: prepareSession().also { session = it }
        val ch = s.openChannel("exec") as ChannelExec
        ch.setCommand(command)
        val ins = ch.inputStream
        ch.connect(10000)
        val buf = ByteArray(8192)
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            if (n > 0) onData(buf.copyOfRange(0, n))
        }
        ch.disconnect()
    }

    fun openSftp(): SftpHelper {
        val s = session ?: prepareSession().also { session = it }
        val ch = s.openChannel("sftp") as ChannelSftp
        ch.connect(15000)
        return SftpHelper(ch)
    }

    /** Drop the current session/channel and open a fresh SFTP channel (used to recover a desynced one). */
    fun reopenSftp(): SftpHelper {
        try { session?.disconnect() } catch (_: Exception) {}
        session = null
        return openSftp()
    }

    fun disconnect() {
        connected = false
        writerActive = false
        writeErrorHandler = null
        writerOut = null
        ioExecutor.shutdownNow()
        try { shell?.disconnect() } catch (_: Exception) {}
        try { session?.disconnect() } catch (_: Exception) {}
        shell = null
        session = null
    }

    /** Opens an SSH connection with a local loopback forward to 127.0.0.1:targetPort. */
    companion object {
        fun openVncTunnel(cfg: Session, targetPort: Int): Pair<JschSession, Int> {
            val jsch = JSch()
            if (cfg.keyFile.isNotBlank()) {
                jsch.addIdentity("inline-key", cfg.keyFile.toByteArray(Charsets.UTF_8), null, null)
            }
            val s = jsch.getSession(cfg.username.ifBlank { "root" }, cfg.host, cfg.sshTunnelPort)
            if (cfg.password.isNotEmpty()) s.setPassword(cfg.password)
            s.setConfig(Properties().apply {
                put("StrictHostKeyChecking", "no")
                put("serveraliveinterval", "30")
            })
            s.connect(15000)
            val localPort = s.setPortForwardingL("127.0.0.1", 0, "127.0.0.1", targetPort)
            return s to localPort
        }
    }
}

data class SftpEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long
)

class SftpHelper(private val ch: ChannelSftp) {
    fun pwd(): String = ch.pwd()
    fun cd(path: String) { ch.cd(path) }
    fun cdUp() { ch.cd("..") }

    fun list(path: String = "."): List<SftpEntry> {
        val out = ArrayList<SftpEntry>()
        @Suppress("UNCHECKED_CAST")
        val v = ch.ls(path) as Vector<ChannelSftp.LsEntry>
        for (e in v) {
            if (e.filename == "." || e.filename == "..") continue
            val attrs = e.attrs
            val full = if (path == ".") e.filename else path.trimEnd('/') + "/" + e.filename
            out.add(SftpEntry(e.filename, full, attrs.isDir, attrs.size, attrs.mTime.toLong() * 1000L))
        }
        return out
    }

    fun download(remote: String, local: File, monitor: SftpProgressMonitor? = null) {
        if (monitor == null) ch.get(remote, local.absolutePath)
        else ch.get(remote, local.absolutePath, monitor)
    }
    fun upload(local: File, remoteDir: String, monitor: SftpProgressMonitor? = null) {
        if (monitor == null) ch.put(local.absolutePath, remoteDir)
        else ch.put(local.absolutePath, remoteDir, monitor)
    }
    fun delete(remote: String) { ch.rm(remote) }
    fun isDir(remote: String): Boolean = ch.stat(remote).isDir
    /** Recursively delete a file or a (possibly non-empty) directory. */
    fun deleteTree(remote: String) {
        if (isDir(remote)) {
            for (e in list(remote)) deleteTree(e.path)
            ch.rmdir(remote)
        } else ch.rm(remote)
    }
    /** Recursively download a remote file or directory into a local directory. */
    fun downloadTree(remote: String, localDir: File) {
        localDir.mkdirs()
        if (isDir(remote)) {
            for (e in list(remote)) {
                val target = File(localDir, e.name)
                if (e.isDir) downloadTree(e.path, target) else download(e.path, target)
            }
        } else download(remote, File(localDir, remote.substringAfterLast('/')))
    }
    /** Read up to [maxBytes] bytes of a remote file for text preview. */
    fun readBytes(remote: String, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        ch.get(remote, object : java.io.OutputStream() {
            override fun write(b: Int) {
                if (total < maxBytes) { out.write(b); total++ }
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                val allow = minOf(len, maxBytes - total)
                if (allow > 0) { out.write(b, off, allow); total += allow }
            }
        })
        return out.toByteArray()
    }
    fun mkdir(remote: String) { ch.mkdir(remote) }
    fun rename(old: String, new: String) { ch.rename(old, new) }
    fun isConnected(): Boolean = ch.isConnected
    fun close() { try { ch.disconnect() } catch (_: Exception) {} }
}

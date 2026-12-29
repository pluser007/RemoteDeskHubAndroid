package com.remotedeskhub.android

import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class SftpActivity : AppCompatActivity() {
    companion object {
        private const val PREVIEW_CONFIRM_BYTES = 512 * 1024
        private const val PREVIEW_MAX_BYTES = 2 * 1024 * 1024
    }
    private lateinit var cfg: Session
    private lateinit var helper: SftpHelper
    private lateinit var ssh: SshClient
    private lateinit var root: LinearLayout
    private lateinit var infoBar: LinearLayout
    private lateinit var pathTv: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var transferBox: LinearLayout
    private lateinit var transferTv: TextView
    private lateinit var transferPb: ProgressBar
    private lateinit var sortBtn: TextView
    @Volatile private var cwd = "."
    private var sortMode = 0 // 0 name, 1 size, 2 type
    private val sortNames = arrayOf("名称", "大小", "类型")
    private var pendingRemoteFile: String? = null
    private var pendingDownloadDir: String? = null
    private var effectiveFontSize = 14
    // ChannelSftp is not thread-safe: concurrent / re-entrant requests desync its packet
    // stream so the second operation fails. Serialize every operation behind this mutex,
    // and auto-reopen the channel if it is stale or throws.
    private val sftpLock = Mutex()

    private val downloadLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val remote = pendingRemoteFile
        if (uri != null && remote != null) downloadTo(remote, uri)
    }
    private val downloadTreeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val remote = pendingDownloadDir
        if (uri != null && remote != null) downloadDirTo(remote, uri)
    }
    private val uploadLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) uploadFrom(uri)
    }

    /** Show the phone status bar permanently, tinted to match the blue info bar (SSH style). */
    private fun applyStatusBar() {
        window.statusBarColor = resources.getColor(R.color.primary, theme)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.statusBars())
        controller.isAppearanceLightStatusBars = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Match SSH's vertical compact layout: status bar shown and tinted blue, a single
        // fixed-height blue info bar (replacing toolbar + separate path row), manual insets.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        cfg = intent.getSerializableExtra("session") as? Session ?: finish().let { return }
        // SFTP names and text previews follow the SSH character size setting (per-session override, else global).
        effectiveFontSize = if (cfg.sshFontSize in 10..28) cfg.sshFontSize else AppPrefs.sshFontSize(this)
        applyStatusBar()

        val density = resources.displayMetrics.density
        val baseBarH = (42 * density).toInt()
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Single fixed-height blue info bar (SSH style): back arrow, path/status text, ⋮ menu.
        infoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(resources.getColor(R.color.primary, theme))
        }
        infoBar.addView(TextView(this).apply {
            text = "←"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding((16 * density).toInt(), 0, (10 * density).toInt(), 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(-2, -1))
        pathTv = TextView(this).apply {
            text = "${cfg.name} · 正在连接 ..."
            gravity = Gravity.CENTER_VERTICAL
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 8, 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
        }
        infoBar.addView(pathTv, LinearLayout.LayoutParams(0, -1, 1f))
        infoBar.addView(TextView(this).apply {
            text = "⋮"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding((8 * density).toInt(), 0, (26 * density).toInt(), 0)
            setTextColor(resources.getColor(android.R.color.white, theme))
            setOnClickListener { v -> showMenu(v) }
        }, LinearLayout.LayoutParams(-2, -1).apply { rightMargin = (6 * density).toInt() })
        root.addView(infoBar, LinearLayout.LayoutParams(-1, baseBarH))

        // Transfer progress strip (hidden until a download/upload is in flight).
        transferBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(12, 4, 12, 4)
            setBackgroundColor(resources.getColor(R.color.surface, theme))
        }
        transferTv = TextView(this).apply {
            textSize = 12f
            setTextColor(resources.getColor(R.color.text_primary, theme))
        }
        transferPb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 3 }
        }
        transferBox.addView(transferTv)
        transferBox.addView(transferPb)
        root.addView(transferBox)

        val scroll = ScrollView(this)
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listContainer)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Bottom action bar: RDP-style bordered buttons, evenly filling 100% width.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(4, 3, 4, 3)
            setBackgroundColor(resources.getColor(R.color.surface, theme))
        }
        bar.addView(btn("↑ 上级") { withSftp("返回上级", { it.cdUp(); cwd = it.pwd() }) { render() } })
        sortBtn = btn("排序·${sortNames[sortMode]}") {
            sortMode = (sortMode + 1) % 3
            sortBtn.text = "排序·${sortNames[sortMode]}"
            Toast.makeText(this@SftpActivity, "排序方式：按${sortNames[sortMode]}", Toast.LENGTH_SHORT).show()
            render()
        }
        bar.addView(sortBtn)
        bar.addView(btn("新建目录") { showMkdir() })
        bar.addView(btn("上传") { uploadLauncher.launch(arrayOf("*/*")) })
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val cutout = insets.displayCutout
            val l = maxOf(bars.left, cutout?.safeInsetLeft ?: 0)
            val t = maxOf(bars.top, cutout?.safeInsetTop ?: 0)
            val r = maxOf(bars.right, cutout?.safeInsetRight ?: 0)
            val b = maxOf(ime.bottom, bars.bottom)
            infoBar.setPadding(l, t, r, 0)
            val targetH = baseBarH + t
            if (infoBar.layoutParams.height != targetH) {
                infoBar.layoutParams.height = targetH
                infoBar.requestLayout()
            }
            v.setPadding(l, 0, r, b)
            insets
        }
        ViewCompat.requestApplyInsets(root)

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    ssh = SshClient(cfg)
                    helper = ssh.openSftp()
                    cwd = helper.pwd()
                    true
                } catch (e: Exception) {
                    AppLogger.e("SftpActivity", "connect failed: ${e.message}")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@SftpActivity, "SFTP 连接失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
                    false
                }
            }
            if (ok) render()
        }
    }

    /** RDP-style bordered button, weight=1 so the row always spans full width. */
    private fun btn(label: String, click: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(resources.getColor(R.color.text_primary, theme))
        setPadding(2, 9, 2, 9)
        setBackgroundResource(android.R.drawable.btn_default_small)
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = 4 }
    }

    private fun showMenu(v: View) {
        android.widget.PopupMenu(this, v).apply {
            menu.add(0, 1, 0, "刷新目录")
            menu.add(0, 2, 0, "退出 SFTP")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> render()
                    2 -> finish()
                }
                true
            }
            show()
        }
    }

    /**
     * Execute exactly one SFTP operation on the IO thread under [sftpLock], recovering the
     * session/channel once if it is disconnected or throws (JSch ChannelSftp desync / EOF).
     * Errors are logged and toasted on the main thread.
     */
    private suspend fun <T> withSftpIO(action: String, block: (SftpHelper) -> T): T? {
        return withContext(Dispatchers.IO) {
            sftpLock.withLock {
                var lastErr: Exception? = null
                for (attempt in 0..1) {
                    try {
                        if (!helper.isConnected()) {
                            AppLogger.w("SftpActivity", "$action: channel not connected, reopening")
                            helper.close()
                            helper = ssh.openSftp()
                            cwd = helper.pwd()
                        }
                        return@withLock block(helper)
                    } catch (e: Exception) {
                        lastErr = e
                        AppLogger.e("SftpActivity", "$action attempt=$attempt failed: ${e.message}")
                        if (attempt == 0) {
                            try {
                                helper.close()
                                helper = ssh.reopenSftp()
                                cwd = helper.pwd()
                                AppLogger.i("SftpActivity", "$action: reopened SFTP channel")
                            } catch (e2: Exception) {
                                AppLogger.e("SftpActivity", "$action reopen failed: ${e2.message}")
                                break
                            }
                        }
                    }
                }
                val msg = lastErr?.message ?: "操作失败"
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@SftpActivity, "$action 失败：$msg", Toast.LENGTH_SHORT).show()
                }
                null
            }
        }
    }

    private fun withSftp(action: String, block: (SftpHelper) -> Unit, onDone: (() -> Unit)? = null) {
        lifecycleScope.launch {
            if (withSftpIO(action, block) != null) onDone?.invoke()
        }
    }

    private fun render() {
        lifecycleScope.launch {
            val result = withSftpIO("列目录") { h ->
                val entries = h.list(cwd).toMutableList()
                when (sortMode) {
                    1 -> entries.sortByDescending { if (it.isDir) -1L else it.size }
                    2 -> entries.sortWith(compareByDescending<SftpEntry> { it.isDir }.thenBy { it.name.substringAfterLast('.', "") })
                    else -> entries.sortWith(compareByDescending<SftpEntry> { it.isDir }.thenBy { it.name.lowercase() })
                }
                cwd to entries
            } ?: return@launch
            val act = this@SftpActivity
            pathTv.text = "${act.cfg.name} · ${result.first}"
            listContainer.removeAllViews()
            for (e in result.second) {
                val row = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(12, 8, 12, 8)
                    setBackgroundResource(android.R.drawable.list_selector_background)
                    isLongClickable = true
                    // Directory: short press enters, long press opens rename/download/delete.
                    // File: short press previews (text only), long press opens download/rename/delete.
                    setOnClickListener {
                        if (e.isDir) withSftp("进入 ${e.name}", { it.cd(e.name); cwd = it.pwd() }) { render() }
                        else previewFile(e)
                    }
                    setOnLongClickListener {
                        if (e.isDir) showDirActions(e) else showFileActions(e)
                        true
                    }
                }
                row.addView(TextView(act).apply {
                    text = if (e.isDir) "[目录] ${e.name}" else "[文件] ${e.name}"
                    textSize = effectiveFontSize.toFloat()
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                row.addView(TextView(act).apply {
                    text = if (e.isDir) "目录" else formatSize(e.size)
                    textSize = 12f
                    setTextColor(act.resources.getColor(R.color.text_secondary, act.theme))
                })
                listContainer.addView(row)
                listContainer.addView(View(act).apply {
                    setBackgroundColor(act.resources.getColor(R.color.divider, act.theme))
                    layoutParams = LinearLayout.LayoutParams(-1, 1)
                })
            }
            if (result.second.isEmpty()) {
                listContainer.addView(TextView(act).apply {
                    text = "（空目录）"; setPadding(12, 16, 12, 16)
                    setTextColor(resources.getColor(R.color.text_secondary, theme))
                })
            }
        }
    }

    private fun formatSize(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
        else -> "%.1f MB".format(n / (1024.0 * 1024.0))
    }

    /** Directory long-press: rename, download (recursive), delete (recursive). */
    private fun showDirActions(e: SftpEntry) {
        AlertDialog.Builder(this).setTitle("[目录] ${e.name}")
            .setItems(arrayOf("改名", "下载", "删除")) { _, which ->
                when (which) {
                    0 -> showRename(e)
                    1 -> { pendingDownloadDir = e.path; downloadTreeLauncher.launch(null) }
                    2 -> AlertDialog.Builder(this)
                        .setTitle("删除目录")
                        .setMessage("确定删除目录「${e.name}」及其全部内容？")
                        .setPositiveButton("删除") { _, _ ->
                            withSftp("删除目录 ${e.name}", { it.deleteTree(e.path) }) { render() }
                        }.setNegativeButton("取消", null).show()
                }
            }.setNegativeButton("取消", null).show()
    }

    /** File long-press: download, rename, delete. */
    private fun showFileActions(e: SftpEntry) {
        AlertDialog.Builder(this).setTitle(e.name)
            .setItems(arrayOf("下载到本地", "改名", "删除")) { _, which ->
                when (which) {
                    0 -> { pendingRemoteFile = e.path; downloadLauncher.launch(e.name) }
                    1 -> showRename(e)
                    2 -> withSftp("删除 ${e.name}", { it.delete(e.path) }) { render() }
                }
            }.setNegativeButton("取消", null).show()
    }

    private val textExtensions = setOf(
        "txt", "text", "md", "markdown", "log", "json", "xml", "html", "htm", "css", "scss", "less",
        "js", "jsx", "ts", "tsx", "py", "java", "c", "h", "cpp", "hpp", "cc", "cxx", "cs", "go",
        "rs", "rb", "php", "pl", "sh", "bash", "zsh", "fish", "bat", "cmd", "ps1", "sql", "csv",
        "tsv", "ini", "conf", "cfg", "yaml", "yml", "toml", "properties", "prop", "env", "gitignore",
        "gitattributes", "dockerfile", "makefile", "cmake", "gradle", "diff", "patch", "asc", "nfo",
        "readme", "license", "changelog", "authors", "version"
    )
    private val textNoExtNames = setOf(
        "readme", "license", "copying", "makefile", "dockerfile", "changelog", "authors", "hosts",
        "fstab", ".gitignore", ".gitattributes", ".bashrc", ".bash_profile", ".profile", ".zshrc",
        ".vimrc", ".editorconfig"
    )

    private fun isTextFileName(name: String): Boolean {
        val lower = name.lowercase()
        if (lower in textNoExtNames) return true
        val dot = lower.lastIndexOf('.')
        if (dot < 0) return false
        return lower.substring(dot + 1) in textExtensions
    }

    /** File short press: text-only preview, with a confirmation dialog above 512 KB. */
    private fun previewFile(e: SftpEntry) {
        if (!isTextFileName(e.name)) {
            Toast.makeText(this, "仅支持文本类文件预览", Toast.LENGTH_SHORT).show()
            return
        }
        fun startPreview() {
            lifecycleScope.launch {
                val bytes = withSftpIO("预览 ${e.name}") { it.readBytes(e.path, PREVIEW_MAX_BYTES) } ?: return@launch
                val sample = bytes.take(minOf(bytes.size, 4096))
                if (sample.any { it == 0.toByte() }) {
                    Toast.makeText(this@SftpActivity, "该文件不是文本内容，无法预览", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val truncated = e.size > PREVIEW_MAX_BYTES
                val body = String(bytes, Charsets.UTF_8) +
                    (if (truncated) "\n\n……（文件较大，仅显示前 ${formatSize(PREVIEW_MAX_BYTES.toLong())}）" else "")
                val scroll = ScrollView(this@SftpActivity).apply {
                    setBackgroundColor(resources.getColor(R.color.surface, theme))
                    addView(TextView(this@SftpActivity).apply {
                        text = body
                        typeface = Typeface.MONOSPACE
                        textSize = effectiveFontSize.toFloat()
                        setTextColor(resources.getColor(R.color.text_primary, theme))
                        setPadding(12, 8, 12, 8)
                        setTextIsSelectable(true)
                    })
                }
                AlertDialog.Builder(this@SftpActivity)
                    .setTitle("${e.name} · ${formatSize(e.size)}")
                    .setView(scroll)
                    .setPositiveButton("关闭", null)
                    .show()
            }
        }
        if (e.size > PREVIEW_CONFIRM_BYTES) {
            AlertDialog.Builder(this)
                .setTitle("文件较大")
                .setMessage("「${e.name}」大小 ${formatSize(e.size)}，超过 ${formatSize(PREVIEW_CONFIRM_BYTES.toLong())}，仍要预览吗？")
                .setPositiveButton("预览") { _, _ -> startPreview() }
                .setNegativeButton("取消", null)
                .show()
        } else startPreview()
    }

    /** Recursively download a directory into a SAF document tree chosen by the user. */
    private fun downloadDirTo(remote: String, treeUri: Uri) {
        val name = remote.substringAfterLast('/')
        lifecycleScope.launch {
            val tmp = File(cacheDir, "sftp-dirdl-${System.currentTimeMillis()}")
            val ok = withSftpIO("下载目录 $name") { h ->
                try {
                    h.downloadTree(remote, tmp)
                    val rootId = DocumentsContract.getTreeDocumentId(treeUri)
                    val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
                    val destDir = DocumentsContract.createDocument(contentResolver, rootUri,
                        DocumentsContract.Document.MIME_TYPE_DIR, name) ?: rootUri
                    copyTreeToDoc(tmp, destDir)
                    true
                } finally { tmp.deleteRecursively() }
            }
            Toast.makeText(this@SftpActivity, if (ok == true) "已下载目录 $name" else "下载目录 $name 失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyTreeToDoc(srcDir: File, parentDocUri: Uri) {
        for (child in srcDir.listFiles() ?: emptyArray()) {
            if (child.isDirectory) {
                val sub = DocumentsContract.createDocument(contentResolver, parentDocUri,
                    DocumentsContract.Document.MIME_TYPE_DIR, child.name) ?: continue
                copyTreeToDoc(child, sub)
            } else {
                val mime = contentResolver.getType(Uri.fromFile(child)) ?: "application/octet-stream"
                val doc = DocumentsContract.createDocument(contentResolver, parentDocUri, mime, child.name) ?: continue
                contentResolver.openOutputStream(doc)?.use { out -> child.inputStream().use { it.copyTo(out) } }
            }
        }
    }

    private fun showRename(e: SftpEntry) {
        val et = EditText(this).apply {
            setText(e.name)
            setSelection(e.name.length)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this).setTitle("改名").setView(et)
            .setPositiveButton("确定") { _, _ ->
                val newName = et.text.toString().trim()
                if (newName.isEmpty() || newName == e.name) return@setPositiveButton
                val parent = e.path.substringBeforeLast('/')
                val newPath = if (parent == e.path) newName else "$parent/$newName"
                withSftp("改名 ${e.name}", { it.rename(e.path, newPath) }) { render() }
            }.setNegativeButton("取消", null).show()
    }

    private fun showMkdir() {
        val et = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT }
        AlertDialog.Builder(this).setTitle("新建目录").setView(et)
            .setPositiveButton("创建") { _, _ ->
                val name = et.text.toString().trim()
                if (name.isNotEmpty()) withSftp("新建目录 $name", { it.mkdir(name) }) { render() }
            }.setNegativeButton("取消", null).show()
    }

    /** JSch progress monitor that reports transfer percentage on the UI thread. */
    private fun transferMonitor(action: String, name: String): SftpProgressMonitor {
        var max = 0L
        var done = 0L
        var lastPct = -1
        return object : SftpProgressMonitor {
            override fun init(op: Int, src: String?, dst: String?, maxBytes: Long) {
                max = maxBytes
                done = 0L
                lastPct = -1
                runOnUiThread {
                    transferTv.text = "$action $name · 0%"
                    transferPb.progress = 0
                    transferBox.visibility = View.VISIBLE
                }
            }
            override fun count(count: Long): Boolean {
                done += count
                val pct = if (max > 0) ((done * 100) / max).toInt().coerceIn(0, 100) else 0
                if (pct != lastPct) {
                    lastPct = pct
                    runOnUiThread {
                        transferTv.text = "$action $name · $pct%"
                        transferPb.progress = pct
                    }
                }
                return true
            }
            override fun end() {
                runOnUiThread {
                    transferTv.text = "$action $name · 100%"
                    transferPb.progress = 100
                    transferBox.visibility = View.GONE
                }
            }
        }
    }

    private fun downloadTo(remote: String, uri: Uri) {
        val name = remote.substringAfterLast('/')
        lifecycleScope.launch {
            val tmp = File(cacheDir, "sftp-download-${System.currentTimeMillis()}")
            val ok = withSftpIO("下载 $name") { h ->
                try {
                    h.download(remote, tmp, transferMonitor("下载", name))
                    contentResolver.openOutputStream(uri)?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    }
                    true
                } finally { tmp.delete() }
            }
            if (ok == true) Toast.makeText(this@SftpActivity, "已下载 $name", Toast.LENGTH_SHORT).show()
            runOnUiThread { transferBox.visibility = View.GONE }
        }
    }

    private fun uploadFrom(uri: Uri) {
        val name = contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx) else null
            } else null
        } ?: "upload-${System.currentTimeMillis()}"
        lifecycleScope.launch {
            val tmp = File(cacheDir, "sftp-upload-${System.currentTimeMillis()}")
            val ok = withSftpIO("上传 $name") { h ->
                try {
                    contentResolver.openInputStream(uri)?.use { it.copyTo(tmp.outputStream()) }
                    h.upload(tmp, "$cwd/$name", transferMonitor("上传", name))
                    true
                } finally { tmp.delete() }
            }
            if (ok == true) {
                Toast.makeText(this@SftpActivity, "已上传 $name", Toast.LENGTH_SHORT).show()
                render()
            }
            runOnUiThread { transferBox.visibility = View.GONE }
        }
    }

    override fun onResume() {
        super.onResume()
        applyStatusBar()
    }

    override fun onDestroy() {
        try { helper.close() } catch (_: Exception) {}
        try { ssh.disconnect() } catch (_: Exception) {}
        super.onDestroy()
    }
}

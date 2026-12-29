package com.remotedeskhub.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Filter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.google.android.material.appbar.MaterialToolbar

class SessionEditorActivity : AppCompatActivity() {
    companion object {
        /** Same common desktop resolutions as the Kylin/Qt RemoteDeskHub editor. */
        private val COMMON_RESOLUTIONS = arrayOf(
            "自定义",
            "800 x 600", "1024 x 768", "1280 x 720", "1280 x 800",
            "1366 x 768", "1440 x 900", "1600 x 900", "1600 x 1200",
            "1680 x 1050", "1920 x 1080", "1920 x 1200", "2048 x 1152",
            "2560 x 1440", "2560 x 1600", "3840 x 2160", "3840 x 2560"
        )
    }

    private lateinit var store: SessionStore
    private var editing: Session? = null
    private var quick = false
    private var currentProtocol = Protocol.SSH

    private lateinit var nameEt: EditText
    private lateinit var hostEt: EditText
    private lateinit var portEt: EditText
    private lateinit var userEt: EditText
    private lateinit var passEt: EditText
    private lateinit var groupEt: AutoCompleteTextView
    private lateinit var tagsEt: EditText
    private lateinit var notesEt: EditText
    private lateinit var protoGroup: RadioGroup
    private lateinit var vncSection: LinearLayout
    private lateinit var rdpSection: LinearLayout
    private lateinit var sshSection: LinearLayout

    private lateinit var vncPassEt: EditText
    private lateinit var tunnelCheck: CheckBox
    private lateinit var tunnelPortEt: EditText
    private lateinit var encodingSpin: AutoCompleteTextView
    private lateinit var compressSpin: AutoCompleteTextView
    private lateinit var qualitySpin: AutoCompleteTextView
    private lateinit var cursorSpin: AutoCompleteTextView

    private lateinit var domainEt: EditText
    private lateinit var resPresetSpin: AutoCompleteTextView
    private lateinit var widthEt: EditText
    private lateinit var heightEt: EditText
    private lateinit var resolutionDisabledViews: List<View>
    private var syncingResolution = false
    private lateinit var scaleSpin: AutoCompleteTextView
    private lateinit var adaptCheck: CheckBox
    private lateinit var autoFsCheck: CheckBox
    private lateinit var sshFontSpin: AutoCompleteTextView
    private lateinit var keyEt: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        AppLogger.i("SessionEditorActivity", "onCreate start")
        try { buildUi(savedInstanceState) }
        catch (e: Exception) {
            AppLogger.e("SessionEditorActivity", "onCreate failed", e)
            Toast.makeText(this, "编辑器启动失败：${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun buildUi(savedInstanceState: Bundle?) {
        store = SessionStore.get(this)
        quick = intent.getBooleanExtra("quick", false)
        @Suppress("DEPRECATION")
        editing = intent.getSerializableExtra("session") as? Session
        val init = editing?.copyForEdit() ?: Session()
        currentProtocol = init.protocol

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resources.getColor(R.color.background, theme))
        }
        val toolbar = MaterialToolbar(this).apply {
            title = when {
                quick -> "快速连接"
                editing != null -> "编辑会话"
                else -> "新建会话"
            }
            setTitleTextColor(resources.getColor(android.R.color.white, theme))
            setBackgroundColor(resources.getColor(R.color.primary, theme))
        }
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        root.addView(toolbar)

        val scroll = ScrollView(this)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 20, 28, 28)
        }
        scroll.addView(form)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(20, 12, 20, 12)
            gravity = Gravity.END
            setBackgroundColor(resources.getColor(R.color.surface, theme))
        }
        val saveBtn = Button(this).apply { text = if (quick) "保存并连接" else "保存" }
        val connectBtn = Button(this).apply { text = "连接" }
        bar.addView(saveBtn)
        bar.addView(connectBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = 12 })
        root.addView(bar)
        setContentView(root)

        if (!quick) nameEt = field(form, "名称（可留空，默认 IP:端口）", init.name)

        protoGroup = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (p in Protocol.entries) {
            protoGroup.addView(RadioButton(this).apply { text = p.wire; id = p.ordinal + 1; isChecked = p == currentProtocol })
        }
        form.addView(label("协议"))
        form.addView(protoGroup)

        hostEt = field(form, "主机 / IP *", init.host)
        portEt = field(form, "端口", init.port.toString(), InputType.TYPE_CLASS_NUMBER)
        userEt = field(form, "用户名", init.username)
        passEt = field(form, "密码", init.password, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)

        if (!quick) {
            groupEt = spinnerField(form, "分组", store.groups(), init.group.ifBlank { "默认分组" }, true)
            tagsEt = field(form, "标签（逗号分隔）", init.tags)
            notesEt = field(form, "备注", init.notes)
        } else {
            groupEt = AutoCompleteTextView(this)
            tagsEt = EditText(this)
            notesEt = EditText(this)
        }

        vncSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = android.view.View.GONE }
        vncPassEt = field(vncSection, "VNC 认证密码（可留空用上方密码；仅前 8 位有效，区分大小写）", init.vncPassword,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        tunnelCheck = CheckBox(this).apply { text = "通过 SSH 隧道加密 VNC 流量（转发至 SSH 主机回环）"; isChecked = init.sshTunnel }
        vncSection.addView(tunnelCheck)
        tunnelPortEt = field(vncSection, "SSH 隧道主机端口", init.sshTunnelPort.toString(), InputType.TYPE_CLASS_NUMBER)
        encodingSpin = spinnerField(vncSection, "VNC 编码",
            listOf("自动", "Tight 优先", "UltraVNC", "ZRLE 优先", "Zlib", "Hextile", "RAW"),
            listOf("自动", "Tight 优先", "UltraVNC", "ZRLE 优先", "Zlib", "Hextile", "RAW")[init.vncEncoding.coerceIn(0, 6)])
        compressSpin = spinnerField(vncSection, "压缩等级", listOf("服务端默认", "0", "1", "2", "3", "4", "5", "6", "7", "8", "9"),
            if (init.vncCompressLevel < 0) "服务端默认" else init.vncCompressLevel.toString())
        qualitySpin = spinnerField(vncSection, "画质等级", listOf("服务端默认", "1", "2", "3", "4", "5", "6", "7", "8", "9"),
            if (init.vncQualityLevel < 0) "服务端默认" else init.vncQualityLevel.toString())
        cursorSpin = spinnerField(vncSection, "鼠标指针", listOf("服务器光标", "本地光标（推荐）", "同时显示两者"),
            listOf("服务器光标", "本地光标（推荐）", "同时显示两者")[init.vncCursorMode.coerceIn(0, 2)])
        form.addView(vncSection)

        rdpSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = android.view.View.GONE }
        domainEt = field(rdpSection, "域（可选）", init.domain)
        val resPresetLabel = label("常用分辨率")
        rdpSection.addView(resPresetLabel)
        resPresetSpin = spinnerView(COMMON_RESOLUTIONS.toList(), "自定义")
        rdpSection.addView(resPresetSpin, LinearLayout.LayoutParams(-1, -2))

        // Width and height of the desktop resolution sit side by side on one row.
        val resRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun dimColumn(hint: String, value: String): Pair<TextView, EditText> {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val lbl = label(hint)
            col.addView(lbl)
            val et = edit(value, hint, InputType.TYPE_CLASS_NUMBER, padH = 12)
            col.addView(et, LinearLayout.LayoutParams(-1, -2))
            resRow.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            return lbl to et
        }
        val (widthLabel, wEt) = dimColumn("桌面分辨率宽", init.width.toString())
        widthEt = wEt
        val timesView = TextView(this).apply {
            text = "×"
            textSize = 16f
            val dp = resources.displayMetrics.density
            setTextColor(resources.getColor(R.color.text_secondary, theme))
            setPadding((6 * dp).toInt(), (20 * dp).toInt(), (6 * dp).toInt(), 0)
        }
        resRow.addView(timesView, LinearLayout.LayoutParams(-2, -2))
        val (heightLabel, hEt) = dimColumn("桌面分辨率高", init.height.toString())
        heightEt = hEt
        rdpSection.addView(resRow, LinearLayout.LayoutParams(-1, -2))
        resolutionDisabledViews = listOf(resPresetLabel, resPresetSpin, widthLabel, widthEt, timesView, heightLabel, heightEt)

        resPresetSpin.setOnItemClickListener { _, _, position, _ ->
            val item = COMMON_RESOLUTIONS.getOrNull(position).orEmpty()
            val parts = item.split(" x ")
            if (parts.size == 2) {
                syncingResolution = true
                widthEt.setText(parts[0])
                heightEt.setText(parts[1])
                syncingResolution = false
            }
        }
        val dimWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!syncingResolution) syncPresetFromInputs()
            }
        }
        widthEt.addTextChangedListener(dimWatcher)
        heightEt.addTextChangedListener(dimWatcher)
        syncPresetFromInputs()

        scaleSpin = spinnerField(rdpSection, "Windows 桌面缩放", listOf("100%", "125%", "150%", "200%", "250%", "300%"),
            "${init.rdpDesktopScale}%")
        adaptCheck = CheckBox(this).apply { text = "桌面分辨率跟随窗口"; isChecked = init.rdpAdaptWindow }
        autoFsCheck = CheckBox(this).apply { text = "连接时全屏"; isChecked = init.rdpAutoFullScreen || init.fullScreen }
        adaptCheck.setOnCheckedChangeListener { _, on -> applyResolutionEnabled(!on) }
        applyResolutionEnabled(!init.rdpAdaptWindow)
        rdpSection.addView(adaptCheck); rdpSection.addView(autoFsCheck)
        form.addView(rdpSection)

        sshSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = android.view.View.GONE }
        val fontOptions = listOf("依照全局", "10", "11", "12", "13", "14", "16", "18", "20", "22", "24", "26", "28")
        sshFontSpin = spinnerField(sshSection, "SSH 字符大小（sp）", fontOptions,
            if (init.sshFontSize in 10..28) init.sshFontSize.toString() else "依照全局")
        keyEt = field(sshSection, "SSH 私钥 PEM 内容（可选，留空用密码）", init.keyFile,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        form.addView(sshSection)

        fun applyProtocol(p: Protocol) {
            currentProtocol = p
            portEt.setText(if (init.port == 22 || init.port == 5900 || init.port == 3389) {
                when (p) { Protocol.SSH -> 22; Protocol.VNC -> 5900; Protocol.RDP -> 3389 }.toString()
            } else portEt.text.toString())
            vncSection.visibility = if (p == Protocol.VNC) android.view.View.VISIBLE else android.view.View.GONE
            rdpSection.visibility = if (p == Protocol.RDP) android.view.View.VISIBLE else android.view.View.GONE
            sshSection.visibility = if (p == Protocol.SSH) android.view.View.VISIBLE else android.view.View.GONE
        }
        protoGroup.setOnCheckedChangeListener { _, id -> applyProtocol(Protocol.entries.getOrElse(id - 1) { Protocol.SSH }) }
        applyProtocol(currentProtocol)

        // In quick mode the primary button says "保存并连接", so it must connect.
        saveBtn.setOnClickListener { finishWithResult(quick) }
        connectBtn.setOnClickListener { finishWithResult(true) }
    }

    private fun finishWithResult(connect: Boolean) {
        val s = try {
            buildSession()
        } catch (e: Exception) {
            AppLogger.e("SessionEditorActivity", "buildSession failed", e)
            Toast.makeText(this, "读取表单失败：${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        AppLogger.i("SessionEditorActivity", "finishWithResult connect=$connect quick=$quick " +
            "session=${s?.protocol}/${s?.host}:${s?.port} valid=${s?.isValid()}")
        if (s == null || !s.isValid()) {
            Toast.makeText(this, "请填写主机地址", Toast.LENGTH_SHORT).show()
            return
        }
        // Normal mode: persist on either Save or Connect (and save edits back).
        // Quick mode: ephemeral connect, do not add to the session list.
        if (!quick) {
            val saved = runCatching {
                if (editing != null) {
                    s.id = editing!!.id
                    store.update(s)
                } else {
                    s.id = store.add(s)
                }
            }
            if (saved.isFailure) {
                AppLogger.e("SessionEditorActivity", "保存会话失败", saved.exceptionOrNull())
                Toast.makeText(this, "保存会话失败：${saved.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                return
            }
            AppLogger.i("SessionEditorActivity", "saved id=${s.id}")
        }
        val data = Intent().apply {
            putExtra("session", s)
            putExtra("connect", connect)
        }
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    private fun buildSession(): Session? {
        val host = hostEt.text.toString().trim()
        val port = portEt.text.toString().trim().toIntOrNull() ?: currentProtocol.let {
            when (it) { Protocol.SSH -> 22; Protocol.VNC -> 5900; Protocol.RDP -> 3389 }
        }
        val s = (editing?.copyForEdit() ?: Session()).apply {
            protocol = currentProtocol
            name = if (quick) "" else nameEt.text.toString().trim()
            this.host = host
            this.port = port
            ensureName() // blank name falls back to host:port
            username = userEt.text.toString().trim()
            password = passEt.text.toString()
            if (!quick) {
                group = groupEt.text.toString().trim().ifBlank { "默认分组" }
                tags = tagsEt.text.toString().trim()
                notes = notesEt.text.toString().trim()
            }
            vncPassword = vncPassEt.text.toString()
            sshTunnel = tunnelCheck.isChecked
            sshTunnelPort = tunnelPortEt.text.toString().trim().toIntOrNull() ?: 22
            vncEncoding = encodingSpin.listSelectionItemIndex()
            vncCompressLevel = compressSpin.text.toString().toIntOrNull() ?: -1
            vncQualityLevel = qualitySpin.text.toString().toIntOrNull() ?: -1
            vncCursorMode = cursorSpin.listSelectionItemIndex().coerceIn(0, 2)
            domain = domainEt.text.toString().trim()
            width = widthEt.text.toString().trim().toIntOrNull()?.coerceIn(640, 4096) ?: 1280
            height = heightEt.text.toString().trim().toIntOrNull()?.coerceIn(480, 2560) ?: 800
            rdpDesktopScale = scaleSpin.text.toString().trim().removeSuffix("%").toIntOrNull() ?: 100
            rdpAdaptWindow = adaptCheck.isChecked
            rdpAutoFullScreen = autoFsCheck.isChecked
            fullScreen = autoFsCheck.isChecked
            sshFontSize = sshFontSpin.text.toString().trim().toIntOrNull()?.coerceIn(10, 28) ?: 0 // 0 = 依照全局
            keyFile = keyEt.text.toString().trim()
        }
        return if (s.host.isBlank()) null else s
    }

    private fun AutoCompleteTextView.listSelectionItemIndex(): Int {
        val adapter = adapter as? ArrayAdapter<*> ?: return 0
        for (i in 0 until adapter.count) if (adapter.getItem(i).toString() == text.toString()) return i
        return 0
    }

    /** Reflect custom width/height edits in the preset spinner (or "自定义"). */
    private fun syncPresetFromInputs() {
        if (!::resPresetSpin.isInitialized || !::widthEt.isInitialized || !::heightEt.isInitialized) return
        val key = "${widthEt.text.toString().trim()} x ${heightEt.text.toString().trim()}"
        val match = COMMON_RESOLUTIONS.firstOrNull { it != "自定义" && it == key } ?: "自定义"
        if (resPresetSpin.text.toString() != match) {
            syncingResolution = true
            resPresetSpin.setText(match)
            syncingResolution = false
        }
    }

    /** "桌面分辨率跟随窗口" checked => grey out and lock all resolution controls. */
    private fun applyResolutionEnabled(enabled: Boolean) {
        if (!::resolutionDisabledViews.isInitialized) return
        val textColor = resources.getColor(if (enabled) R.color.text_primary else R.color.text_secondary, theme)
        val bgColor = resources.getColor(if (enabled) R.color.surface else R.color.background, theme)
        val labelColor = resources.getColor(R.color.text_secondary, theme)
        resolutionDisabledViews.forEach { v ->
            v.isEnabled = enabled
            if (v is TextView) {
                val isInput = v is EditText || v is AutoCompleteTextView
                v.setTextColor(if (isInput) textColor else labelColor)
                if (isInput) v.setBackgroundColor(bgColor)
                else v.alpha = if (enabled) 1f else 0.55f
            }
        }
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(resources.getColor(R.color.text_secondary, theme))
        textSize = 13f
        setPadding(0, 14, 0, 4)
    }

    private fun edit(value: String, hint: String, inputType: Int = InputType.TYPE_CLASS_TEXT, padH: Int = 16): EditText =
        EditText(this).apply {
            setText(value)
            this.hint = hint
            this.inputType = inputType
            textSize = 15f
            setTextColor(resources.getColor(R.color.text_primary, theme))
            setBackgroundColor(resources.getColor(R.color.surface, theme))
            setPadding(padH, 18, padH, 18)
        }

    private fun field(parent: LinearLayout, hint: String, value: String, inputType: Int = InputType.TYPE_CLASS_TEXT): EditText {
        parent.addView(label(hint))
        return edit(value, hint, inputType).also {
            parent.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun spinnerView(items: List<String>, selected: String, editable: Boolean = false): AutoCompleteTextView =
        AutoCompleteTextView(this).apply {
            // AutoCompleteTextView filters its adapter by the current text on showDropDown().
            // With "100%" preselected that would hide every other scaling option, so use a
            // no-op Filter to always present the full list.
            val values = items.toList()
            setAdapter(object : ArrayAdapter<String>(this@SessionEditorActivity, android.R.layout.simple_dropdown_item_1line, values) {
                override fun getFilter(): Filter = object : Filter() {
                    override fun performFiltering(constraint: CharSequence?): FilterResults =
                        FilterResults().apply { this.values = values; count = values.size }
                    override fun publishResults(constraint: CharSequence?, results: FilterResults) {
                        notifyDataSetChanged()
                    }
                }
            })
            setText(selected)
            isEnabled = editable || items.size > 1
            if (!editable) {
                keyListener = null
                setOnClickListener { if (isEnabled) showDropDown() }
            }
            textSize = 15f
            setTextColor(resources.getColor(R.color.text_primary, theme))
            setBackgroundColor(resources.getColor(R.color.surface, theme))
            setPadding(16, 18, 16, 18)
        }

    private fun spinnerField(parent: LinearLayout, hint: String, items: List<String>, selected: String, editable: Boolean = false): AutoCompleteTextView {
        parent.addView(label(hint))
        return spinnerView(items, selected, editable).also {
            parent.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }
}

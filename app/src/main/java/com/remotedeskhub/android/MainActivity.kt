package com.remotedeskhub.android

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.inputmethod.InputMethodManager
import android.provider.MediaStore
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.Spinner
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.tabs.TabLayout
import java.io.File
import kotlin.math.abs

class MainActivity : AppCompatActivity() {
    private lateinit var store: SessionStore
    private lateinit var recycler: RecyclerView
    private lateinit var recyclerAlt: RecyclerView
    private var showingRecycler: RecyclerView? = null
    private var renderedTab = 0
    private var tabSlide: ValueAnimator? = null
    private lateinit var chips: ChipGroup
    private lateinit var groupScroll: View
    private lateinit var searchBar: View
    private lateinit var searchEdit: EditText
    private lateinit var tabLayout: TabLayout
    private var menuSearch: MenuItem? = null
    private var searchOpen = false
    private var activeTab = 0
    private var activeGroup = "全部"
    private var query = ""
    private var sessions: List<Session> = emptyList()
    private var history: List<ConnectionHistory> = emptyList()

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) handleImport(uri)
    }
    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) handleExport(uri)
    }
    private val editorLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        AppLogger.i("MainActivity", "editor result code=${result.resultCode}")
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            @Suppress("DEPRECATION")
            val s = data.getSerializableExtra("session") as? Session
            val connect = data.getBooleanExtra("connect", false)
            refresh()
            if (s != null && connect) openSession(s)
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLogger.i("MainActivity", "WRITE_EXTERNAL_STORAGE granted=$granted")
        if (granted) AppLogger.reopen(this)
        toast(if (granted) "调试日志已写入下载目录" else "未获存储权限，日志仅保存在应用内部")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        AppLogger.i("MainActivity", "onCreate start")
        setContentView(R.layout.activity_main)
        store = SessionStore.get(this)

        if (!AppLogger.hasExternalWritePermission(this)) {
            storagePermissionLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        // Light theme's default overflow icon is dark gray; force a white three-dot
        // so it stays clearly visible on the blue toolbar.
        toolbar.setOverflowIcon(ContextCompat.getDrawable(this, R.drawable.ic_overflow_white))
        recycler = findViewById(R.id.recycler)
        recyclerAlt = findViewById(R.id.recyclerAlt)
        showingRecycler = recycler
        chips = findViewById(R.id.groupChips)
        groupScroll = findViewById(R.id.groupScroll)
        searchBar = findViewById(R.id.searchBar)
        searchEdit = findViewById(R.id.searchEdit)
        tabLayout = findViewById(R.id.tabLayout)
        findViewById<FloatingActionButton>(R.id.fab).setOnClickListener {
            AppLogger.i("MainActivity", "FAB 新建会话 clicked")
            try {
                editorLauncher.launch(Intent(this, SessionEditorActivity::class.java))
            } catch (e: Exception) {
                AppLogger.e("MainActivity", "launch SessionEditorActivity failed", e)
                toast("打开新建会话失败：${e.message}")
            }
        }
        // X clears the text first; when the box is already empty it closes search.
        findViewById<View>(R.id.clearSearchBtn).setOnClickListener {
            if (searchEdit.text.isNotEmpty()) searchEdit.setText("") else closeSearch()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (searchOpen) {
                    closeSearch()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        tabLayout.addTab(tabLayout.newTab().setText(R.string.sessions))
        tabLayout.addTab(tabLayout.newTab().setText(R.string.history))
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) { slideToTab(tab.position) }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
        installTabSwipe(recycler)
        installTabSwipe(recyclerAlt)
        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { query = s?.toString()?.trim().orEmpty(); refresh() }
        })

        refresh()
    }

    override fun onResume() { super.onResume(); refresh() }

    /** Swipe left/right over the list to switch between 会话 (0) and 历史 (1).
     *  Uses an OnItemTouchListener so horizontal swipes are consumed before item
     *  click/long-click, while vertical scrolling stays with RecyclerView. */
    private fun installTabSwipe(rvTarget: RecyclerView) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var swiped = false
        rvTarget.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x; downY = e.y; swiped = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!swiped) {
                            val dx = e.x - downX
                            val dy = e.y - downY
                            if (abs(dx) > slop * 3f && abs(dx) > abs(dy) * 1.4f) {
                                swiped = true
                                val target = if (dx < 0) 1 else 0 // 左滑→历史，右滑→会话
                                if (target != activeTab) {
                                    tabLayout.getTabAt(target)?.select()
                                    rv.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                }
                                return true // consume remaining events of this gesture
                            }
                        }
                    }
                }
                return false
            }
            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                    swiped = false
                }
            }
            override fun onRequestDisallowInterceptTouchEvent(disallow: Boolean) {}
        })
    }

    /** ViewPager-style horizontal slide between 会话 and 历史: the outgoing page
     *  moves off to one side while the incoming page slides in from the other. */
    private fun slideToTab(target: Int) {
        activeTab = target
        updateFabVisibility()
        finishSlideIfRunning()
        if (target == renderedTab) {
            bindList(showingRecycler ?: recycler, target)
            return
        }
        val from = renderedTab
        val outgoing = showingRecycler ?: recycler
        val incoming = if (outgoing == recycler) recyclerAlt else recycler
        bindList(incoming, target)
        incoming.visibility = View.VISIBLE
        incoming.translationX = 0f
        incoming.alpha = 1f
        outgoing.translationX = 0f
        outgoing.alpha = 1f
        val width = (outgoing.width.coerceAtLeast(1)).toFloat()
        // 0→1 (去历史): outgoing 左移, incoming 从右侧进入; 1→0 方向相反
        val dir = if (target > from) -1f else 1f
        tabSlide = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                outgoing.translationX = dir * width * f
                incoming.translationX = -dir * width * (1f - f)
                outgoing.alpha = 1f - 0.35f * f
                incoming.alpha = 0.65f + 0.35f * f
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = finalizeSlide(outgoing, incoming, target)
                override fun onAnimationCancel(animation: Animator) = finalizeSlide(outgoing, incoming, target)
            })
            start()
        }
        AppLogger.i("MainActivity", "tab slide $from -> $target")
    }

    private fun finishSlideIfRunning() {
        tabSlide?.cancel()
        tabSlide = null
    }

    private fun finalizeSlide(outgoing: RecyclerView, incoming: RecyclerView, target: Int) {
        if (renderedTab == target && showingRecycler == incoming) return
        outgoing.visibility = View.GONE
        outgoing.translationX = 0f
        outgoing.alpha = 1f
        outgoing.adapter = null
        incoming.translationX = 0f
        incoming.alpha = 1f
        showingRecycler = incoming
        renderedTab = target
        tabSlide = null
    }

    private fun updateFabVisibility() {
        findViewById<FloatingActionButton>(R.id.fab).visibility =
            if (activeTab == 0) View.VISIBLE else View.GONE
    }

    private fun bindList(rv: RecyclerView, tab: Int) {
        val q = query.lowercase()
        val adapter: RecyclerView.Adapter<*> = if (tab == 0) {
            val shownSessions = sessions.filter { s ->
                (activeGroup == "全部" || s.group == activeGroup) &&
                (q.isEmpty() || listOf(s.name, s.host, s.username, s.tags, s.notes, s.group)
                    .any { it.lowercase().contains(q) })
            }
            SessionAdapter(shownSessions)
        } else {
            val shownHistory = history.filter { h ->
                q.isEmpty() || listOf(h.name, h.host, h.protocol, h.username)
                    .any { it.lowercase().contains(q) }
            }
            HistoryAdapter(shownHistory)
        }
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter
        rv.scrollToPosition(0)
    }

    private fun refresh() {
        sessions = store.all()
        history = store.history(50)
        renderChips()
        finishSlideIfRunning()
        bindList(showingRecycler ?: recycler, activeTab)
        updateFabVisibility()
    }

    private fun renderChips() {
        chips.removeAllViews()
        // Reset the horizontal scroll offset so "全部" is never clipped on the left
        // after rebuilding the chips.
        (chips.parent as? android.widget.HorizontalScrollView)?.scrollX = 0
        // Put "默认分组" last; user-defined groups come first, right after "全部".
        val groups = listOf("全部") + store.groups().filter { it != "默认分组" } + listOf("默认分组")
        if (!groups.contains(activeGroup)) activeGroup = "全部"
        val density = resources.displayMetrics.density
        val chipMin = (30f * density).toInt()
        val chipPadV = (3f * density).toInt()
        for (g in groups) {
            val chip = Chip(this).apply {
                text = g
                textSize = 12.5f
                chipMinHeight = chipMin.toFloat()
                minimumHeight = chipMin
                // Keep small vertical padding so 12.5sp CJK glyphs are not clipped.
                setPadding(paddingLeft, chipPadV, paddingRight, chipPadV)
                isCheckable = true
                isChecked = g == activeGroup
                setTextColor(resources.getColor(if (g == activeGroup) android.R.color.white else R.color.text_primary, theme))
                chipBackgroundColor = android.content.res.ColorStateList.valueOf(
                    resources.getColor(if (g == activeGroup) R.color.primary else R.color.divider, theme))
                setOnClickListener { activeGroup = g; refresh() }
            }
            if (g != "全部") {
                chip.setOnLongClickListener {
                    AppLogger.i("MainActivity", "group chip long click: $g")
                    groupActionDialog(g)
                    true
                }
            }
            chips.addView(chip)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        menuSearch = menu.findItem(R.id.menu_search)
        updateSearchIcon()
        return true
    }

    private fun updateSearchIcon() {
        menuSearch?.setIcon(if (searchOpen) R.drawable.ic_close_white else R.drawable.ic_search_white)
    }

    /** Swap the group-chip row for the search box, right where the chips were. */
    private fun openSearch() {
        searchOpen = true
        groupScroll.visibility = View.GONE
        searchBar.visibility = View.VISIBLE
        updateSearchIcon()
        searchEdit.requestFocus()
        searchEdit.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(searchEdit, InputMethodManager.SHOW_IMPLICIT)
        }
        AppLogger.i("MainActivity", "search opened")
    }

    private fun closeSearch() {
        searchOpen = false
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(searchEdit.windowToken, 0)
        searchEdit.setText("")
        query = ""
        searchBar.visibility = View.GONE
        groupScroll.visibility = View.VISIBLE
        updateSearchIcon()
        refresh()
        AppLogger.i("MainActivity", "search closed")
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_search -> { if (searchOpen) closeSearch() else openSearch() }
            R.id.menu_quick -> {
                AppLogger.i("MainActivity", "menu 快速连接 clicked")
                editorLauncher.launch(Intent(this, SessionEditorActivity::class.java).putExtra("quick", true))
            }
            R.id.menu_import -> importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            R.id.menu_export -> { exportMode = "1remote"; exportLauncher.launch("RemoteDeskHub-1Remote.json") }
            R.id.menu_backup -> { exportMode = "backup"; exportLauncher.launch(DataIO.defaultBackupName()) }
            R.id.menu_groups -> showGroupManager()
            R.id.menu_clear_history -> {
                AlertDialog.Builder(this).setTitle("清空历史连接")
                    .setMessage("确定清空最近连接历史？")
                    .setPositiveButton("确定") { _, _ -> store.clearHistory(); refresh() }
                    .setNegativeButton("取消", null).show()
            }
            R.id.menu_settings -> showSettings()
            R.id.menu_about -> showAbout()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun handleImport(uri: Uri) {
        try {
            val text = DataIO.readUri(this, uri)
            val items = DataIO.importAnyJson(text)
            if (items.isEmpty()) { toast("未解析到有效会话"); return }
            AlertDialog.Builder(this)
                .setTitle("导入 ${items.size} 条会话")
                .setMessage("按「名称+协议+主机+端口」去重。跳过/覆盖为合并导入；「恢复备份」会先自动快照当前数据，再用备份整体替换。")
                .setPositiveButton("跳过重复") { _, _ -> val r = store.importSessions(items, false); toast("新增 ${r.first} 条，跳过 ${items.size - r.first} 条"); refresh() }
                .setNeutralButton("覆盖重复") { _, _ -> val r = store.importSessions(items, true); toast("新增 ${r.first} 条，覆盖 ${r.second} 条"); refresh() }
                .setNegativeButton("恢复备份（替换）") { _, _ ->
                    val snapDir = File(filesDir, "auto-backups")
                    snapDir.mkdirs()
                    File(snapDir, "auto-" + DataIO.defaultBackupName()).writeText(DataIO.exportBackupJson(store.all()))
                    store.clearSessions()
                    store.importSessions(items, true)
                    toast("已自动快照并恢复 ${items.size} 条会话")
                    refresh()
                }
                .show()
        } catch (e: Exception) { toast("导入失败：${e.message}") }
    }

    private var exportMode = "backup"
    private fun handleExport(uri: Uri) {
        try {
            val text = if (exportMode == "1remote") DataIO.export1RemoteJson(store.all())
                       else DataIO.exportBackupJson(store.all())
            DataIO.writeUri(this, uri, text)
            toast("已导出 ${store.all().size} 条会话")
        } catch (e: Exception) { toast("导出失败：${e.message}") }
    }

    /** Rename / delete action sheet shared by long-pressing a group chip and group manager. */
    private fun groupActionDialog(g: String) {
        if (g == "默认分组" || g == "全部") {
            toast("默认分组不可修改或删除")
            return
        }
        val opts = arrayOf("重命名", "删除（会话移入默认分组）")
        AlertDialog.Builder(this).setTitle("分组：$g").setItems(opts) { _, op ->
            if (op == 0) renameGroup(g) else deleteGroupConfirm(g)
        }.setNegativeButton("取消", null).show()
    }

    private fun renameGroup(g: String) {
        val et = EditText(this).apply { setText(g); setSelection(g.length) }
        AlertDialog.Builder(this).setTitle("重命名分组").setView(et)
            .setPositiveButton("确定") { _, _ ->
                val ng = et.text.toString().trim()
                if (ng.isEmpty()) { toast("分组名不能为空"); return@setPositiveButton }
                if (ng == g) return@setPositiveButton
                if (store.groups().contains(ng)) { toast("分组名已存在"); return@setPositiveButton }
                val db = store.writableDatabase
                db.beginTransaction()
                try {
                    db.execSQL("INSERT OR IGNORE INTO groups (name) VALUES (?)", arrayOf(ng))
                    db.execSQL("UPDATE sessions SET \"group\"=? WHERE \"group\"=?", arrayOf(ng, g))
                    db.execSQL("DELETE FROM groups WHERE name=?", arrayOf(g))
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                if (activeGroup == g) activeGroup = ng
                AppLogger.i("MainActivity", "rename group $g -> $ng")
                refresh()
            }.setNegativeButton("取消", null).show()
    }

    private fun deleteGroupConfirm(g: String) {
        AlertDialog.Builder(this).setTitle("删除分组")
            .setMessage("确定删除分组「$g」？该分组下的会话将移入默认分组。")
            .setPositiveButton("删除") { _, _ ->
                store.removeGroup(g)
                if (activeGroup == g) activeGroup = "全部"
                AppLogger.i("MainActivity", "delete group $g")
                refresh()
            }.setNegativeButton("取消", null).show()
    }

    private fun showGroupManager() {
        fun show() {
            val groups = store.groups()
            val names = groups.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("分组管理（默认分组不可删）")
                .setItems(names) { _, which -> groupActionDialog(names[which]) }
                .setPositiveButton("新建分组") { _, _ ->
                    val et = EditText(this)
                    AlertDialog.Builder(this).setTitle("新建分组").setView(et)
                        .setPositiveButton("确定") { _, _ ->
                            val ng = et.text.toString().trim()
                            if (ng.isNotEmpty() && !groups.contains(ng)) { store.addGroup(ng); show(); refresh() }
                            else toast("分组名为空或已存在")
                        }.setNegativeButton("取消", null).show()
                }
                .setNegativeButton("关闭", null).show()
        }
        show()
    }

    private fun showSettings() {
        val d = resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (6 * d).toInt(), pad, (6 * d).toInt())
        }
        fun addSection(title: String) {
            box.addView(TextView(this).apply {
                text = title
                textSize = 14f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(resources.getColor(R.color.primary, theme))
                setPadding(0, (14 * d).toInt(), 0, (2 * d).toInt())
            })
        }
        fun addSwitch(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
            }
            val label = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            label.addView(TextView(this).apply {
                text = title
                textSize = 15f
                setTextColor(resources.getColor(R.color.text_primary, theme))
            })
            label.addView(TextView(this).apply {
                text = desc
                textSize = 11.5f
                setTextColor(resources.getColor(R.color.text_secondary, theme))
            })
            row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            val sw = Switch(this).apply { isChecked = checked }
            sw.setOnCheckedChangeListener { _: CompoundButton, on: Boolean -> onChange(on) }
            row.addView(sw)
            box.addView(row)
        }
        fun addSpinner(title: String, desc: String, items: List<String>, selected: Int, onSelect: (Int) -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
            }
            val label = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            label.addView(TextView(this).apply {
                text = title
                textSize = 15f
                setTextColor(resources.getColor(R.color.text_primary, theme))
            })
            label.addView(TextView(this).apply {
                text = desc
                textSize = 11.5f
                setTextColor(resources.getColor(R.color.text_secondary, theme))
            })
            row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            val sp = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, items).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                setSelection(selected.coerceIn(0, items.lastIndex))
            }
            var initializing = true
            sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (initializing) { initializing = false; return }
                    onSelect(position)
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            row.addView(sp)
            box.addView(row)
        }
        fun addAction(title: String, desc: String, button: String, onClick: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
                setOnClickListener { onClick() }
            }
            val label = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            label.addView(TextView(this).apply {
                text = title
                textSize = 15f
                setTextColor(resources.getColor(R.color.text_primary, theme))
            })
            label.addView(TextView(this).apply {
                text = desc
                textSize = 11.5f
                setTextColor(resources.getColor(R.color.text_secondary, theme))
            })
            row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(this).apply {
                text = button
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding((12 * d).toInt(), (5 * d).toInt(), (12 * d).toInt(), (5 * d).toInt())
                setTextColor(resources.getColor(R.color.primary, theme))
                setBackgroundResource(android.R.drawable.btn_default_small)
                setOnClickListener { onClick() }
            })
            box.addView(row)
        }

        val touchModes = listOf("触摸模式", "模拟鼠标")
        val touchDesc = "触摸模式：手指即指针；模拟鼠标：单指相对移动光标、轻点左键、双击第二下按住拖拽"
        val zoomDesc = "开启后双指捏合缩放画面，画面以鼠标为中心；关闭后双指仅用于滚动/右键"
        val landscapeDesc = "进入连接时锁定横屏；信息栏置顶、快捷键竖排于右侧"

        addSection("RDP 选项")
        addSpinner("触控操作方式", touchDesc, touchModes, AppPrefs.rdpInputMode(this)) {
            AppPrefs.setRdpInputMode(this, it)
        }
        addSwitch("双指捏合缩放", zoomDesc, AppPrefs.rdpPinchZoom(this)) {
            AppPrefs.setRdpPinchZoom(this, it)
        }
        addSwitch("横屏模式", landscapeDesc, AppPrefs.landscapeRdp(this)) {
            AppPrefs.setLandscapeRdp(this, it)
        }

        addSection("VNC 选项")
        addSpinner("触控操作方式", touchDesc, touchModes, AppPrefs.vncInputMode(this)) {
            AppPrefs.setVncInputMode(this, it)
        }
        addSwitch("双指捏合缩放", zoomDesc, AppPrefs.vncPinchZoom(this)) {
            AppPrefs.setVncPinchZoom(this, it)
        }
        addSwitch("横屏模式", landscapeDesc, AppPrefs.landscapeVnc(this)) {
            AppPrefs.setLandscapeVnc(this, it)
        }

        addSection("SSH 选项")
        val sshFontSizes = listOf("10", "11", "12", "13", "14", "16", "18", "20", "22", "24", "26", "28")
        addSpinner("字符大小（sp）", "全局默认字号；单条连接选「依照全局」时使用此值",
            sshFontSizes, sshFontSizes.indexOf(AppPrefs.sshFontSize(this).toString()).coerceAtLeast(0)) { idx ->
            AppPrefs.setSshFontSize(this, sshFontSizes[idx].toInt())
        }

        addSection("调试选项")
        addSwitch("调试日志", "写入 下载/RemoteDeskHub/RemoteDeskHub-debug.log，排查连接问题时开启；关闭后不再生成日志",
            AppPrefs.logEnabled(this)) { on ->
            AppPrefs.setLogEnabled(this, on)
            AppLogger.setEnabled(this, on)
        }
        addAction("导出调试日志", "分享 下载/RemoteDeskHub/RemoteDeskHub-debug.log 供排查问题", "导出") {
            shareLog()
        }

        val scroll = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this)
            .setTitle("全局选项")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .show()
    }

    private fun shareLog() {
        AppLogger.flush()
        val uri = AppLogger.getLogUri()
        if (uri == null) {
            toast(if (AppLogger.isEnabled()) "当前系统不支持直接分享，请到 下载/RemoteDeskHub 目录取日志"
                  else "调试日志已关闭，请先在全局选项中开启")
            return
        }
        try {
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT, "RemoteDeskHub-debug.log")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(android.content.Intent.createChooser(intent, "分享调试日志"))
        } catch (e: Exception) {
            toast("分享日志失败：${e.message}")
        }
    }

    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle("RemoteDeskHub Android 1.0.5")
            .setMessage(
                "与桌面版 RemoteDeskHub v1.0.3 数据格式兼容：\n" +
                "• 会话库、分组、历史、1Remote JSON、整体备份可互通\n" +
                "• 凭据使用 AndroidKeyStore AES-256 加密保存\n" +
                "• SSH（终端 + SFTP）、VNC（含 SSH 隧道、触摸手势）与 RDP（内嵌 FreeRDP 3）全部原生内嵌\n" +
                "• 无需安装任何外部远程桌面客户端\n\n" +
                "GPL-3.0-or-later"
            )
            .setPositiveButton("确定", null).show()
    }

    private fun openSession(s: Session) {
        AppLogger.i("MainActivity", "openSession ${s.protocol} ${s.host}:${s.port}")
        store.recordConnection(s)
        when (s.protocol) {
            Protocol.SSH -> startActivity(Intent(this, SshActivity::class.java).putExtra("session", s))
            Protocol.VNC -> startActivity(Intent(this, VncActivity::class.java).putExtra("session", s))
            Protocol.RDP -> startActivity(Intent(this, RdpActivity::class.java).putExtra("session", s))
        }
    }

    private fun editSession(s: Session) {
        AppLogger.i("MainActivity", "editSession id=${s.id} ${s.protocol} ${s.host}:${s.port}")
        editorLauncher.launch(Intent(this, SessionEditorActivity::class.java).putExtra("session", s))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Mask the last two octets of an IPv4 address in the list; never show the port. */
    private fun maskHostForList(host: String): String {
        val h = host.trim()
        val parts = h.split(".")
        if (parts.size == 4 && parts.all { p ->
                p.length in 1..3 && p.all(Char::isDigit) && p.toIntOrNull() in 0..255
            }) {
            return "${parts[0]}.${parts[1]}.*.*"
        }
        return h
    }

    inner class SessionAdapter(private val items: List<Session>) : RecyclerView.Adapter<SessionAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val badge: TextView = v.findViewById(R.id.protoBadge)
            val name: TextView = v.findViewById(R.id.nameText)
            val detail: TextView = v.findViewById(R.id.detailText)
        }
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH =
            VH(LayoutInflater.from(p.context).inflate(R.layout.item_session, p, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, pos: Int) {
            val s = items[pos]
            h.badge.text = s.protocol.wire
            h.badge.background.setTint(resources.getColor(when (s.protocol) {
                Protocol.SSH -> R.color.ssh_color; Protocol.VNC -> R.color.vnc_color; Protocol.RDP -> R.color.rdp_color
            }, theme))
            h.name.text = s.name
            val extras = mutableListOf<String>()
            if (s.username.isNotBlank()) extras.add(s.username)
            if (s.group.isNotBlank() && s.group != "默认分组") extras.add(s.group)
            if (s.tags.isNotBlank()) extras.add(s.tags)
            if (s.sshTunnel) extras.add("SSH隧道")
            if (s.notes.isNotBlank()) extras.add(s.notes)
            h.detail.text = (listOf(maskHostForList(s.host)) + extras).joinToString("  ·  ")
            h.itemView.setOnClickListener { openSession(s) }
            // Same card height/layout as history items; edit/delete live in the long-press menu.
            h.itemView.setOnLongClickListener {
                val opts = arrayOf("编辑会话", "删除会话")
                AlertDialog.Builder(this@MainActivity).setTitle(s.name).setItems(opts) { _, op ->
                    if (op == 0) editSession(s)
                    else AlertDialog.Builder(this@MainActivity).setTitle("删除会话")
                        .setMessage("确定删除「${s.name}」？")
                        .setPositiveButton("删除") { _, _ -> store.remove(s.id); refresh() }
                        .setNegativeButton("取消", null).show()
                }.setNegativeButton("取消", null).show()
                true
            }
        }
    }

    inner class HistoryAdapter(private val items: List<ConnectionHistory>) : RecyclerView.Adapter<HistoryAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val badge: TextView = v.findViewById(R.id.protoBadge)
            val name: TextView = v.findViewById(R.id.nameText)
            val detail: TextView = v.findViewById(R.id.detailText)
        }
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH =
            VH(LayoutInflater.from(p.context).inflate(R.layout.item_history, p, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, pos: Int) {
            val item = items[pos]
            h.badge.text = item.protocol
            h.badge.background.setTint(resources.getColor(when (item.protocol) {
                "VNC" -> R.color.vnc_color; "RDP" -> R.color.rdp_color; else -> R.color.ssh_color
            }, theme))
            h.name.text = item.name
            h.detail.text = "${maskHostForList(item.host)}  ·  ${item.connectedAt.replace('T', ' ')}"
            h.itemView.setOnClickListener {
                val s = Session(
                    name = item.name, protocol = Protocol.fromWire(item.protocol), host = item.host,
                    port = item.port, username = item.username, password = item.password
                )
                openSession(s)
            }
            h.itemView.setOnLongClickListener {
                val opts = arrayOf("保存会话", "删除历史")
                AlertDialog.Builder(this@MainActivity).setTitle(item.name)
                    .setItems(opts) { _, op ->
                        if (op == 0) saveHistoryAsSession(item) else confirmDeleteHistory(item)
                    }.setNegativeButton("取消", null).show()
                true
            }
        }
    }

    /** Save a history entry as a session; its name is always the full host:port. */
    private fun saveHistoryAsSession(h: ConnectionHistory) {
        val s = Session(
            name = "${h.host.trim()}:${h.port}",
            protocol = Protocol.fromWire(h.protocol),
            host = h.host,
            port = h.port,
            username = h.username,
            password = h.password
        )
        if (store.all().any { it.identity() == s.identity() }) {
            toast("会话已存在：${s.name}")
            return
        }
        store.add(s)
        AppLogger.i("MainActivity", "saved history as session ${s.protocol} ${s.name}")
        toast("已保存会话：${s.name}")
        refresh()
    }

    private fun confirmDeleteHistory(h: ConnectionHistory) {
        AlertDialog.Builder(this).setTitle("删除历史")
            .setMessage("确定删除「${h.name}」的连接历史？")
            .setPositiveButton("删除") { _, _ ->
                store.removeHistory(h.sessionId)
                refresh()
            }.setNegativeButton("取消", null).show()
    }

    companion object {
        private const val REQ_EDITOR = 1001
    }
}

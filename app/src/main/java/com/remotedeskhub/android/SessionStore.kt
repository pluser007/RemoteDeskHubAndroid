package com.remotedeskhub.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** SQLite schema compatible with desktop RemoteDeskHub's sessions.db. */
class SessionStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "sessions.db", null, 5) {

    companion object {
        private const val DEFAULT_GROUP = "默认分组"
        @Volatile private var INSTANCE: SessionStore? = null
        fun get(context: Context): SessionStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: SessionStore(context).also { INSTANCE = it }
            }
        fun nowIso(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
    }

    override fun onCreate(db: SQLiteDatabase) {
        // NOTE: SQLiteOpenHelper runs onCreate() inside a transaction. Executing
        // "PRAGMA journal_mode=WAL" here throws "cannot change into wal mode from
        // within a transaction" on first launch, crashing MainActivity.onCreate().
        // WAL is not required for a single-process session store; keep the default
        // rollback journal (optionally enabled in onOpen, outside any transaction).
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                protocol TEXT NOT NULL,
                host TEXT NOT NULL,
                port INTEGER NOT NULL,
                username TEXT,
                password TEXT,
                "group" TEXT,
                tags TEXT,
                notes TEXT,
                width INTEGER DEFAULT 1280,
                height INTEGER DEFAULT 800,
                color_depth INTEGER DEFAULT 32,
                full_screen INTEGER DEFAULT 0,
                ssh_tunnel INTEGER DEFAULT 0,
                ssh_tunnel_port INTEGER DEFAULT 22,
                vnc_password TEXT,
                vnc_encoding INTEGER DEFAULT 0,
                vnc_compress_level INTEGER DEFAULT -1,
                vnc_quality_level INTEGER DEFAULT -1,
                vnc_cursor_mode INTEGER DEFAULT 1,
                domain TEXT,
                rdp_adapt_window INTEGER DEFAULT 0,
                rdp_auto_fullscreen INTEGER DEFAULT 0,
                rdp_desktop_scale INTEGER DEFAULT 100,
                rdp_input_mode INTEGER DEFAULT 0,
                ssh_font_size INTEGER DEFAULT 14,
                key_file TEXT,
                created_at TEXT,
                updated_at TEXT)
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS history (
                session_id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                protocol TEXT NOT NULL,
                host TEXT NOT NULL,
                port INTEGER NOT NULL,
                username TEXT,
                password TEXT,
                connected_at TEXT NOT NULL)
        """.trimIndent())
        db.execSQL("CREATE TABLE IF NOT EXISTS groups (name TEXT PRIMARY KEY);")
        db.execSQL("INSERT OR IGNORE INTO groups (name) VALUES (?)", arrayOf(DEFAULT_GROUP))
    }

    override fun onOpen(db: SQLiteDatabase) {
        // Called outside onCreate/onUpgrade transactions; failure is harmless.
        runCatching { db.execSQL("PRAGMA journal_mode=WAL;") }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS groups (name TEXT PRIMARY KEY);")
            db.execSQL("INSERT OR IGNORE INTO groups (name) VALUES (?)", arrayOf(DEFAULT_GROUP))
        }
        if (oldVersion < 3) {
            val cols = columns(db, "sessions")
            fun addIfMissing(name: String, sql: String) {
                if (!cols.contains(name)) db.execSQL(sql)
            }
            addIfMissing("vnc_password", "ALTER TABLE sessions ADD COLUMN vnc_password TEXT;")
            addIfMissing("vnc_encoding", "ALTER TABLE sessions ADD COLUMN vnc_encoding INTEGER DEFAULT 0;")
            addIfMissing("vnc_compress_level", "ALTER TABLE sessions ADD COLUMN vnc_compress_level INTEGER DEFAULT -1;")
            addIfMissing("vnc_quality_level", "ALTER TABLE sessions ADD COLUMN vnc_quality_level INTEGER DEFAULT -1;")
            addIfMissing("vnc_cursor_mode", "ALTER TABLE sessions ADD COLUMN vnc_cursor_mode INTEGER DEFAULT 1;")
            addIfMissing("rdp_adapt_window", "ALTER TABLE sessions ADD COLUMN rdp_adapt_window INTEGER DEFAULT 0;")
            addIfMissing("rdp_auto_fullscreen", "ALTER TABLE sessions ADD COLUMN rdp_auto_fullscreen INTEGER DEFAULT 0;")
            addIfMissing("rdp_desktop_scale", "ALTER TABLE sessions ADD COLUMN rdp_desktop_scale INTEGER DEFAULT 100;")
            val hCols = columns(db, "history")
            if (!hCols.contains("password")) db.execSQL("ALTER TABLE history ADD COLUMN password TEXT;")
        }
        if (oldVersion < 4) {
            val cols = columns(db, "sessions")
            if (!cols.contains("rdp_input_mode"))
                db.execSQL("ALTER TABLE sessions ADD COLUMN rdp_input_mode INTEGER DEFAULT 0;")
        }
        if (oldVersion < 5) {
            val cols = columns(db, "sessions")
            if (!cols.contains("ssh_font_size"))
                db.execSQL("ALTER TABLE sessions ADD COLUMN ssh_font_size INTEGER DEFAULT 14;")
        }
        val g = db.rawQuery("SELECT DISTINCT \"group\" FROM sessions", null)
        g.use {
            while (it.moveToNext()) {
                val name = it.getString(0)?.trim().orEmpty()
                if (name.isNotEmpty()) db.execSQL("INSERT OR IGNORE INTO groups (name) VALUES (?)", arrayOf(name))
            }
        }
    }

    private fun columns(db: SQLiteDatabase, table: String): Set<String> {
        val out = HashSet<String>()
        db.rawQuery("PRAGMA table_info($table);", null).use {
            while (it.moveToNext()) out.add(it.getString(1))
        }
        return out
    }

    fun all(): List<Session> {
        val out = ArrayList<Session>()
        readableDatabase.rawQuery("SELECT * FROM sessions ORDER BY \"group\", name", null).use { c ->
            while (c.moveToNext()) out.add(readSession(c))
        }
        return out
    }

    fun get(id: Int): Session? = readableDatabase.rawQuery("SELECT * FROM sessions WHERE id=?", arrayOf(id.toString())).use { c ->
        if (c.moveToNext()) readSession(c) else null
    }

    private fun col(c: android.database.Cursor, name: String): String? {
        val i = c.getColumnIndex(name)
        return if (i >= 0 && !c.isNull(i)) c.getString(i) else null
    }
    private fun intCol(c: android.database.Cursor, name: String, def: Int): Int =
        col(c, name)?.toIntOrNull() ?: def
    private fun boolCol(c: android.database.Cursor, name: String): Boolean =
        intCol(c, name, 0) != 0

    private fun readSession(c: android.database.Cursor): Session = Session(
        id = intCol(c, "id", 0),
        name = col(c, "name").orEmpty(),
        protocol = Protocol.fromWire(col(c, "protocol")),
        host = col(c, "host").orEmpty(),
        port = intCol(c, "port", 22),
        username = col(c, "username").orEmpty(),
        password = CredentialCrypto.decrypt(col(c, "password").orEmpty()),
        group = col(c, "group")?.takeIf { it.isNotBlank() } ?: DEFAULT_GROUP,
        tags = col(c, "tags").orEmpty(),
        notes = col(c, "notes").orEmpty(),
        width = intCol(c, "width", 1280),
        height = intCol(c, "height", 800),
        colorDepth = intCol(c, "color_depth", 32),
        fullScreen = boolCol(c, "full_screen"),
        sshTunnel = boolCol(c, "ssh_tunnel"),
        sshTunnelPort = intCol(c, "ssh_tunnel_port", 22),
        vncPassword = CredentialCrypto.decrypt(col(c, "vnc_password").orEmpty()),
        vncEncoding = intCol(c, "vnc_encoding", 0),
        vncCompressLevel = intCol(c, "vnc_compress_level", -1),
        vncQualityLevel = intCol(c, "vnc_quality_level", -1),
        vncCursorMode = intCol(c, "vnc_cursor_mode", 1).coerceIn(0, 2),
        domain = col(c, "domain").orEmpty(),
        rdpAdaptWindow = boolCol(c, "rdp_adapt_window"),
        rdpAutoFullScreen = boolCol(c, "rdp_auto_fullscreen"),
        rdpDesktopScale = intCol(c, "rdp_desktop_scale", 100).let { if (it > 0) it else 100 },
        rdpInputMode = intCol(c, "rdp_input_mode", 0).coerceIn(0, 1),
        sshFontSize = intCol(c, "ssh_font_size", 0), // 0 = follow global; 10..28 = per-session
        keyFile = col(c, "key_file").orEmpty(),
        createdAt = col(c, "created_at").orEmpty(),
        updatedAt = col(c, "updated_at").orEmpty()
    )

    private fun values(s: Session): ContentValues = ContentValues().apply {
        put("name", s.name)
        put("protocol", s.protocol.wire)
        put("host", s.host)
        put("port", s.port)
        put("username", s.username)
        put("password", CredentialCrypto.encrypt(s.password))
        put("group", s.group.ifBlank { DEFAULT_GROUP })
        put("tags", s.tags)
        put("notes", s.notes)
        put("width", s.width)
        put("height", s.height)
        put("color_depth", s.colorDepth)
        put("full_screen", if (s.fullScreen) 1 else 0)
        put("ssh_tunnel", if (s.sshTunnel) 1 else 0)
        put("ssh_tunnel_port", s.sshTunnelPort)
        put("vnc_password", CredentialCrypto.encrypt(s.vncPassword))
        put("vnc_encoding", s.vncEncoding)
        put("vnc_compress_level", s.vncCompressLevel)
        put("vnc_quality_level", s.vncQualityLevel)
        put("vnc_cursor_mode", s.vncCursorMode)
        put("domain", s.domain)
        put("rdp_adapt_window", if (s.rdpAdaptWindow) 1 else 0)
        put("rdp_auto_fullscreen", if (s.rdpAutoFullScreen) 1 else 0)
        put("rdp_desktop_scale", if (s.rdpDesktopScale > 0) s.rdpDesktopScale else 100)
        put("rdp_input_mode", s.rdpInputMode.coerceIn(0, 1))
        put("ssh_font_size", s.sshFontSize)
        put("key_file", s.keyFile)
        if (s.createdAt.isEmpty()) put("created_at", nowIso()) else put("created_at", s.createdAt)
        put("updated_at", nowIso())
    }

    /**
     * SQLiteDatabase.insert()/update() concatenate ContentValues keys directly into
     * SQL without quoting them. The desktop-compatible schema has a column named
     * "group", which is a SQLite reserved keyword, so quoted identifiers are required.
     */
    private fun bindArgs(v: ContentValues): Array<Any> {
        val args = ArrayList<Any>(v.size())
        for (key in v.keySet()) args.add(v.get(key) ?: "")
        return args.toTypedArray()
    }

    private fun insertRow(db: SQLiteDatabase, table: String, v: ContentValues): Long {
        val cols = v.keySet().joinToString(",") { "\"$it\"" }
        val marks = List(v.size()) { "?" }.joinToString(",")
        db.execSQL("INSERT INTO \"$table\" ($cols) VALUES ($marks)", bindArgs(v))
        return db.rawQuery("SELECT last_insert_rowid()", null).use { c ->
            if (c.moveToNext()) c.getLong(0) else -1L
        }
    }

    private fun updateRow(db: SQLiteDatabase, table: String, v: ContentValues, where: String, whereArgs: Array<String>): Int {
        val set = v.keySet().joinToString(",") { "\"$it\"=?" }
        val args = bindArgs(v).toMutableList()
        args.addAll(whereArgs)
        db.execSQL("UPDATE \"$table\" SET $set WHERE $where", args.toTypedArray())
        return 1
    }

    fun add(s: Session): Int {
        val db = writableDatabase
        val id = insertRow(db, "sessions", values(s)).toInt()
        s.id = id
        addGroup(s.group.ifBlank { DEFAULT_GROUP })
        return id
    }

    fun update(s: Session): Boolean {
        val db = writableDatabase
        updateRow(db, "sessions", values(s), "\"id\"=?", arrayOf(s.id.toString()))
        addGroup(s.group.ifBlank { DEFAULT_GROUP })
        return true
    }

    fun remove(id: Int): Boolean = writableDatabase.delete("sessions", "id=?", arrayOf(id.toString())) > 0

    fun groups(): List<String> {
        val out = ArrayList<String>()
        readableDatabase.rawQuery("SELECT name FROM groups ORDER BY name", null).use { c ->
            while (c.moveToNext()) {
                val g = c.getString(0)?.trim().orEmpty()
                if (g.isNotEmpty()) out.add(g)
            }
        }
        out.remove(DEFAULT_GROUP)
        out.add(0, DEFAULT_GROUP)
        return out
    }

    fun addGroup(name: String): Boolean {
        val g = name.trim()
        if (g.isEmpty()) return false
        writableDatabase.execSQL("INSERT OR IGNORE INTO groups (name) VALUES (?)", arrayOf(g))
        return true
    }

    fun removeGroup(name: String): Boolean {
        if (name.isBlank() || name == DEFAULT_GROUP) return false
        writableDatabase.execSQL("UPDATE sessions SET \"group\"=? WHERE \"group\"=?", arrayOf(DEFAULT_GROUP, name))
        writableDatabase.delete("groups", "name=?", arrayOf(name))
        return true
    }

    fun recordConnection(s: Session) {
        val key = if (s.id > 0) s.id else -1 - s.identity().hashCode().let { if (it == Int.MIN_VALUE) 0 else it }
        val v = ContentValues().apply {
            put("session_id", key)
            put("name", s.name.ifBlank { s.host })
            put("protocol", s.protocol.wire)
            put("host", s.host)
            put("port", s.port)
            put("username", s.username)
            put("password", CredentialCrypto.encrypt(s.password))
            put("connected_at", nowIso())
        }
        writableDatabase.insertWithOnConflict("history", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        writableDatabase.execSQL(
            "DELETE FROM history WHERE session_id NOT IN " +
            "(SELECT session_id FROM history ORDER BY connected_at DESC LIMIT 50)"
        )
    }

    fun history(limit: Int = 50): List<ConnectionHistory> {
        val out = ArrayList<ConnectionHistory>()
        readableDatabase.rawQuery(
            "SELECT * FROM history ORDER BY connected_at DESC LIMIT ?", arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(ConnectionHistory(
                sessionId = intCol(c, "session_id", 0),
                name = col(c, "name").orEmpty(),
                protocol = col(c, "protocol").orEmpty(),
                host = col(c, "host").orEmpty(),
                port = intCol(c, "port", 0),
                username = col(c, "username").orEmpty(),
                password = CredentialCrypto.decrypt(col(c, "password").orEmpty()),
                connectedAt = col(c, "connected_at").orEmpty()
            ))
        }
        return out
    }

    fun clearHistory() { writableDatabase.delete("history", null, null) }

    fun removeHistory(sessionId: Int): Boolean =
        writableDatabase.delete("history", "session_id=?", arrayOf(sessionId.toString())) > 0

    fun clearSessions() { writableDatabase.delete("sessions", null, null) }

    /** Import sessions; skip or overwrite duplicates by name+protocol+host+port. */
    fun importSessions(items: List<Session>, overwrite: Boolean): Pair<Int, Int> {
        val existing = all().associateBy { it.identity() }
        var added = 0
        var updated = 0
        for (s in items) {
            if (!s.isValid()) continue
            val old = existing[s.identity()]
            if (old == null) {
                s.id = 0
                add(s)
                added++
            } else if (overwrite) {
                s.id = old.id
                s.createdAt = old.createdAt
                update(s)
                updated++
            }
        }
        return added to updated
    }
}

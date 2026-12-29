package com.remotedeskhub.android

import android.app.Application
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Mirrors logcat (plus uncaught Java/Kotlin exceptions) into a plain-text log
 * file under the public Download/RemoteDeskHub directory so crashes and protocol
 * failures can be inspected without adb.
 * Controlled by the global "debug log" switch in AppPrefs.
 */
object AppLogger {
    private const val TAG = "RemoteDeskHub"
    private const val FILE_NAME = "RemoteDeskHub-debug.log"
    private const val REL_PATH = "Download/RemoteDeskHub"
    private const val MAX_BYTES = 4L * 1024 * 1024

    private val lock = Any()
    private var writer: BufferedWriter? = null
    private var currentUri: Uri? = null
    private var logcatProc: Process? = null
    private val linesSinceFlush = AtomicInteger(0)
    private var initialized = false
    @Volatile private var enabled = true

    fun init(app: Application) {
        synchronized(lock) {
            if (initialized) return
            initialized = true
        }
        enabled = AppPrefs.logEnabled(app)
        installCrashHandler()
        if (enabled) {
            reopen(app)
            startLogcatPump()
            i("AppLogger", "initialized; enabled=true log=$REL_PATH/$FILE_NAME")
        } else {
            Log.i(TAG, "AppLogger: debug log disabled by settings")
        }
    }

    /** Toggle debug logging at runtime from global settings. */
    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        if (on) {
            reopen(context)
            startLogcatPump()
            i("AppLogger", "debug log enabled")
        } else {
            synchronized(lock) {
                runCatching { writer?.flush(); writer?.close() }
                writer = null
                currentUri = null
            }
            stopLogcatPump()
            Log.i(TAG, "AppLogger: debug log disabled")
        }
    }

    fun isEnabled(): Boolean = enabled

    /** (Re)open the single canonical log file. Call after storage permission is granted. */
    fun reopen(context: Context) {
        synchronized(lock) {
            if (!enabled) {
                runCatching { writer?.flush(); writer?.close() }
                writer = null
                currentUri = null
                return
            }
            runCatching { writer?.flush(); writer?.close() }
            writer = null
            currentUri = null
            val out = try {
                openDownloadStream(context)
            } catch (e: Exception) {
                Log.w(TAG, "Cannot open public Download log: $e")
                val fallback = File(context.filesDir, FILE_NAME)
                runCatching<OutputStream> { FileOutputStream(fallback, true) }.getOrNull()
            }
            if (out != null) {
                writer = OutputStreamWriter(out, "UTF-8").buffered()
                writeLineLocked("=== RemoteDeskHub log @ ${now()} ===")
                writeLineLocked("device=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT} " +
                    "release=${Build.VERSION.RELEASE} abi=${Build.SUPPORTED_ABIS.joinToString()}")
                writeLineLocked("pkg=${context.packageName} ver=${
                    try { context.packageManager.getPackageInfo(context.packageName, 0).versionName } catch (_: Exception) { "?" }
                }")
                writer?.flush()
            }
        }
    }

    fun hasExternalWritePermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return true // MediaStore owns its own file
        return context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun openDownloadStream(context: Context): OutputStream {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            // Collect every log file this app has ever created (including OEM-generated
            // "(1)/(2)" duplicates) and delete all but ONE canonical file. OEM MediaStore
            // builds (e.g. MagicOS) don't reliably match RELATIVE_PATH, so querying only
            // DISPLAY_NAME and reconciling here guarantees a single, stable log file.
            val rows = resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.RELATIVE_PATH, MediaStore.MediaColumns.SIZE),
                "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
                arrayOf("RemoteDeskHub-debug%"),
                null
            )?.use { c ->
                val list = ArrayList<Triple<Long, String, Long>>() // id, displayName, size
                while (c.moveToNext()) {
                    list.add(Triple(c.getLong(0), c.getString(1) ?: "", c.getLong(3)))
                }
                list
            } ?: emptyList()

            val canonical = rows.firstOrNull { it.second == FILE_NAME }
                ?: rows.firstOrNull { it.second.startsWith(FILE_NAME) }
            if (canonical != null) {
                for (r in rows) {
                    if (r.first != canonical.first) {
                        runCatching {
                            resolver.delete(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, r.first), null, null)
                        }
                    }
                }
            }
            val uri = canonical?.first?.let { ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it) }
                ?: ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, REL_PATH)
                }.let { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it) }
                    ?: throw IllegalStateException("MediaStore insert returned null")
            val size = canonical?.third ?: resolver.query(
                uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null
            )?.use { c -> if (c.moveToNext()) c.getLong(0) else 0L } ?: 0L
            val append = size in 1 until MAX_BYTES
            // Mode "wa" truncates on every app start; use pure append "a" to keep history.
            val mode = if (append) "a" else "w"
            val stream = resolver.openOutputStream(uri, mode) ?: throw IllegalStateException("openOutputStream null")
            if (size >= MAX_BYTES) {
                stream.write("=== log rotated @ ${now()} ===\n".toByteArray(Charsets.UTF_8))
            }
            currentUri = uri
            return stream
        }
        // Android 7-9: direct file in public Download directory (needs WRITE_EXTERNAL_STORAGE)
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "RemoteDeskHub")
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("mkdirs failed: $dir")
        val f = File(dir, FILE_NAME)
        val append = f.exists() && f.length() in 1 until MAX_BYTES
        return FileOutputStream(f, append)
    }

    fun i(tag: String, msg: String) { Log.i(tag, msg); write("$tag: $msg", flushNow = true) }
    fun w(tag: String, msg: String) { Log.w(tag, msg); write("WARN $tag: $msg", flushNow = true) }
    fun e(tag: String, msg: String, err: Throwable? = null) {
        Log.e(tag, msg, err)
        write("ERROR $tag: $msg", flushNow = true)
        if (err != null) write(Log.getStackTraceString(err), flushNow = true)
    }

    @JvmOverloads
    fun write(line: String, flushNow: Boolean = false) {
        if (!enabled) return
        synchronized(lock) {
            writeLineLocked(line)
            if (flushNow || linesSinceFlush.incrementAndGet() >= 16) {
                runCatching { writer?.flush() }
                linesSinceFlush.set(0)
            }
        }
    }

    private fun writeLineLocked(line: String) {
        if (!enabled) return
        runCatching {
            writer?.write(line)
            writer?.newLine()
        }
    }

    fun flush() {
        synchronized(lock) { runCatching { writer?.flush() } }
    }

    /** The exact MediaStore Uri this app writes to, for in-app "share log". */
    fun getLogUri(): android.net.Uri? = synchronized(lock) { currentUri }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            synchronized(lock) {
                writeLineLocked("=== FATAL EXCEPTION on ${thread.name} @ ${now()} ===")
                writeLineLocked(Log.getStackTraceString(error))
                var cause = error.cause
                while (cause != null) {
                    writeLineLocked("Caused by: ${Log.getStackTraceString(cause)}")
                    cause = cause.cause
                }
                runCatching { writer?.flush() }
            }
            try { Thread.sleep(400) } catch (_: InterruptedException) { }
            if (previous != null) previous.uncaughtException(thread, error)
            else kotlin.system.exitProcess(1)
        }
    }

    private fun startLogcatPump() {
        synchronized(lock) {
            if (!enabled || logcatProc != null) return
            try {
                val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-v", "threadtime"))
                logcatProc = proc
                Thread({
                    proc.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (!enabled) break
                            write(line)
                        }
                    }
                }, "RDH-LogcatPump").apply { isDaemon = true; start() }
            } catch (e: Exception) {
                write("logcat pump stopped: $e")
            }
        }
    }

    private fun stopLogcatPump() {
        synchronized(lock) {
            runCatching { logcatProc?.destroy() }
            logcatProc = null
        }
    }

    private fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
}

class RdhApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
    }
}

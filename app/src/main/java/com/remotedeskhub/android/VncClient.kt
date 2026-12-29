package com.remotedeskhub.android

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.Socket
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin RFB (VNC) 3.3 / 3.8 client.
 * Supports None & VNC-Auth security, ZRLE / Tight / Zlib / Hextile / RRE / CoRRE /
 * CopyRect / RAW encodings, CursorShape & DesktopSize pseudo-encodings,
 * pointer/keyboard events and incremental framebuffer updates.
 */
class VncClient(
    private val socket: Socket,
    private val password: String,
    private val encodingPref: Int,
    private val compressLevel: Int,
    private val qualityLevel: Int,
    private val listener: Listener
) {
    interface Listener {
        fun onConnected(width: Int, height: Int, name: String)
        fun onFrameUpdated(x: Int, y: Int, w: Int, h: Int)
        fun onCursorShape(pixels: IntArray, width: Int, height: Int, hotX: Int, hotY: Int)
        fun onDesktopSize(width: Int, height: Int)
        fun onStatus(text: String)
        fun onError(message: String)
        fun onDisconnected()
    }

    private val input = DataInputStream(socket.getInputStream())
    private val writeLock = Any()
    private val output = DataOutputStream(socket.getOutputStream())
    private val worker = Thread({ runLoop() }, "RFB-Reader")
    private val writeQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private val writer = Thread({
        try {
            while (running) {
                val b = writeQueue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                send(b)
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
        }
    }, "RFB-Writer")
    // TigerVNC / Xvnc keep a single zlib stream across all ZRLE rectangles
    // (each rect ends with Z_SYNC_FLUSH 00 00 FF FF, no new zlib header).
    // A persistent Inflater is therefore required for every subsequent frame.
    private val zrleInflater = Inflater()
    @Volatile private var running = true
    @Volatile private var ready = false

    @Volatile var frameWidth = 0
        private set
    @Volatile var frameHeight = 0
        private set
    @Volatile private var desktopName = ""
    @Volatile var cursorMode = 1
    @Volatile private var loggedFirstRect = false

    // Guarded by framebufferLock; UI thread copies dirty regions out.
    val framebufferLock = Any()
    var framebuffer = IntArray(0)
        private set

    private var fgColorLast = 0

    fun start() { worker.start(); writer.start() }

    fun stop() {
        running = false
        ready = false
        writeQueue.clear()
        writer.interrupt()
        try { socket.close() } catch (_: Exception) {}
        try { zrleInflater.end() } catch (_: Exception) {}
        if (worker.state != Thread.State.NEW && worker !== Thread.currentThread()) {
            try { worker.join(1500) } catch (_: Exception) {}
        }
    }

    private fun readFully(b: ByteArray, off: Int = 0, len: Int = b.size - off) {
        var done = 0
        while (done < len) {
            val n = input.read(b, off + done, len - done)
            if (n < 0) throw EOFException("连接已关闭")
            done += n
        }
    }
    private fun readU8(): Int = input.readUnsignedByte()
    private fun readU16(): Int = input.readUnsignedShort()
    private fun readU32(): Long = (input.readInt().toLong() and 0xFFFFFFFFL)
    private fun readPixel(): Int {
        val b = ByteArray(4)
        readFully(b)
        // Client pixel format is little-endian 32bpp, red-shift 0 / green 8 / blue 16:
        // wire bytes are [R,G,B,X] -> ARGB_8888 int 0xFFRRGGBB.
        return 0xFF000000.toInt() or
               ((b[2].toInt() and 0xFF) shl 16) or
               ((b[1].toInt() and 0xFF) shl 8) or
               (b[0].toInt() and 0xFF)
    }
    private fun readBytes(len: Int): ByteArray {
        val b = ByteArray(len)
        readFully(b)
        return b
    }
    private fun readString(len: Int): String = String(readBytes(len), Charsets.UTF_8)

    private fun send(b: ByteArray) {
        synchronized(writeLock) {
            output.write(b)
            output.flush()
        }
    }

    /** Enqueue client messages from the UI thread; the RFB-Writer thread performs the
     *  blocking socket write (Android StrictMode forbids network I/O on the main thread). */
    private fun sendAsync(b: ByteArray) {
        if (!running || !ready) return
        writeQueue.offer(b)
    }

    private fun log(msg: String) = AppLogger.write("VncClient: $msg")

    // ---------- Handshake ----------

    private fun runLoop() {
        var firstUpdate = true
        try {
            handshake()
            ready = true
            log("handshake ok ${frameWidth}x${frameHeight} name='$desktopName'")
            listener.onConnected(frameWidth, frameHeight, desktopName)
            // The very first FramebufferUpdateRequest must be non-incremental, otherwise
            // servers that have no pending changes never send the initial full screen.
            updateFramebufferRequest(false, 0, 0, frameWidth, frameHeight)
            while (running) {
                val msgType = input.readUnsignedByte()
                when (msgType) {
                    0 -> { handleFramebufferUpdate(); if (firstUpdate) { firstUpdate = false; log("first framebuffer update processed") } }
                    1 -> { /* SetColourMapEntries: padding(1) + firstColour(2) + count(2) + RGB */ skip(1); readU16(); val n = readU16(); skip(n * 6) }
                    2 -> { /* Bell */ }
                    // ServerCutText: padding(3) + length(4) + text; reading length before
                    // skipping padding desynchronises the whole byte stream.
                    3 -> { skip(3); val len = readU32().toInt(); val s = readString(len); listener.onStatus(s) }
                    150 -> { /* EndOfContinuousUpdates: no payload */ }
                    // ServerFence: padding(1) + flags(4) + length(1) + payload
                    248 -> { skip(1); readU32(); val n = readU8(); skip(n) }
                    else -> throw IllegalStateException("未知 RFB 消息类型 $msgType")
                }
            }
        } catch (e: Exception) {
            if (running) {
                AppLogger.e("VncClient", "VNC 会话异常: ${e.message}", e)
                listener.onError(e.message ?: "VNC 连接失败")
            }
        } finally {
            running = false
            try { socket.close() } catch (_: Exception) {}
            listener.onDisconnected()
        }
    }

    private fun skip(n: Int) {
        var left = n
        val buf = ByteArray(min(left, 8192))
        while (left > 0) {
            val r = input.read(buf, 0, min(left, buf.size))
            if (r < 0) throw EOFException()
            left -= r
        }
    }

    private fun handshake() {
        val ver = ByteArray(12)
        readFully(ver)
        val verStr = String(ver, Charsets.US_ASCII)
        if (!verStr.startsWith("RFB ")) throw IllegalStateException("不是 VNC 服务：$verStr")
        log("server version '$verStr'")
        val major = verStr.substring(4, 7).toIntOrNull() ?: 3
        val minor = verStr.substring(8, 11).toIntOrNull() ?: 3
        val use38 = major > 3 || (major == 3 && minor >= 7)
        val clientVer = if (use38) "RFB 003.008\n" else "RFB 003.003\n"
        send(clientVer.toByteArray(Charsets.US_ASCII))

        var secType: Int
        if (use38) {
            val count = readU8()
            if (count == 0) {
                val reasonLen = readU32().toInt()
                throw IllegalStateException("VNC 拒绝连接：${readString(reasonLen)}")
            }
            val types = (0 until count).map { readU8() }
            log("security types=$types passwordSet=${password.isNotEmpty()}")
            secType = when {
                password.isNotEmpty() && types.contains(2) -> 2
                types.contains(2) && !types.contains(1) -> 2
                types.contains(1) -> 1
                else -> {
                    val first = types.first()
                    throw IllegalStateException("不支持的 VNC 认证类型 $first（支持列表 $types，需要 None/VNC-Auth）")
                }
            }
            log("selected security type=$secType")
            send(byteArrayOf(secType.toByte()))
        } else {
            secType = readU32().toInt()
            log("v3.3 security type=$secType")
        }

        if (secType == 2) {
            if (password.isEmpty()) throw IllegalStateException("VNC 服务需要密码")
            val challenge = readBytes(16)
            val response = vncAuthEncrypt(password, challenge)
            send(response)
        } else if (secType != 1) {
            throw IllegalStateException("不支持的 VNC 认证类型 $secType")
        }

        if (use38) {
            val result = readU32()
            if (result != 0L) {
                val len = readU32().toInt()
                val reason = readString(len)
                log("auth failed reason='$reason'")
                throw IllegalStateException("VNC 认证失败（密码错误，VNC 密码仅前 8 位有效）：$reason")
            }
            log("auth ok")
        }

        // ClientInit: shared = 1
        send(byteArrayOf(1))

        // ServerInit
        frameWidth = readU16()
        frameHeight = readU16()
        skip(16) // server pixel format
        val nameLen = readU32().toInt()
        desktopName = readString(nameLen)
        synchronized(framebufferLock) { framebuffer = IntArray(frameWidth * frameHeight) { 0xFF000000.toInt() } }

        // SetPixelFormat (RFB 7.5.1, exactly 20 bytes): 32bpp, depth 24, little-endian,
        // true colour, RGB max = 0x00FF each (16-bit big-endian!), shift 0/8/16.
        // Writing single-byte 255 for max makes this 17 bytes; the server then consumes
        // the first 3 bytes of SetEncodings as pixel-format tail, desynchronising the
        // entire byte stream and crashing TigerVNC/Xvnc (remote display disappears).
        send(byteArrayOf(
            0, // SetPixelFormat
            0, 0, 0, // padding
            32, 24, 0, // bpp, depth, bigEndian
            1, // trueColour
            0, 255.toByte(), // red max   = 0x00FF
            0, 255.toByte(), // green max = 0x00FF
            0, 255.toByte(), // blue max  = 0x00FF
            0, 8, 16, // shifts
            0, 0, 0 // padding
        ))

        // SetEncodings: only registered RFB pseudo-encodings whose wire format we decode.
        // Unknown negative encodings (-1/-305/-308/-314/-321/-322) make TigerVNC/x11vnc
        // drop the session right after handshake. Tight (7) is intentionally omitted because
        // its JPEG sub-encoding requires libjpeg; ZRLE/Zlib/Hextile/RRE/CopyRect/RAW are lossless.
        val enc = ArrayList<Int>()
        if (cursorMode != 0) enc.add(-239) // RichCursor (0xFFFFFF11, TGHT RCHCURSR)
        enc.add(-223) // NewFBSize / DesktopSize (0xFFFFFF21)
        enc.add(-224) // LastRect (0xFFFFFF20)
        if (compressLevel >= 0) enc.add(-256 + compressLevel.coerceIn(0, 9))
        when (encodingPref) {
            1, 2 -> { enc.add(16); enc.add(6); enc.add(5); enc.add(2); enc.add(1); enc.add(0) } // Tight/Ultra -> ZRLE first
            3 -> { enc.add(16); enc.add(6); enc.add(5); enc.add(1); enc.add(2); enc.add(0) } // zrle
            4 -> { enc.add(6); enc.add(16); enc.add(5); enc.add(2); enc.add(1); enc.add(0) } // zlib
            5 -> { enc.add(5); enc.add(16); enc.add(6); enc.add(1); enc.add(2); enc.add(0) } // hextile
            6 -> { enc.add(0); enc.add(1); enc.add(5); enc.add(16); enc.add(6) } // raw
            else -> { enc.add(16); enc.add(6); enc.add(5); enc.add(2); enc.add(1); enc.add(0) } // auto
        }
        log("SetEncodings=$enc")
        val buf = java.io.ByteArrayOutputStream()
        val d = DataOutputStream(buf)
        d.writeByte(2) // SetEncodings
        d.writeByte(0)
        d.writeShort(enc.size)
        for (e in enc) d.writeInt(e)
        d.flush()
        send(buf.toByteArray())
    }

    /** RFB VNC authentication: reverse bits of each password byte, DES-ECB over 16-byte challenge. */
    private fun vncAuthEncrypt(password: String, challenge: ByteArray): ByteArray {
        val pw = password.take(8).toByteArray(Charsets.ISO_8859_1)
        for (i in pw.indices) {
            var b = pw[i].toInt() and 0xFF
            var r = 0
            for (k in 0 until 8) {
                r = (r shl 1) or (b and 1)
                b = b ushr 1
            }
            pw[i] = r.toByte()
        }
        val key = SecretKeySpec(pw, "DES")
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.doFinal(challenge)
    }

    // ---------- Framebuffer updates ----------

    private fun handleFramebufferUpdate() {
        skip(1) // padding
        val count = readU16()
        if (count > 0) log("FBU rects=$count")
        var dirty: IntArray? = null // x1,y1,x2,y2
        for (i in 0 until count) {
            val x = readU16()
            val y = readU16()
            val w = readU16()
            val h = readU16()
            val encoding = input.readInt()
            if (encoding >= 0 && encoding !in setOf(0, 1, 2, 5, 6, 7, 16)) {
                throw IllegalStateException("不支持的 VNC 编码 $encoding")
            }
            log("rect[$i] ($x,$y,${w}x$h) enc=$encoding")
            if (encoding >= 0) {
                decodeRect(x, y, w, h, encoding)
                dirty = mergeRect(dirty, x, y, x + w, y + h)
            } else {
                when (encoding) {
                    -223 -> resizeFramebuffer(w, h) // NewFBSize: new size is in rect header
                    -224 -> { /* LastRect: no payload */ }
                    -239 -> readCursorShape(x, y, w, h) // RichCursor: hotspot in rect header (x,y)
                    else -> { log("ignored pseudo-encoding $encoding at ($x,$y,${w}x${h})") }
                }
            }
        }
        updateFramebufferRequest(true, 0, 0, frameWidth, frameHeight)
        if (dirty != null) listener.onFrameUpdated(dirty[0], dirty[1], dirty[2] - dirty[0], dirty[3] - dirty[1])
    }

    private fun mergeRect(cur: IntArray?, x1: Int, y1: Int, x2: Int, y2: Int): IntArray =
        if (cur == null) intArrayOf(x1, y1, x2, y2)
        else intArrayOf(min(cur[0], x1), min(cur[1], y1), max(cur[2], x2), max(cur[3], y2))

    private fun resizeFramebuffer(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return
        frameWidth = w
        frameHeight = h
        synchronized(framebufferLock) {
            framebuffer = IntArray(w * h) { 0xFF000000.toInt() }
        }
        listener.onDesktopSize(w, h)
        updateFramebufferRequest(false, 0, 0, w, h)
    }

    /** RichCursor (-239): hotspot=(x,y) and size=(w,h) come from the rect header,
     *  followed by w*h pixels (client pixel format) and an X11 shape bitmask:
     *  bit 1 = opaque (visible cursor pixel), bit 0 = transparent.
     *  Bits are MSB-first within each row, padded to whole bytes. */
    private fun readCursorShape(hotX: Int, hotY: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val totalBytes = w * h * 4 + ((w + 7) / 8) * h
        if (w > 256 || h > 256) { skip(totalBytes); return } // still consume payload
        val count = w * h
        val pixels = IntArray(count)
        for (i in 0 until count) pixels[i] = readPixel()
        val maskRow = (w + 7) / 8
        val mask = readBytes(maskRow * h)
        for (row in 0 until h) {
            for (col in 0 until w) {
                val bitSet = (mask[row * maskRow + (col ushr 3)].toInt() ushr (7 - (col and 7))) and 1
                val idx = row * w + col
                pixels[idx] = if (bitSet != 0) {
                    pixels[idx] or 0xFF000000.toInt() // opaque cursor pixel
                } else {
                    pixels[idx] and 0x00FFFFFF // transparent background
                }
            }
        }
        listener.onCursorShape(pixels, w, h, hotX, hotY)
    }

    private fun decodeRect(x: Int, y: Int, w: Int, h: Int, encoding: Int) {
        if (w <= 0 || h <= 0) return
        if (!loggedFirstRect) {
            loggedFirstRect = true
            log("first rect encoding=$encoding at ($x,$y,${w}x${h})")
        }
        synchronized(framebufferLock) {
            // Never return early here: skipping the rect payload would desynchronise
            // the whole RFB byte stream. Resize instead so we always consume its bytes.
            if (framebuffer.size != frameWidth * frameHeight && frameWidth > 0 && frameHeight > 0) {
                framebuffer = IntArray(frameWidth * frameHeight) { 0xFF000000.toInt() }
            }
            val fb = framebuffer
            fun put(px: Int, py: Int, color: Int) {
                if (px in 0 until frameWidth && py in 0 until frameHeight) fb[py * frameWidth + px] = color or 0xFF000000.toInt()
            }
            when (encoding) {
                0 -> { // RAW
                    for (row in 0 until h) {
                        val py = y + row
                        if (py !in 0 until frameHeight) { skip(w * 4); continue }
                        for (col in 0 until w) {
                            val c = readPixel()
                            val px = x + col
                            if (px in 0 until frameWidth) fb[py * frameWidth + px] = c
                        }
                    }
                }
                1 -> { // CopyRect
                    val sx = readU16(); val sy = readU16()
                    for (row in h - 1 downTo 0) {
                        val dy = y + row; val sourceY = sy + row
                        if (dy !in 0 until frameHeight || sourceY !in 0 until frameHeight) continue
                        for (col in 0 until w) {
                            val dx = x + col; val sourceX = sx + col
                            if (dx in 0 until frameWidth && sourceX in 0 until frameWidth)
                                fb[dy * frameWidth + dx] = fb[sourceY * frameWidth + sourceX]
                        }
                    }
                }
                2 -> decodeRRE(x, y, w, h, false, ::put)
                4 -> decodeRRE(x, y, w, h, true, ::put)
                5 -> decodeHextile(x, y, w, h, ::put)
                6 -> { // Zlib
                    val len = readU32().toInt()
                    if (len <= 0 || len > 64 * 1024 * 1024) { skip(max(0, len)); return }
                    val compressed = readBytes(len)
                    InflaterInputStream(java.io.ByteArrayInputStream(compressed)).use { zin ->
                        val dis = DataInputStream(zin)
                        for (row in 0 until h) {
                            val py = y + row
                            for (col in 0 until w) {
                                val b = ByteArray(4); dis.readFully(b)
                                val c = ((b[3].toInt() and 0xFF) shl 24) or ((b[2].toInt() and 0xFF) shl 16) or
                                        ((b[1].toInt() and 0xFF) shl 8) or (b[0].toInt() and 0xFF)
                                put(x + col, py, c)
                            }
                        }
                    }
                }
                7 -> decodeTight(x, y, w, h, ::put)
                16 -> decodeZrle(x, y, w, h, ::put)
                else -> throw IllegalStateException("不支持的 VNC 编码 $encoding")
            }
        }
    }

    private fun decodeRRE(x: Int, y: Int, w: Int, h: Int, compact: Boolean, put: (Int, Int, Int) -> Unit) {
        val bg = readPixel()
        val n = if (compact) readU8() else readU32().toInt()
        for (row in 0 until h) for (col in 0 until w) put(x + col, y + row, bg)
        repeat(n) {
            val color = readPixel()
            val rx: Int; val ry: Int; val rw: Int; val rh: Int
            if (compact) {
                rx = readU8(); ry = readU8(); rw = readU8() + 1; rh = readU8() + 1
            } else {
                rx = readU16(); ry = readU16(); rw = readU16(); rh = readU16()
            }
            for (row in 0 until rh) for (col in 0 until rw) put(x + rx + col, y + ry + row, color)
        }
    }

    private fun decodeHextile(x: Int, y: Int, w: Int, h: Int, put: (Int, Int, Int) -> Unit) {
        var ty = y
        while (ty < y + h) {
            val th = min(16, y + h - ty)
            var tx = x
            while (tx < x + w) {
                val tw = min(16, x + w - tx)
                val flags = readU8()
                if (flags and 1 != 0) { // Raw
                    for (row in 0 until th) for (col in 0 until tw) put(tx + col, ty + row, readPixel())
                } else {
                    val bg = if (flags and 2 != 0) readPixel() else 0xFF000000.toInt()
                    for (row in 0 until th) for (col in 0 until tw) put(tx + col, ty + row, bg)
                    if (flags and 4 != 0) fgColorLast = readPixel()
                    if (flags and 8 != 0) {
                        val n = readU8()
                        repeat(n) {
                            val color = if (flags and 16 != 0) readPixel() else fgColorLast
                            val attr = readU8()
                            val sx = tx + (attr and 0x0F)
                            val sy = ty + ((attr ushr 4) and 0x0F)
                            val size = readU8()
                            val sw = min((size and 0x0F) + 1, x + w - sx)
                            val sh = min(((size ushr 4) and 0x0F) + 1, y + h - sy)
                            for (row in 0 until max(0, sh)) for (col in 0 until max(0, sw)) put(sx + col, sy + row, color)
                        }
                    }
                }
                tx += 16
            }
            ty += 16
        }
    }

    /** ZRLE per RFB 7.7.6 / TigerVNC ZRLEDecoder: 64x64 tiles, mode = rle(bit7)|palSize(bits0-6).
     *  Client pixel format is 32bpp/depth24/little-endian/RGB max 0xFF shift 0/8/16, so
     *  palette entries and raw pixels are 3-byte RGB (isLowCPixel). */
    private fun decodeZrle(x: Int, y: Int, w: Int, h: Int, put: (Int, Int, Int) -> Unit) {
        val len = readU32().toInt()
        if (len <= 0 || len > 64 * 1024 * 1024) { skip(max(0, len)); return }
        val raw = readBytes(len)
        val data = inflateZrle(raw)
        var pos = 0
        fun pixel(): Int {
            val r = data[pos++].toInt() and 0xFF
            val g = data[pos++].toInt() and 0xFF
            val b = data[pos++].toInt() and 0xFF
            return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
        }
        var ty = y
        while (ty < y + h) {
            val th = min(64, y + h - ty)
            var tx = x
            while (tx < x + w) {
                val tw = min(64, x + w - tx)
                val mode = data[pos++].toInt() and 0xFF
                val rle = (mode and 128) != 0
                val palSize = mode and 127
                val palette = IntArray(palSize) { pixel() }
                val tile = IntArray(tw * th)
                var p = 0
                if (palSize == 1) {
                    val c = palette[0]
                    for (i in tile.indices) tile[i] = c
                } else if (!rle) {
                    if (palSize == 0) { // raw: 3 bytes RGB per pixel
                        for (i in tile.indices) tile[i] = pixel()
                    } else { // packed pixels, MSB-first bppp-bit indices
                        val bppp = when {
                            palSize > 16 -> 8
                            palSize > 4 -> 4
                            palSize > 2 -> 2
                            else -> 1
                        }
                        val mask = (1 shl bppp) - 1
                        for (row in 0 until th) {
                            var byte = 0
                            var nbits = 0
                            for (col in 0 until tw) {
                                if (nbits == 0) { byte = data[pos++].toInt() and 0xFF; nbits = 8 }
                                nbits -= bppp
                                val idx = ((byte ushr nbits) and mask) and 127
                                tile[row * tw + col] = palette[idx]
                            }
                        }
                    }
                } else {
                    if (palSize == 0) { // plain RLE
                        while (p < tile.size) {
                            val c = pixel()
                            val rleLen = decodeRleLength(data, pos)
                            pos = rleLen.first
                            repeat(min(rleLen.second, tile.size - p)) { tile[p++] = c }
                        }
                    } else { // palette RLE
                        while (p < tile.size) {
                            var index = data[pos++].toInt() and 0xFF
                            var length = 1
                            if (index and 128 != 0) {
                                val rleLen = decodeRleLength(data, pos)
                                pos = rleLen.first
                                length = rleLen.second
                            }
                            index = index and 127
                            val c = palette[index]
                            repeat(min(length, tile.size - p)) { tile[p++] = c }
                        }
                    }
                }
                for (row in 0 until th) for (col in 0 until tw)
                    put(tx + col, ty + row, tile[row * tw + col])
                tx += 64
            }
            ty += 64
        }
        if (pos != data.size || zrleInflater.remaining > 0) {
            log("ZRLE warn rect=$len inflated=${data.size} consumed=$pos zrem=${zrleInflater.remaining}")
        } else {
            log("ZRLE ok len=$len inflated=${data.size}")
        }
    }

    /** Inflate a ZRLE rectangle using a persistent zlib stream.
     *  TigerVNC/Xvnc reuse one deflate stream across all ZRLE rects (each terminated by
     *  Z_SYNC_FLUSH "00 00 FF FF" with no new zlib header), so creating a fresh Inflater
     *  per frame fails from frame 2 with "incorrect header check". Other servers finish
     *  each stream (Z_FINISH), in which case we reset before feeding the next one. */
    private fun inflateZrle(raw: ByteArray, retried: Boolean = false): ByteArray {
        if (zrleInflater.finished()) zrleInflater.reset()
        val out = java.io.ByteArrayOutputStream()
        try {
            zrleInflater.setInput(raw)
            val buffer = ByteArray(8192)
            while (true) {
                val n = zrleInflater.inflate(buffer)
                if (n > 0) out.write(buffer, 0, n)
                if (zrleInflater.finished() || zrleInflater.needsInput() || zrleInflater.needsDictionary()) break
            }
            return out.toByteArray()
        } catch (e: java.util.zip.DataFormatException) {
            if (retried) throw IllegalStateException("ZRLE zlib 解压失败: ${e.message}")
            // Some servers deflateReset mid-session (fresh zlib header): reset and retry once.
            zrleInflater.reset()
            return inflateZrle(raw, true)
        }
    }

    /** Returns Pair(nextPosition, runLength) for RFB ZRLE RLE length byte(s). */
    private fun decodeRleLength(data: ByteArray, startPos: Int): Pair<Int, Int> {
        var pos = startPos
        var first = data[pos++].toInt() and 0xFF
        var length = first + 1
        while (first == 255) {
            first = data[pos++].toInt() and 0xFF
            length += first
        }
        return pos to length
    }

    private fun decodeTight(x: Int, y: Int, w: Int, h: Int, put: (Int, Int, Int) -> Unit) {
        // One compression-control byte per stream; bit 7 set means more control bytes follow.
        val controls = ArrayList<Int>()
        while (true) {
            val c = readU8()
            controls.add(c)
            if (c and 0x80 == 0 || controls.size >= 4) break
        }
        if (controls[0] and 0x40 != 0) { // solid fill
            val color = readPixel()
            for (row in 0 until h) for (col in 0 until w) put(x + col, y + row, color)
            return
        }
        val count = w * h
        if (count <= 0) return
        val rgb = ByteArray(count * 3)
        fun readStream(rawLen: Int, ctl: Int): ByteArray {
            var level = ctl and 0x0F
            if (ctl and 0x10 != 0) { // filter byte precedes stream data
                val filterId = readU8()
                if (filterId != 0) throw IllegalStateException("不支持 Tight 滤镜 $filterId")
            }
            if (level > 9) level = 0
            return readTightStream(rawLen, level)
        }
        if (controls.size >= 3) {
            // 32bpp / depth 24 / alphaMax=0: 3 independent byte streams (R, G, B).
            for (s in 0 until min(3, controls.size)) {
                val data = readStream(count, controls[s])
                if (data.size < count) throw IllegalStateException("Tight 流数据不足")
                for (i in 0 until count) rgb[i * 3 + s] = data[i]
            }
        } else {
            val data = readStream(count * 3, controls[0])
            System.arraycopy(data, 0, rgb, 0, min(data.size, rgb.size))
        }
        var idx = 0
        for (row in 0 until h) {
            for (col in 0 until w) {
                val r = rgb[idx++].toInt() and 0xFF
                val g = rgb[idx++].toInt() and 0xFF
                val b = rgb[idx++].toInt() and 0xFF
                put(x + col, y + row, (0xFF shl 24) or (r shl 16) or (g shl 8) or b)
            }
        }
    }

    private fun readTightStream(rawLen: Int, level: Int): ByteArray {
        if (level == 0 || rawLen < 12) return readBytes(rawLen)
        val compLen = readU32().toInt()
        if (compLen <= 0 || compLen > 64 * 1024 * 1024) throw IllegalStateException("Tight 压缩长度异常 $compLen")
        val compressed = readBytes(compLen)
        val out = ByteArray(rawLen)
        val inf = Inflater()
        try {
            inf.setInput(compressed)
            var done = 0
            while (done < rawLen && !inf.finished()) {
                val n = inf.inflate(out, done, rawLen - done)
                if (n <= 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break
                    throw IllegalStateException("Tight zlib 解压失败")
                }
                done += n
            }
            return out
        } finally { inf.end() }
    }

    // ---------- Client messages ----------

    fun updateFramebufferRequest(incremental: Boolean, x: Int, y: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        send(byteArrayOf(
            3,
            if (incremental) 1 else 0,
            (x ushr 8).toByte(), (x and 0xFF).toByte(),
            (y ushr 8).toByte(), (y and 0xFF).toByte(),
            (w ushr 8).toByte(), (w and 0xFF).toByte(),
            (h ushr 8).toByte(), (h and 0xFF).toByte()
        ))
    }

    fun sendPointer(x: Int, y: Int, buttonMask: Int) {
        val px = x.coerceIn(0, 65535); val py = y.coerceIn(0, 65535)
        sendAsync(byteArrayOf(
            5, buttonMask.toByte(),
            (px ushr 8).toByte(), (px and 0xFF).toByte(),
            (py ushr 8).toByte(), (py and 0xFF).toByte()
        ))
    }

    fun sendKey(keysym: Int, down: Boolean) {
        sendAsync(byteArrayOf(
            4, if (down) 1 else 0, 0, 0,
            (keysym ushr 24).toByte(), (keysym ushr 16).toByte(),
            (keysym ushr 8).toByte(), keysym.toByte()
        ))
    }

    fun sendCutText(text: String) {
        val b = text.toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        val d = DataOutputStream(out)
        d.writeByte(6); d.writeInt(0); d.writeInt(b.size); d.write(b); d.flush()
        sendAsync(out.toByteArray())
    }
}

/** Map Android KeyEvent key codes to X11 keysyms. */
object KeysymMapper {
    fun map(keyCode: Int, unicodeChar: Int = 0): Int {
        if (unicodeChar in 0x20..0x7E) return unicodeChar
        return when (keyCode) {
            android.view.KeyEvent.KEYCODE_DEL -> 0xFF08
            android.view.KeyEvent.KEYCODE_TAB -> 0xFF09
            android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> 0xFF0D
            android.view.KeyEvent.KEYCODE_ESCAPE -> 0xFF1B
            android.view.KeyEvent.KEYCODE_SPACE -> 0x0020
            android.view.KeyEvent.KEYCODE_HOME -> 0xFF50
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> 0xFF51
            android.view.KeyEvent.KEYCODE_DPAD_UP -> 0xFF52
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> 0xFF53
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> 0xFF54
            android.view.KeyEvent.KEYCODE_PAGE_UP -> 0xFF55
            android.view.KeyEvent.KEYCODE_PAGE_DOWN -> 0xFF56
            android.view.KeyEvent.KEYCODE_MOVE_END -> 0xFF57
            android.view.KeyEvent.KEYCODE_INSERT -> 0xFF63
            android.view.KeyEvent.KEYCODE_FORWARD_DEL -> 0xFFFF
            android.view.KeyEvent.KEYCODE_F1 -> 0xFFBE
            android.view.KeyEvent.KEYCODE_F2 -> 0xFFBF
            android.view.KeyEvent.KEYCODE_F3 -> 0xFFC0
            android.view.KeyEvent.KEYCODE_F4 -> 0xFFC1
            android.view.KeyEvent.KEYCODE_F5 -> 0xFFC2
            android.view.KeyEvent.KEYCODE_F6 -> 0xFFC3
            android.view.KeyEvent.KEYCODE_F7 -> 0xFFC4
            android.view.KeyEvent.KEYCODE_F8 -> 0xFFC5
            android.view.KeyEvent.KEYCODE_F9 -> 0xFFC6
            android.view.KeyEvent.KEYCODE_F10 -> 0xFFC7
            android.view.KeyEvent.KEYCODE_F11 -> 0xFFC8
            android.view.KeyEvent.KEYCODE_F12 -> 0xFFC9
            android.view.KeyEvent.KEYCODE_SHIFT_LEFT -> 0xFFE1
            android.view.KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xFFE2
            android.view.KeyEvent.KEYCODE_CTRL_LEFT -> 0xFFE3
            android.view.KeyEvent.KEYCODE_CTRL_RIGHT -> 0xFFE4
            android.view.KeyEvent.KEYCODE_ALT_LEFT -> 0xFFE9
            android.view.KeyEvent.KEYCODE_ALT_RIGHT -> 0xFFEA
            android.view.KeyEvent.KEYCODE_NUM_LOCK -> 0xFF7F
            android.view.KeyEvent.KEYCODE_SCROLL_LOCK -> 0xFF14
            android.view.KeyEvent.KEYCODE_MENU -> 0xFF67
            else -> unicodeChar.takeIf { it > 0 } ?: 0
        }
    }
}

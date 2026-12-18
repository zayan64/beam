package com.zayan.beam.net
import java.util.concurrent.atomic.AtomicBoolean
import android.os.StatFs
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

enum class Mode { IDLE, WAITING, SENDING, RECEIVING, DONE, ERROR }

data class FileEntry(val name: String, val size: Long, val done: Boolean = false, val uriString: String? = null)

data class TransferState(
    val mode: Mode = Mode.IDLE,
    val lanIp: String = "0.0.0.0",
    val port: Int = 48210,
    val currentFile: String = "",
    val transferredBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBps: Double = 0.0,
    val etaSeconds: Long = -1L,
    val files: List<FileEntry> = emptyList(),
    val recent: List<FileEntry> = emptyList(),
    val receiverFreeBytes: Long = -1L,
    val error: String = ""
)

object TransferEngine {
    private val bgFinalizeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    const val DEFAULT_PORT = 48210
    private const val PROTO_MAGIC_0 = 0x42.toByte() // 'B'
    private const val PROTO_MAGIC_1 = 0x4D.toByte() // 'M'
    private const val PROTO_VERSION = 4.toByte()
    private const val PREFS_NAME = "beam_resume"
    private const val BUF_SIZE = 1024 * 1024
    private const val SOCK_BUF = 4 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val MAX_NAME_BYTES = 1024
    private const val MAX_FILES = 10_000
    private const val STORAGE_RESERVE_BYTES = 100L * 1024L * 1024L

    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state.asStateFlow()

    @Volatile private var cancelled = false
    private val running = AtomicBoolean(false)
    @Volatile private var activeServer: ServerSocket? = null
    @Volatile private var activeSocket: Socket? = null

    private fun availableStorageBytes(): Long {
        return runCatching { StatFs(Environment.getDataDirectory().path).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
    }

    private fun isNoSpaceError(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            val m = cur.message.orEmpty()
            if (m.contains("ENOSPC", ignoreCase = true) || m.contains("No space left", ignoreCase = true)) return true
            cur = cur.cause
        }
        return false
    }

    fun getLanIp(context: Context): String {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val nets = listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
            for (net in nets.distinct()) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) continue
                val lp = cm.getLinkProperties(net) ?: continue
                val ip = lp.linkAddresses
                    .mapNotNull { it.address as? Inet4Address }
                    .firstOrNull { addr ->
                        val s = addr.hostAddress ?: ""
                        !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                            !s.startsWith("192.0.0.") && !s.startsWith("0.")
                    }?.hostAddress
                if (ip != null) return ip
            }
            "0.0.0.0"
        } catch (_: Exception) { "0.0.0.0" }
    }

    suspend fun refreshLanIp(context: Context) = withContext(Dispatchers.IO) {
        _state.update { it.copy(lanIp = getLanIp(context)) }
    }

    fun cancel() {
        cancelled = true
        runCatching { activeSocket?.close() }
        runCatching { activeServer?.close() }
        _state.update {
            if (it.mode == Mode.DONE) it else it.copy(mode = Mode.IDLE, speedBps = 0.0)
        }
    }

    private fun acquireLocks(context: Context): Pair<WifiManager.WifiLock?, PowerManager.WakeLock?> {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val wifiLock = wm.createWifiLock(mode, "beam:wifi").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "beam:wake").apply {
            setReferenceCounted(false)
            runCatching { acquire(30 * 60 * 1000L) }
        }
        return wifiLock to wakeLock
    }

    private fun releaseLocks(wifi: WifiManager.WifiLock?, wake: PowerManager.WakeLock?) {
        runCatching { if (wifi?.isHeld == true) wifi.release() }
        runCatching { if (wake?.isHeld == true) wake.release() }
    }

    private fun sanitizeName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\x00-\\x1F\\x7F]"), "")
            .replace("..", "_")
            .trim()
        return if (base.isEmpty()) "beam_${System.currentTimeMillis()}" else base.take(180)
    }

    private fun hex(bytes: ByteArray, limit: Int = 16): String {
        val chars = "0123456789abcdef"
        val out = StringBuilder(limit * 2)
        for (i in 0 until minOf(limit, bytes.size)) {
            val v = bytes[i].toInt() and 0xFF
            out.append(chars[v ushr 4]).append(chars[v and 0x0F])
        }
        return out.toString()
    }

    private fun first64kFingerprint(context: Context, uri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val tmp = ByteArray(65536)
        context.contentResolver.openInputStream(uri)?.use { input ->
            var left = tmp.size
            while (left > 0) {
                val n = input.read(tmp, 0, left)
                if (n < 0) break
                digest.update(tmp, 0, n)
                left -= n
            }
        }
        return hex(digest.digest(), 16)
    }

    private fun hashUri(context: Context, uri: Uri): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUF_SIZE)
        context.contentResolver.openInputStream(uri)?.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        } ?: throw IllegalStateException("Cannot verify received file")
        return digest.digest()
    }

    private fun hashFile(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUF_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest()
    }

    private fun queryMeta(context: Context, uri: Uri): Triple<String, Long, String> {
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = sanitizeName(it) }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        if (size < 0L) {
            size = runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }
                .getOrDefault(-1L)
        }
        if (size < 0L) throw IllegalArgumentException("Cannot determine size for $name")
        return Triple(name, size, first64kFingerprint(context, uri))
    }

    suspend fun startReceive(context: Context) = withContext(Dispatchers.IO) {
        if (!running.compareAndSet(false, true)) return@withContext
        cancelled = false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _state.update {
            it.copy(
                mode = Mode.WAITING, lanIp = getLanIp(context), port = DEFAULT_PORT,
                transferredBytes = 0L, totalBytes = 0L, speedBps = 0.0,
                etaSeconds = -1L, currentFile = "", files = emptyList(),
                receiverFreeBytes = availableStorageBytes(), error = ""
            )
        }
        TransferService.start(context)
        val (wifiLock, wakeLock) = acquireLocks(context)
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                receiveBufferSize = SOCK_BUF
                bind(InetSocketAddress(DEFAULT_PORT))
            }
            activeServer = server
            server.use { srv ->
                val sock = srv.accept()
                activeSocket = sock
                sock.use { s ->
                    s.tcpNoDelay = true
                    s.soTimeout = READ_TIMEOUT_MS
                    s.receiveBufferSize = SOCK_BUF
                    val input = DataInputStream(BufferedInputStream(s.getInputStream(), BUF_SIZE))
                    val output = DataOutputStream(s.getOutputStream())

                    val m0 = input.readByte()
                    val m1 = input.readByte()
                    val ver = input.readByte()
                    if (m0 != PROTO_MAGIC_0 || m1 != PROTO_MAGIC_1 || ver != PROTO_VERSION) {
                        throw IllegalArgumentException("Update Beam on both devices to v2.6+")
                    }

                    val totalFiles = input.readInt()
                    var totalBytes = input.readLong()
                    if (totalFiles !in 1..MAX_FILES || totalBytes < 0L) throw IllegalArgumentException("Invalid header")
                    val initialFree = availableStorageBytes()
                    output.writeLong(initialFree)
                    output.flush()
                    _state.update { it.copy(mode = Mode.RECEIVING, totalBytes = totalBytes, receiverFreeBytes = initialFree) }

                    val buf = ByteArray(BUF_SIZE)
                    val expectedHash = ByteArray(32)
                    val doneList = mutableListOf<FileEntry>()
                    var totalDone = 0L
                    var lastTick = System.nanoTime()
                    var bytesAtTick = 0L

                    for (i in 0 until totalFiles) {
                        if (cancelled) break
                        val nameLen = input.readInt()
                        if (nameLen == 0) break
                        if (nameLen !in 1..MAX_NAME_BYTES) throw IllegalArgumentException("Invalid filename length")
                        val nameBytes = ByteArray(nameLen)
                        input.readFully(nameBytes)
                        val fileName = sanitizeName(String(nameBytes, Charsets.UTF_8))
                        val fileSize = input.readLong()
                        if (fileSize < 0L) throw IllegalArgumentException("Invalid file size")
                        val fp = input.readUTF()
                        var lastDoneUri: String? = null
                        val key = "${fileName}_${fileSize}_$fp"
                        _state.update { it.copy(currentFile = fileName) }

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            var outUri: Uri? = prefs.getString(key, null)?.let { Uri.parse(it) }
                            var existingOffset = 0L
                            if (outUri != null) {
                                existingOffset = runCatching {
                                    context.contentResolver.openFileDescriptor(outUri!!, "r")?.use { pfd ->
                                        maxOf(0L, pfd.statSize)
                                    } ?: -1L
                                }.getOrDefault(-1L)
                                if (existingOffset < 0L || existingOffset > fileSize) {
                                    runCatching { context.contentResolver.delete(outUri!!, null, null) }
                                    prefs.edit().remove(key).apply()
                                    outUri = null
                                    existingOffset = 0L
                                }
                            }
                            if (outUri == null) {
                                val values = ContentValues().apply {
                                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Beam")
                                    put(MediaStore.Downloads.IS_PENDING, 1)
                                }
                                outUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                                    ?: throw IllegalStateException("Cannot create output file")
                                prefs.edit().putString(key, outUri.toString()).apply()
                            }

                            val freeNow29 = availableStorageBytes()
                            val safeFree29 = (freeNow29 - STORAGE_RESERVE_BYTES).coerceAtLeast(0L)
                            val needed29 = (fileSize - existingOffset).coerceAtLeast(0L)
                            _state.update { it.copy(receiverFreeBytes = freeNow29) }
                            if (needed29 > safeFree29) {
                                if (existingOffset == 0L) {
                                    runCatching { context.contentResolver.delete(outUri, null, null) }
                                    prefs.edit().remove(key).apply()
                                }
                                output.writeLong(-1L)
                                output.flush()
                                totalBytes = (totalBytes - fileSize).coerceAtLeast(totalDone)
                                doneList.add(FileEntry("$fileName (No space)", fileSize, false))
                                _state.update { it.copy(files = doneList.toList(), totalBytes = totalBytes) }
                                continue
                            }
                            output.writeLong(existingOffset)
                            output.flush()
                            totalDone += existingOffset
                            bytesAtTick = totalDone

                            val inlineDigest = MessageDigest.getInstance("SHA-256")
                            var remaining = fileSize - existingOffset
                            if (remaining > 0L) {
                                context.contentResolver.openFileDescriptor(outUri, "rw")?.use { pfd ->
                                    FileOutputStream(pfd.fileDescriptor).use { rawOut ->
                                        if (existingOffset > 0L) rawOut.channel.position(existingOffset)
                                        val out = BufferedOutputStream(rawOut, BUF_SIZE)
                                        while (remaining > 0 && !cancelled) {
                                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                            val n = input.read(buf, 0, toRead)
                                            if (n < 0) throw IllegalStateException("Connection dropped (resume saved)")
                                            out.write(buf, 0, n)
                                            inlineDigest.update(buf, 0, n)
                                            remaining -= n
                                            totalDone += n
                                            val now = System.nanoTime()
                                            if (now - lastTick >= 200_000_000L) {
                                                val dt = (now - lastTick) / 1e9
                                                val bps = (totalDone - bytesAtTick) / dt
                                                val eta = if (bps > 1) ((totalBytes - totalDone) / bps).toLong() else -1L
                                                lastTick = now; bytesAtTick = totalDone
                                                _state.update { it.copy(transferredBytes = totalDone, speedBps = bps, etaSeconds = eta) }
                                            }
                                        }
                                        out.flush()
                                    }
                                } ?: throw IllegalStateException("Cannot open output file")
                            }
                            if (cancelled) return@withContext

                            input.readFully(expectedHash)
                            {
                                val actualHash = inlineDigest.digest()
                                if (!actualHash.contentEquals(expectedHash)) {
                                    runCatching { context.contentResolver.delete(outUri, null, null) }
                                    prefs.edit().remove(key).apply()
                                    throw IllegalStateException("Checksum mismatch on $fileName")
                                }
                            }
                            prefs.edit().remove(key).apply()
                            lastDoneUri = outUri.toString()
                            val finalizeUri = outUri
                            bgFinalizeScope.launch {
                                runCatching {
                                    val doneVals = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                                    context.contentResolver.update(finalizeUri, doneVals, null, null)
                                }
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Beam")
                            if (!dir.exists()) dir.mkdirs()
                            val partFile = File(dir, "$key.part")
                            var existingOffset = if (partFile.exists()) partFile.length() else 0L
                            if (existingOffset > fileSize) {
                                partFile.delete()
                                existingOffset = 0L
                            }
                            val freeNowLegacy = availableStorageBytes()
                            val safeFreeLegacy = (freeNowLegacy - STORAGE_RESERVE_BYTES).coerceAtLeast(0L)
                            val neededLegacy = (fileSize - existingOffset).coerceAtLeast(0L)
                            _state.update { it.copy(receiverFreeBytes = freeNowLegacy) }
                            if (neededLegacy > safeFreeLegacy) {
                                output.writeLong(-1L)
                                output.flush()
                                totalBytes = (totalBytes - fileSize).coerceAtLeast(totalDone)
                                doneList.add(FileEntry("$fileName (No space)", fileSize, false))
                                _state.update { it.copy(files = doneList.toList(), totalBytes = totalBytes) }
                                continue
                            }
                            output.writeLong(existingOffset)
                            output.flush()
                            totalDone += existingOffset
                            bytesAtTick = totalDone

                            val inlineDigest = MessageDigest.getInstance("SHA-256")
                            var remaining = fileSize - existingOffset
                            if (remaining > 0L) {
                                BufferedOutputStream(FileOutputStream(partFile, existingOffset > 0L), BUF_SIZE).use { out ->
                                    while (remaining > 0 && !cancelled) {
                                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                        val n = input.read(buf, 0, toRead)
                                        if (n < 0) throw IllegalStateException("Connection dropped (resume saved)")
                                        out.write(buf, 0, n)
                                        inlineDigest.update(buf, 0, n)
                                        remaining -= n
                                        totalDone += n
                                        val now = System.nanoTime()
                                        if (now - lastTick >= 200_000_000L) {
                                            val dt = (now - lastTick) / 1e9
                                            val bps = (totalDone - bytesAtTick) / dt
                                            val eta = if (bps > 1) ((totalBytes - totalDone) / bps).toLong() else -1L
                                            lastTick = now; bytesAtTick = totalDone
                                            _state.update { it.copy(transferredBytes = totalDone, speedBps = bps, etaSeconds = eta) }
                                        }
                                    }
                                    out.flush()
                                }
                            }
                            if (cancelled) return@withContext

                            input.readFully(expectedHash)
                            {
                                val actualHash = inlineDigest.digest()
                                if (!actualHash.contentEquals(expectedHash)) {
                                    partFile.delete()
                                    throw IllegalStateException("Checksum mismatch on $fileName")
                                }
                            }
                            var finalFile = File(dir, fileName)
                            if (finalFile.exists()) finalFile = File(dir, "${System.currentTimeMillis()}_$fileName")
                            if (!partFile.renameTo(finalFile)) partFile.copyTo(finalFile, overwrite = true).also { partFile.delete() }
                            val scanPath = finalFile.absolutePath
                            bgFinalizeScope.launch {
                                runCatching {
                                    MediaScannerConnection.scanFile(context, arrayOf(scanPath), null, null)
                                }
                            }
                        }

                        doneList.add(FileEntry(fileName, fileSize, true, lastDoneUri))
                        _state.update { it.copy(files = doneList.toList(), transferredBytes = totalDone) }
                    }
                    if (!cancelled) {
                        _state.update {
                            it.copy(
                                mode = Mode.DONE, transferredBytes = totalDone, etaSeconds = 0L,
                                recent = (doneList + it.recent).take(12)
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (!cancelled) {
                val msg = if (isNoSpaceError(e)) "Storage full on receiver (ENOSPC)" else (e.message ?: "Receive failed")
                _state.update { it.copy(mode = Mode.ERROR, error = msg) }
            }
        } finally {
            activeServer = null; activeSocket = null
            releaseLocks(wifiLock, wakeLock)
            running.set(false)
        }
    }

    suspend fun startSend(context: Context, host: String, port: Int, uris: List<Uri>) = withContext(Dispatchers.IO) {
        if (!running.compareAndSet(false, true)) return@withContext
        cancelled = false
        val target = host.trim()
        if (target.isEmpty() || target == "0.0.0.0" || target == "127.0.0.1" || target.startsWith("192.0.0.")) {
            _state.update { it.copy(mode = Mode.ERROR, error = "Invalid receiver IP ($target)") }
            running.set(false)
            return@withContext
        }
        TransferService.start(context)
        val (wifiLock, wakeLock) = acquireLocks(context)
        try {
            val metas = uris.map { it to queryMeta(context, it) }
            val totalBytes = metas.sumOf { it.second.second }
            val entries = metas.map { FileEntry(it.second.first, it.second.second, false) }.toMutableList()
            _state.update {
                it.copy(
                    mode = Mode.SENDING, port = port, transferredBytes = 0L, totalBytes = totalBytes,
                    speedBps = 0.0, etaSeconds = -1L, files = entries.toList(), currentFile = "", error = ""
                )
            }
            var connectedSock: Socket? = null
            var lastConnErr: Exception? = null
            val deadline = System.currentTimeMillis() + 6_000L
            while (!cancelled && connectedSock == null) {
                val candidate = Socket()
                try {
                    activeSocket = candidate
                    candidate.connect(InetSocketAddress(target, port), 3_000)
                    connectedSock = candidate
                } catch (e: Exception) {
                    lastConnErr = e
                    runCatching { candidate.close() }
                    if (System.currentTimeMillis() >= deadline) break
                    Thread.sleep(500L)
                }
            }
            val sock = connectedSock ?: throw (lastConnErr ?: IllegalStateException("Connection timed out"))
            activeSocket = sock
            sock.use { s ->
                s.tcpNoDelay = true
                s.soTimeout = READ_TIMEOUT_MS
                s.sendBufferSize = SOCK_BUF
                val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), BUF_SIZE))
                val inputAck = DataInputStream(s.getInputStream())

                out.writeByte(PROTO_MAGIC_0.toInt())
                out.writeByte(PROTO_MAGIC_1.toInt())
                out.writeByte(PROTO_VERSION.toInt())
                out.writeInt(metas.size)
                out.writeLong(totalBytes)
                out.flush()
                val rxFree = inputAck.readLong()
                var effectiveTotalBytes = totalBytes
                _state.update { it.copy(receiverFreeBytes = rxFree) }

                val buf = ByteArray(BUF_SIZE)
                var totalDone = 0L
                var lastTick = System.nanoTime()
                var bytesAtTick = 0L

                metas.forEachIndexed { idx, (uri, meta) ->
                    if (cancelled) return@forEachIndexed
                    val (name, size, fp) = meta
                    _state.update { it.copy(currentFile = name) }
                    val nameBytes = name.toByteArray(Charsets.UTF_8)
                    out.writeInt(nameBytes.size)
                    out.write(nameBytes)
                    out.writeLong(size)
                    out.writeUTF(fp)
                    out.flush()

                    val rawOffset = inputAck.readLong()
                    if (rawOffset == -1L) {
                        effectiveTotalBytes = (effectiveTotalBytes - size).coerceAtLeast(totalDone)
                        entries[idx] = entries[idx].copy(name = "$name (No space)", done = false)
                        _state.update { it.copy(files = entries.toList(), totalBytes = effectiveTotalBytes) }
                        return@forEachIndexed
                    }
                    val resumeOffset = rawOffset.coerceIn(0L, size)
                    totalDone += resumeOffset
                    bytesAtTick = totalDone

                    val inlineDigest = MessageDigest.getInstance("SHA-256")
                    var remaining = size - resumeOffset
                    if (remaining > 0L) {
                        var seekedViaChannel = false
                        if (resumeOffset > 0L) {
                            runCatching {
                                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                                    FileInputStream(pfd.fileDescriptor).use { rawIn ->
                                        rawIn.channel.position(resumeOffset)
                                        seekedViaChannel = true
                                        val input = BufferedInputStream(rawIn, BUF_SIZE)
                                        while (remaining > 0 && !cancelled) {
                                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                            val n = input.read(buf, 0, toRead)
                                            if (n < 0) throw IllegalStateException("Unexpected end of $name")
                                            out.write(buf, 0, n)
                                            inlineDigest.update(buf, 0, n)
                                            remaining -= n
                                            totalDone += n
                                            val now = System.nanoTime()
                                            if (now - lastTick >= 200_000_000L) {
                                                val dt = (now - lastTick) / 1e9
                                                val bps = (totalDone - bytesAtTick) / dt
                                                val eta = if (bps > 1) ((totalBytes - totalDone) / bps).toLong() else -1L
                                                lastTick = now; bytesAtTick = totalDone
                                                _state.update { it.copy(transferredBytes = totalDone, speedBps = bps, etaSeconds = eta) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (!seekedViaChannel && remaining > 0L) {
                            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                                var toSkip = resumeOffset
                                while (toSkip > 0L) {
                                    val sk = rawIn.skip(toSkip)
                                    if (sk <= 0L) {
                                        if (rawIn.read() < 0) break else toSkip -= 1L
                                    } else toSkip -= sk
                                }
                                val input = BufferedInputStream(rawIn, BUF_SIZE)
                                while (remaining > 0 && !cancelled) {
                                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                    val n = input.read(buf, 0, toRead)
                                    if (n < 0) throw IllegalStateException("Unexpected end of $name")
                                    out.write(buf, 0, n)
                                    inlineDigest.update(buf, 0, n)
                                    remaining -= n
                                    totalDone += n
                                    val now = System.nanoTime()
                                    if (now - lastTick >= 200_000_000L) {
                                        val dt = (now - lastTick) / 1e9
                                        val bps = (totalDone - bytesAtTick) / dt
                                        val eta = if (bps > 1) ((totalBytes - totalDone) / bps).toLong() else -1L
                                        lastTick = now; bytesAtTick = totalDone
                                        _state.update { it.copy(transferredBytes = totalDone, speedBps = bps, etaSeconds = eta) }
                                    }
                                }
                            } ?: throw IllegalStateException("Cannot read $name")
                        }
                    }
                    if (!cancelled) {
                        val finalHash = inlineDigest.digest()
                        out.write(finalHash)
                        out.flush()
                    }
                    entries[idx] = entries[idx].copy(done = true)
                    _state.update { it.copy(files = entries.toList(), transferredBytes = totalDone) }
                }
                out.writeInt(0)
                out.flush()
                if (!cancelled) {
                    _state.update {
                        it.copy(
                            mode = Mode.DONE, transferredBytes = totalDone, etaSeconds = 0L,
                            recent = (entries + it.recent).take(12)
                        )
                    }
                }
            }
        } catch (e: Exception) {
            if (!cancelled) _state.update { it.copy(mode = Mode.ERROR, error = e.message ?: "Send failed") }
        } finally {
            activeSocket = null
            releaseLocks(wifiLock, wakeLock)
            running.set(false)
        }
    }
}
